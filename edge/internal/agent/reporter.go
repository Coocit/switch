package agent

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/coocit/switch/edge/internal/client"
	"github.com/coocit/switch/edge/internal/protocol"
)

const (
	defaultReporterTimeout = 10 * time.Second
	maxReporterResponse    = 4 << 20
	maxReportsPerRequest   = 120
)

// APIError 为采集器 8444 端口返回的业务错误。
type APIError struct {
	StatusCode int
	Code       string
	Message    string
}

func (e *APIError) Error() string {
	return fmt.Sprintf("采集器返回错误：HTTP %d，code=%s，message=%s", e.StatusCode, e.Code, e.Message)
}

// Reporter 为 Agent 侧 HTTPS 客户端：只出站连接本机房采集器 8444 端口（Agent 无监听端口，TC-EDGE-005）。
type Reporter struct {
	base string
	hc   *http.Client
	ua   string

	mu         sync.RWMutex
	agentID    string
	agentToken string
	traceID    func() string
}

// ReporterOptions 为 Reporter 构造参数。
type ReporterOptions struct {
	URL                string
	CAFile             string
	CertFile           string
	KeyFile            string
	InsecureSkipVerify bool
	Timeout            time.Duration
	AgentID            string
	AgentToken         string
	UserAgent          string
	TraceID            func() string
	HTTPClient         *http.Client
}

// NewReporter 创建 Agent 上报客户端。
func NewReporter(opt ReporterOptions) (*Reporter, error) {
	base := strings.TrimRight(strings.TrimSpace(opt.URL), "/")
	if base == "" {
		return nil, errors.New("采集器地址不能为空")
	}
	hc := opt.HTTPClient
	if hc == nil {
		tlsCfg, err := client.BuildTLSConfig(opt.CAFile, opt.CertFile, opt.KeyFile, opt.InsecureSkipVerify)
		if err != nil {
			return nil, err
		}
		timeout := opt.Timeout
		if timeout <= 0 {
			timeout = defaultReporterTimeout
		}
		hc = &http.Client{
			Timeout: timeout,
			Transport: &http.Transport{
				TLSClientConfig:     tlsCfg,
				MaxIdleConns:        2,
				MaxIdleConnsPerHost: 1,
				IdleConnTimeout:     60 * time.Second,
			},
		}
	}
	trace := opt.TraceID
	if trace == nil {
		trace = client.NewTraceID
	}
	ua := opt.UserAgent
	if ua == "" {
		ua = "netops-edge-agent"
	}
	return &Reporter{base: base, hc: hc, ua: ua, agentID: opt.AgentID, agentToken: opt.AgentToken, traceID: trace}, nil
}

// SetIdentity 设置已注册的 Agent 身份。
func (r *Reporter) SetIdentity(agentID, agentToken string) {
	r.mu.Lock()
	defer r.mu.Unlock()
	r.agentID = agentID
	r.agentToken = agentToken
}

// Identity 返回当前 Agent 身份。
func (r *Reporter) Identity() (agentID, agentToken string) {
	r.mu.RLock()
	defer r.mu.RUnlock()
	return r.agentID, r.agentToken
}

// Register 调用 POST /internal/v1/register（role=agent，携带一次性注册令牌）。
func (r *Reporter) Register(ctx context.Context, req protocol.RegisterRequest) (protocol.AgentRegisterResponse, error) {
	var out protocol.AgentRegisterResponse
	err := r.do(ctx, http.MethodPost, "/internal/v1/register", req, false, false, &out)
	return out, err
}

// PostMetrics 调用 POST /internal/v1/metrics，请求体 gzip 压缩，携带 X-Agent-Id / X-Agent-Token。
func (r *Reporter) PostMetrics(ctx context.Context, reports []protocol.MetricsReport) (protocol.MetricsResponse, error) {
	if len(reports) == 0 {
		return protocol.MetricsResponse{}, nil
	}
	if len(reports) > maxReportsPerRequest {
		reports = reports[:maxReportsPerRequest]
	}
	var out protocol.MetricsResponse
	err := r.do(ctx, http.MethodPost, "/internal/v1/metrics", protocol.MetricsRequest{Reports: reports}, true, true, &out)
	return out, err
}

func (r *Reporter) do(ctx context.Context, method, path string, body any, gzipBody, auth bool, out any) error {
	var raw []byte
	if body != nil {
		var err error
		raw, err = json.Marshal(body)
		if err != nil {
			return fmt.Errorf("序列化请求失败：%w", err)
		}
	}
	var reader io.Reader
	if raw != nil {
		if gzipBody {
			var buf bytes.Buffer
			zw := gzip.NewWriter(&buf)
			if _, err := zw.Write(raw); err != nil {
				return err
			}
			if err := zw.Close(); err != nil {
				return err
			}
			reader = &buf
		} else {
			reader = bytes.NewReader(raw)
		}
	}
	req, err := http.NewRequestWithContext(ctx, method, r.base+path, reader)
	if err != nil {
		return err
	}
	req.Header.Set(protocol.HeaderTraceID, r.traceID())
	req.Header.Set("User-Agent", r.ua)
	req.Header.Set("Accept", "application/json")
	if raw != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if gzipBody && raw != nil {
		req.Header.Set("Content-Encoding", "gzip")
	}
	if auth {
		id, token := r.Identity()
		if id != "" {
			req.Header.Set(protocol.HeaderAgentID, id)
		}
		if token != "" {
			req.Header.Set(protocol.HeaderAgentToken, token)
		}
	}
	resp, err := r.hc.Do(req)
	if err != nil {
		return fmt.Errorf("请求采集器失败：%w", err)
	}
	defer func() {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<20))
		_ = resp.Body.Close()
	}()
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxReporterResponse))
	if err != nil {
		return fmt.Errorf("读取采集器响应失败：%w", err)
	}
	var env protocol.Envelope
	_ = json.Unmarshal(data, &env)
	if resp.StatusCode >= 300 {
		msg := env.Message
		if msg == "" {
			msg = http.StatusText(resp.StatusCode)
		}
		return &APIError{StatusCode: resp.StatusCode, Code: env.Code, Message: msg}
	}
	if err := json.Unmarshal(data, &env); err != nil {
		return fmt.Errorf("解析采集器响应失败：%w", err)
	}
	if env.Code != "" && env.Code != protocol.CodeOK {
		return &APIError{StatusCode: resp.StatusCode, Code: env.Code, Message: env.Message}
	}
	if out != nil && len(env.Data) > 0 && string(env.Data) != "null" {
		if err := json.Unmarshal(env.Data, out); err != nil {
			return fmt.Errorf("解析采集器响应数据失败：%w", err)
		}
	}
	return nil
}

// HTTPClientOrNil 把 ReporterOptions 中的 TLS 配置转换为 http.Client（供调用方复用）。
func (o ReporterOptions) HTTPClientOrNil() (*http.Client, error) {
	if o.HTTPClient != nil {
		return o.HTTPClient, nil
	}
	tlsCfg, err := client.BuildTLSConfig(o.CAFile, o.CertFile, o.KeyFile, o.InsecureSkipVerify)
	if err != nil {
		return nil, err
	}
	return &http.Client{Timeout: defaultReporterTimeout, Transport: &http.Transport{TLSClientConfig: tlsCfg}}, nil
}


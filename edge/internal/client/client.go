// Package client 实现边缘与中心之间的通信：
//   - direct 站点：出站 HTTPS（可配 CA 与客户端证书）调用中心 /internal/v1/*，携带采集器令牌头；
//   - ssh_tunnel 站点：本机回环 HTTPS 服务（见 tunnel.go），校验站点令牌 X-Site-Token，
//     由中心隧道管理器经 SSH -L 拨入。
//
// 所有请求携带 X-Trace-Id；结果与同步请求体以 gzip 压缩（见 06 接口设计 §4）。
package client

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"github.com/coocit/switch/edge/internal/protocol"
)

const (
	defaultTimeout     = 15 * time.Second
	maxResponseBytes   = 64 << 20
	maxResultsPerBatch = 1000 // 中心单次 results 上限
)

// APIError 为中心返回的业务错误（统一响应信封中 code != "OK" 或 HTTP 状态码 >= 400）。
type APIError struct {
	StatusCode int
	Code       string
	Message    string
}

func (e *APIError) Error() string {
	if e.Code != "" {
		return fmt.Sprintf("中心返回错误：HTTP %d，code=%s，message=%s", e.StatusCode, e.Code, e.Message)
	}
	return fmt.Sprintf("中心返回错误：HTTP %d，message=%s", e.StatusCode, e.Message)
}

// IsUnauthorized 判断错误是否为认证失败（HTTP 401：令牌无效或已吊销）。
func IsUnauthorized(err error) bool {
	var ae *APIError
	return errors.As(err, &ae) && ae.StatusCode == http.StatusUnauthorized
}

// IsRateLimited 判断错误是否为限流（HTTP 429）。
func IsRateLimited(err error) bool {
	var ae *APIError
	return errors.As(err, &ae) && ae.StatusCode == http.StatusTooManyRequests
}

// Options 为直连客户端参数。
type Options struct {
	// BaseURL 为中心地址，例如 https://center.example.internal:443。
	BaseURL string
	// CAFile 为校验中心证书的 CA（PEM）；为空使用系统根证书。
	CAFile string
	// CertFile / KeyFile 为可选客户端证书（PEM），用于中心启用 mTLS 时。
	CertFile string
	KeyFile  string
	// InsecureSkipVerify 仅供测试或自签实验环境使用，生产应为 false。
	InsecureSkipVerify bool
	Timeout            time.Duration
	CollectorID        string
	CollectorToken     string
	// TraceID 为追踪 ID 生成函数；默认 16 位十六进制随机值。
	TraceID func() string
	// UserAgent 为请求 User-Agent。
	UserAgent string
	// HTTPClient 为测试注入的客户端；非空时忽略 TLS 相关配置。
	HTTPClient *http.Client
}

// Client 为中心内部接口的直连客户端。
type Client struct {
	base string
	hc   *http.Client
	ua   string

	mu             sync.RWMutex
	collectorID    string
	collectorToken string
	traceID        func() string
}

// New 创建直连客户端。
func New(opt Options) (*Client, error) {
	base := strings.TrimRight(strings.TrimSpace(opt.BaseURL), "/")
	if base == "" {
		return nil, errors.New("中心地址不能为空")
	}
	hc := opt.HTTPClient
	if hc == nil {
		tlsCfg, err := BuildTLSConfig(opt.CAFile, opt.CertFile, opt.KeyFile, opt.InsecureSkipVerify)
		if err != nil {
			return nil, err
		}
		timeout := opt.Timeout
		if timeout <= 0 {
			timeout = defaultTimeout
		}
		hc = &http.Client{
			Timeout: timeout,
			Transport: &http.Transport{
				TLSClientConfig:       tlsCfg,
				MaxIdleConns:          8,
				MaxIdleConnsPerHost:   4,
				IdleConnTimeout:       60 * time.Second,
				TLSHandshakeTimeout:   10 * time.Second,
				ResponseHeaderTimeout: 20 * time.Second,
			},
		}
	}
	trace := opt.TraceID
	if trace == nil {
		trace = NewTraceID
	}
	ua := opt.UserAgent
	if ua == "" {
		ua = "netops-edge"
	}
	return &Client{
		base:           base,
		hc:             hc,
		ua:             ua,
		collectorID:    opt.CollectorID,
		collectorToken: opt.CollectorToken,
		traceID:        trace,
	}, nil
}

// BuildTLSConfig 构造 TLS 配置：校验证书链，可选加载客户端证书（mTLS），最低 TLS 1.2。
func BuildTLSConfig(caFile, certFile, keyFile string, insecureSkipVerify bool) (*tls.Config, error) {
	cfg := &tls.Config{MinVersion: tls.VersionTLS12, InsecureSkipVerify: insecureSkipVerify} //nolint:gosec // 由配置显式开启
	if strings.TrimSpace(caFile) != "" {
		pem, err := os.ReadFile(caFile)
		if err != nil {
			return nil, fmt.Errorf("读取 CA 证书失败：%w", err)
		}
		pool := x509.NewCertPool()
		if !pool.AppendCertsFromPEM(pem) {
			return nil, errors.New("CA 证书不是有效的 PEM")
		}
		cfg.RootCAs = pool
	}
	if certFile != "" || keyFile != "" {
		if certFile == "" || keyFile == "" {
			return nil, errors.New("客户端证书与私钥必须同时配置")
		}
		cert, err := tls.LoadX509KeyPair(certFile, keyFile)
		if err != nil {
			return nil, fmt.Errorf("加载客户端证书失败：%w", err)
		}
		cfg.Certificates = []tls.Certificate{cert}
	}
	return cfg, nil
}

// NewTraceID 生成 16 位十六进制追踪 ID（与中心 TraceIdFilter 格式一致）。
func NewTraceID() string {
	b := make([]byte, 8)
	if _, err := rand.Read(b); err != nil {
		return fmt.Sprintf("%016x", time.Now().UnixNano())
	}
	return hex.EncodeToString(b)
}

// SetCredentials 更新采集器长期身份（注册成功后调用）。
func (c *Client) SetCredentials(collectorID, collectorToken string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.collectorID = collectorID
	c.collectorToken = collectorToken
}

// Credentials 返回当前采集器身份（只读副本）。
func (c *Client) Credentials() (id, token string) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.collectorID, c.collectorToken
}

// Register 调用 POST /internal/v1/register（无需采集器令牌）。
func (c *Client) Register(ctx context.Context, req protocol.RegisterRequest) (protocol.RegisterResponse, error) {
	var out protocol.RegisterResponse
	err := c.do(ctx, http.MethodPost, "/internal/v1/register", req, false, false, &out)
	return out, err
}

// Ping 调用 GET /internal/v1/ping（公开接口）。
func (c *Client) Ping(ctx context.Context) (protocol.PingResponse, error) {
	var out protocol.PingResponse
	err := c.do(ctx, http.MethodGet, "/internal/v1/ping", nil, false, false, &out)
	return out, err
}

// Heartbeat 调用 POST /internal/v1/heartbeat（携带采集器令牌头）。
func (c *Client) Heartbeat(ctx context.Context, req protocol.HeartbeatRequest) (protocol.HeartbeatResponse, error) {
	var out protocol.HeartbeatResponse
	err := c.do(ctx, http.MethodPost, "/internal/v1/heartbeat", req, false, true, &out)
	return out, err
}

// Results 调用 POST /internal/v1/results，请求体 gzip 压缩；单批最多 1000 条。
func (c *Client) Results(ctx context.Context, results []protocol.Result) (protocol.ResultsResponse, error) {
	if len(results) == 0 {
		return protocol.ResultsResponse{Results: []protocol.IngestOutcome{}}, nil
	}
	if len(results) > maxResultsPerBatch {
		return protocol.ResultsResponse{}, fmt.Errorf("单次上报结果不能超过 %d 条", maxResultsPerBatch)
	}
	var out protocol.ResultsResponse
	err := c.do(ctx, http.MethodPost, "/internal/v1/results", protocol.ResultsRequest{Results: results}, true, true, &out)
	return out, err
}

// Sync 调用 POST /internal/v1/sync：心跳 + 结果一次提交，请求体 gzip 压缩。
func (c *Client) Sync(ctx context.Context, req protocol.SyncRequest) (protocol.SyncResponse, error) {
	if len(req.Results) > maxResultsPerBatch {
		return protocol.SyncResponse{}, fmt.Errorf("单次上报结果不能超过 %d 条", maxResultsPerBatch)
	}
	var out protocol.SyncResponse
	err := c.do(ctx, http.MethodPost, "/internal/v1/sync", req, true, true, &out)
	return out, err
}

func (c *Client) do(ctx context.Context, method, path string, body any, gzipBody, auth bool, out any) error {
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
				return fmt.Errorf("压缩请求失败：%w", err)
			}
			if err := zw.Close(); err != nil {
				return fmt.Errorf("压缩请求失败：%w", err)
			}
			reader = &buf
		} else {
			reader = bytes.NewReader(raw)
		}
	}
	req, err := http.NewRequestWithContext(ctx, method, c.base+path, reader)
	if err != nil {
		return fmt.Errorf("构造请求失败：%w", err)
	}
	trace := c.traceID()
	req.Header.Set(protocol.HeaderTraceID, trace)
	req.Header.Set("User-Agent", c.ua)
	req.Header.Set("Accept", "application/json")
	if raw != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if gzipBody && raw != nil {
		req.Header.Set("Content-Encoding", "gzip")
	}
	if auth {
		id, token := c.Credentials()
		if id != "" {
			req.Header.Set(protocol.HeaderCollectorID, id)
		}
		if token != "" {
			req.Header.Set(protocol.HeaderCollectorToken, token)
		}
	}
	resp, err := c.hc.Do(req)
	if err != nil {
		return fmt.Errorf("请求中心失败：%w", err)
	}
	defer func() {
		_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<20))
		_ = resp.Body.Close()
	}()
	data, err := io.ReadAll(io.LimitReader(resp.Body, maxResponseBytes))
	if err != nil {
		return fmt.Errorf("读取中心响应失败：%w", err)
	}
	if resp.StatusCode >= 300 {
		return parseAPIError(resp.StatusCode, data)
	}
	var env protocol.Envelope
	if err := json.Unmarshal(data, &env); err != nil {
		return fmt.Errorf("解析中心响应失败：%w", err)
	}
	if env.Code != "" && env.Code != protocol.CodeOK {
		return &APIError{StatusCode: resp.StatusCode, Code: env.Code, Message: env.Message}
	}
	if out != nil && len(env.Data) > 0 && string(env.Data) != "null" {
		if err := json.Unmarshal(env.Data, out); err != nil {
			return fmt.Errorf("解析中心响应数据失败：%w", err)
		}
	}
	return nil
}

func parseAPIError(status int, data []byte) error {
	var env protocol.Envelope
	if err := json.Unmarshal(data, &env); err == nil && (env.Code != "" || env.Message != "") {
		return &APIError{StatusCode: status, Code: env.Code, Message: env.Message}
	}
	msg := strings.TrimSpace(string(data))
	if len(msg) > 200 {
		msg = msg[:200]
	}
	if msg == "" {
		msg = http.StatusText(status)
	}
	return &APIError{StatusCode: status, Message: msg}
}

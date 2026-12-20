package agent

import (
	"bytes"
	"compress/gzip"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"github.com/coocit/switch/edge/internal/protocol"
)

const (
	maxIngestBodyBytes = 8 << 20
	maxReportsPerBatch = 100
)

var ingestTracePattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)

// IngestOptions 为采集器 8444 端口 Agent 接入服务参数（M0 最小实现）。
type IngestOptions struct {
	// SiteCode 为本站点编码，注册时校验 site.code 一致。
	SiteCode string
	// EnrollToken 为站点级 Agent 注册令牌；为空时拒绝全部注册请求（fail closed）。
	EnrollToken string
	// Version 为采集器版本。
	Version string
	Now     func() time.Time
	Logf    func(format string, args ...any)
	// StatePath 为 Agent 注册信息持久化文件（仅保存令牌 SHA-256，不存明文）。
	StatePath string
}

type agentRecord struct {
	AgentID        string `json:"agentId"`
	TokenHash      string `json:"tokenHash"`
	Name           string `json:"name,omitempty"`
	Version        string `json:"version,omitempty"`
	RegisteredAt   int64  `json:"registeredAt"`
	LastSeenAt     int64  `json:"lastSeenAt"`
	LastReportAt   int64  `json:"lastReportAt,omitempty"`
}

type ingestState struct {
	Agents map[string]agentRecord `json:"agents"`
}

// Ingest 为采集器侧 8444 端口的 Agent 接入处理器：mTLS 由监听层强制，
// 应用层校验站点级注册令牌（/register）与 Agent 长期令牌（/metrics）。
type Ingest struct {
	opt IngestOptions

	mu      sync.Mutex
	agents  map[string]agentRecord
	latest  map[string]protocol.MetricsReport
	traceID func() string
}

// NewIngest 创建 Agent 接入服务，并从 StatePath（若配置且存在）恢复已注册 Agent（仅哈希）。
func NewIngest(opt IngestOptions) (*Ingest, error) {
	if strings.TrimSpace(opt.EnrollToken) == "" {
		return nil, errors.New("Agent 接入令牌不能为空")
	}
	s := &Ingest{opt: opt, agents: make(map[string]agentRecord), latest: make(map[string]protocol.MetricsReport)}
	if opt.StatePath != "" {
		raw, err := os.ReadFile(opt.StatePath)
		switch {
		case err == nil:
			var st ingestState
			if jerr := json.Unmarshal(raw, &st); jerr == nil {
				for id, rec := range st.Agents {
					s.agents[id] = rec
				}
			}
		case errors.Is(err, os.ErrNotExist):
		default:
			return nil, fmt.Errorf("读取 Agent 注册状态失败：%w", err)
		}
	}
	return s, nil
}

func (s *Ingest) now() time.Time {
	if s.opt.Now != nil {
		return s.opt.Now()
	}
	return time.Now()
}

func (s *Ingest) trace(r *http.Request) string {
	if incoming := strings.TrimSpace(r.Header.Get(protocol.HeaderTraceID)); ingestTracePattern.MatchString(incoming) {
		return incoming
	}
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return hex.EncodeToString(b)
}

// AgentCount 返回已注册 Agent 数。
func (s *Ingest) AgentCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.agents)
}

// Latest 返回某 Agent 最近一次上报的主机指标。
func (s *Ingest) Latest(agentID string) (protocol.MetricsReport, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rep, ok := s.latest[agentID]
	return rep, ok
}

// Handler 返回 Agent 接入服务的 HTTP 处理器。
func (s *Ingest) Handler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		trace := s.trace(r)
		w.Header().Set(protocol.HeaderTraceID, trace)
		switch r.URL.Path {
		case "/internal/v1/ping":
			if r.Method != http.MethodGet && r.Method != http.MethodPost {
				writeEnvelope(w, http.StatusMethodNotAllowed, protocol.Envelope{Code: protocol.CodeValidation, Message: "不支持的请求方法", TraceID: trace})
				return
			}
			writeData(w, protocol.PingResponse{OK: true, Protocol: protocol.InternalVersion, ServerTime: s.now().UnixMilli(), Version: s.opt.Version}, trace)
		case "/internal/v1/register":
			if r.Method != http.MethodPost {
				writeEnvelope(w, http.StatusMethodNotAllowed, protocol.Envelope{Code: protocol.CodeValidation, Message: "不支持的请求方法", TraceID: trace})
				return
			}
			s.handleRegister(w, r, trace)
		case "/internal/v1/metrics":
			if r.Method != http.MethodPost {
				writeEnvelope(w, http.StatusMethodNotAllowed, protocol.Envelope{Code: protocol.CodeValidation, Message: "不支持的请求方法", TraceID: trace})
				return
			}
			s.handleMetrics(w, r, trace)
		default:
			http.NotFound(w, r)
		}
	})
}

func (s *Ingest) handleRegister(w http.ResponseWriter, r *http.Request, trace string) {
	body, err := io.ReadAll(io.LimitReader(r.Body, 1<<20))
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "读取请求体失败", TraceID: trace})
		return
	}
	var req protocol.RegisterRequest
	if err := json.Unmarshal(body, &req); err != nil {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "请求体不是合法 JSON", TraceID: trace})
		return
	}
	if req.Role != "" && req.Role != protocol.RoleAgent {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "8444 端口仅接受 Agent 注册", TraceID: trace})
		return
	}
	if s.opt.SiteCode != "" && req.SiteCode != s.opt.SiteCode {
		writeEnvelope(w, http.StatusUnauthorized, protocol.Envelope{Code: protocol.CodeUnauthenticated, Message: "站点编码不匹配", TraceID: trace})
		return
	}
	if subtle.ConstantTimeCompare([]byte(req.EnrollToken), []byte(s.opt.EnrollToken)) != 1 {
		writeEnvelope(w, http.StatusUnauthorized, protocol.Envelope{Code: protocol.CodeUnauthenticated, Message: "Agent 注册令牌无效", TraceID: trace})
		return
	}
	agentID, err1 := randomToken("ag-", 8)
	agentToken, err2 := randomToken("at_", 32)
	if err1 != nil || err2 != nil {
		writeEnvelope(w, http.StatusInternalServerError, protocol.Envelope{Code: "NOP-5000", Message: "生成 Agent 令牌失败", TraceID: trace})
		return
	}
	now := s.now().UnixMilli()
	rec := agentRecord{
		AgentID:      agentID,
		TokenHash:    sha256Hex(agentToken),
		Name:         req.Name,
		Version:      req.Version,
		RegisteredAt: now,
		LastSeenAt:   now,
	}
	s.mu.Lock()
	s.agents[agentID] = rec
	saveErr := s.saveLocked()
	s.mu.Unlock()
	if saveErr != nil && s.opt.Logf != nil {
		s.opt.Logf("保存 Agent 注册状态失败：%v", saveErr)
	}
	s.logf("Agent 注册成功：agentId=%s，name=%q，version=%q", agentID, req.Name, req.Version)
	writeData(w, protocol.AgentRegisterResponse{AgentID: agentID, AgentToken: agentToken, SiteCode: req.SiteCode, IntervalSec: 60}, trace)
}

func (s *Ingest) handleMetrics(w http.ResponseWriter, r *http.Request, trace string) {
	agentID := strings.TrimSpace(r.Header.Get(protocol.HeaderAgentID))
	agentToken := r.Header.Get(protocol.HeaderAgentToken)
	s.mu.Lock()
	rec, ok := s.agents[agentID]
	s.mu.Unlock()
	if !ok || agentToken == "" || subtle.ConstantTimeCompare([]byte(sha256Hex(agentToken)), []byte(rec.TokenHash)) != 1 {
		writeEnvelope(w, http.StatusUnauthorized, protocol.Envelope{Code: protocol.CodeUnauthenticated, Message: "Agent 认证失败", TraceID: trace})
		return
	}
	body, err := io.ReadAll(io.LimitReader(r.Body, maxIngestBodyBytes+1))
	if err != nil {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "读取请求体失败", TraceID: trace})
		return
	}
	if len(body) > maxIngestBodyBytes {
		writeEnvelope(w, http.StatusRequestEntityTooLarge, protocol.Envelope{Code: protocol.CodeValidation, Message: "请求体过大", TraceID: trace})
		return
	}
	if strings.EqualFold(strings.TrimSpace(r.Header.Get("Content-Encoding")), "gzip") {
		zr, zerr := gzip.NewReader(bytes.NewReader(body))
		if zerr != nil {
			writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "请求体 gzip 解压失败", TraceID: trace})
			return
		}
		plain, rerr := io.ReadAll(io.LimitReader(zr, maxIngestBodyBytes+1))
		_ = zr.Close()
		if rerr != nil || len(plain) > maxIngestBodyBytes {
			writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "请求体 gzip 解压失败", TraceID: trace})
			return
		}
		body = plain
	}
	var req protocol.MetricsRequest
	if err := json.Unmarshal(body, &req); err != nil {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: "请求体不是合法 JSON", TraceID: trace})
		return
	}
	if len(req.Reports) == 0 || len(req.Reports) > maxReportsPerBatch {
		writeEnvelope(w, http.StatusBadRequest, protocol.Envelope{Code: protocol.CodeValidation, Message: fmt.Sprintf("单次上报须为 1–%d 条", maxReportsPerBatch), TraceID: trace})
		return
	}
	now := s.now().UnixMilli()
	accepted, rejected := 0, 0
	s.mu.Lock()
	for _, rep := range req.Reports {
		if rep.Host == nil || rep.CollectedAt <= 0 {
			rejected++
			continue
		}
		rep.AgentID = agentID
		if prev, seen := s.latest[agentID]; !seen || rep.CollectedAt >= prev.CollectedAt {
			s.latest[agentID] = rep
		}
		accepted++
	}
	rec = s.agents[agentID]
	rec.LastSeenAt = now
	if accepted > 0 {
		rec.LastReportAt = now
	}
	s.agents[agentID] = rec
	if err := s.saveLocked(); err != nil {
		s.logf("保存 Agent 注册状态失败：%v", err)
	}
	s.mu.Unlock()
	writeData(w, protocol.MetricsResponse{Accepted: accepted, Rejected: rejected}, trace)
}

func (s *Ingest) saveLocked() error {
	if s.opt.StatePath == "" {
		return nil
	}
	dir := filepath.Dir(s.opt.StatePath)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return err
	}
	raw, err := json.MarshalIndent(ingestState{Agents: s.agents}, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".agents-*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	if _, err := tmp.Write(append(raw, '\n')); err != nil {
		_ = tmp.Close()
		_ = os.Remove(name)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(name)
		return err
	}
	if err := os.Rename(name, s.opt.StatePath); err != nil {
		_ = os.Remove(name)
		return err
	}
	return nil
}

func (s *Ingest) logf(format string, args ...any) {
	if s.opt.Logf != nil {
		s.opt.Logf(format, args...)
	}
}

// IngestTLSConfig 构造 8444 端口 mTLS 服务端配置：
// 必须提供服务端证书与用于校验 Agent 客户端证书的 CA（tls.RequireAndVerifyClientCert）。
func IngestTLSConfig(caFile, certFile, keyFile string) (*tls.Config, error) {
	if strings.TrimSpace(caFile) == "" || strings.TrimSpace(certFile) == "" || strings.TrimSpace(keyFile) == "" {
		return nil, errors.New("Agent 接入端口（8444）必须配置 caFile、certFile、keyFile 以启用 mTLS")
	}
	cert, err := tls.LoadX509KeyPair(certFile, keyFile)
	if err != nil {
		return nil, fmt.Errorf("加载服务端证书失败：%w", err)
	}
	caPEM, err := os.ReadFile(caFile)
	if err != nil {
		return nil, fmt.Errorf("读取客户端 CA 证书失败：%w", err)
	}
	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caPEM) {
		return nil, errors.New("客户端 CA 证书不是有效的 PEM")
	}
	return &tls.Config{
		MinVersion:   tls.VersionTLS12,
		Certificates: []tls.Certificate{cert},
		ClientCAs:    pool,
		ClientAuth:   tls.RequireAndVerifyClientCert,
	}, nil
}

func randomToken(prefix string, n int) (string, error) {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		return "", err
	}
	return prefix + hex.EncodeToString(b), nil
}

func sha256Hex(s string) string {
	h := sha256.Sum256([]byte(s))
	return hex.EncodeToString(h[:])
}

func writeData(w http.ResponseWriter, data any, trace string) {
	raw, err := json.Marshal(data)
	if err != nil {
		writeEnvelope(w, http.StatusInternalServerError, protocol.Envelope{Code: "NOP-5000", Message: "响应序列化失败", TraceID: trace})
		return
	}
	writeEnvelope(w, http.StatusOK, protocol.Envelope{Code: protocol.CodeOK, Message: "success", Data: raw, TraceID: trace})
}

func writeEnvelope(w http.ResponseWriter, status int, env protocol.Envelope) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(env)
}

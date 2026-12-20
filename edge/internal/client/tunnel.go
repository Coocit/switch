package client

import (
	"context"
	"crypto/subtle"
	"crypto/tls"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"regexp"
	"strings"
	"time"

	"github.com/coocit/switch/edge/internal/protocol"
)

const maxTunnelBodyBytes = 8 << 20

var traceIDPattern = regexp.MustCompile(`^[A-Za-z0-9._-]{1,64}$`)

// TunnelHandler 为隧道模式下采集器回环服务的业务处理：应答中心经隧道下发的心跳/同步请求。
type TunnelHandler interface {
	// Ping 返回采集器健康信息（serverTime 由实现写入）。
	Ping(now time.Time) protocol.PingResponse
	// Sync 接收中心下发的策略与作业快照，返回采集器状态与一批待入库结果。
	Sync(req protocol.TunnelSyncRequest, now time.Time) protocol.TunnelSyncResponse
}

// TunnelHandlerFunc 把两个函数适配为 TunnelHandler。
type TunnelHandlerFunc struct {
	PingFn func(now time.Time) protocol.PingResponse
	SyncFn func(req protocol.TunnelSyncRequest, now time.Time) protocol.TunnelSyncResponse
}

// Ping 实现 TunnelHandler。
func (f TunnelHandlerFunc) Ping(now time.Time) protocol.PingResponse { return f.PingFn(now) }

// Sync 实现 TunnelHandler。
func (f TunnelHandlerFunc) Sync(req protocol.TunnelSyncRequest, now time.Time) protocol.TunnelSyncResponse {
	return f.SyncFn(req, now)
}

// TunnelServer 为 ssh_tunnel 站点的回环 HTTPS 服务（见 06 接口设计 §4.4、13 号手册 §4.5）。
//
//   - 只应监听回环地址 127.0.0.1:8443，由中心隧道管理器经 SSH -L 拨入；
//   - 所有 /internal/v1/* 请求必须携带站点令牌头 X-Site-Token，校验失败返回 401；
//   - 仅提供 /internal/v1/ping（GET|POST）、/internal/v1/heartbeat、/internal/v1/sync（POST）；
//   - 其它路径一律返回 404。
type TunnelServer struct {
	// SiteToken 为站点令牌；为空时拒绝全部请求（fail closed）。
	SiteToken string
	Handler   TunnelHandler
	Now       func() time.Time
	Version   string
	TraceID   func() string
}

func (s *TunnelServer) now() time.Time {
	if s.Now != nil {
		return s.Now()
	}
	return time.Now()
}

func (s *TunnelServer) trace(r *http.Request) string {
	if incoming := strings.TrimSpace(r.Header.Get(protocol.HeaderTraceID)); traceIDPattern.MatchString(incoming) {
		return incoming
	}
	if s.TraceID != nil {
		return s.TraceID()
	}
	return NewTraceID()
}

// HTTPHandler 返回回环服务的 HTTP 处理器（不含 TLS，TLS 由 Serve / ListenAndServe 提供）。
func (s *TunnelServer) HTTPHandler() http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		trace := s.trace(r)
		w.Header().Set(protocol.HeaderTraceID, trace)
		switch r.URL.Path {
		case "/internal/v1/ping":
			if r.Method != http.MethodGet && r.Method != http.MethodPost {
				writeError(w, http.StatusMethodNotAllowed, protocol.CodeValidation, "不支持的请求方法", trace)
				return
			}
		case "/internal/v1/heartbeat", "/internal/v1/sync":
			if r.Method != http.MethodPost {
				writeError(w, http.StatusMethodNotAllowed, protocol.CodeValidation, "不支持的请求方法", trace)
				return
			}
		default:
			// 其它路径一律 404（不暴露任何信息，也不要求令牌）。
			http.NotFound(w, r)
			return
		}
		if !s.authorized(r) {
			writeError(w, http.StatusUnauthorized, protocol.CodeUnauthenticated, "站点令牌无效", trace)
			return
		}
		if s.Handler == nil {
			writeError(w, http.StatusServiceUnavailable, "NOP-5000", "采集器尚未就绪", trace)
			return
		}
		switch r.URL.Path {
		case "/internal/v1/ping":
			data := s.Handler.Ping(s.now())
			data.OK = true
			data.Protocol = protocol.InternalVersion
			if data.Version == "" {
				data.Version = s.Version
			}
			writeData(w, http.StatusOK, data, trace)
		default:
			s.handleSync(w, r, trace)
		}
	})
}

func (s *TunnelServer) authorized(r *http.Request) bool {
	if s.SiteToken == "" {
		return false
	}
	provided := r.Header.Get(protocol.HeaderSiteToken)
	if provided == "" {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(provided), []byte(s.SiteToken)) == 1
}

func (s *TunnelServer) handleSync(w http.ResponseWriter, r *http.Request, trace string) {
	body, err := io.ReadAll(io.LimitReader(r.Body, maxTunnelBodyBytes+1))
	if err != nil {
		writeError(w, http.StatusBadRequest, protocol.CodeValidation, "读取请求体失败", trace)
		return
	}
	if len(body) > maxTunnelBodyBytes {
		writeError(w, http.StatusRequestEntityTooLarge, protocol.CodeValidation, "请求体过大", trace)
		return
	}
	var req protocol.TunnelSyncRequest
	if len(body) > 0 {
		if err := json.Unmarshal(body, &req); err != nil {
			writeError(w, http.StatusBadRequest, protocol.CodeValidation, "请求体不是合法 JSON", trace)
			return
		}
	}
	resp := s.Handler.Sync(req, s.now())
	resp.OK = true
	if resp.Results == nil {
		resp.Results = []protocol.Result{}
	}
	writeData(w, http.StatusOK, resp, trace)
}

// HTTPServer 返回配置好 TLS 的 http.Server（要求 TLSConfig 非空）。
func (s *TunnelServer) HTTPServer(tlsCfg *tls.Config) *http.Server {
	return &http.Server{
		Handler:           s.HTTPHandler(),
		TLSConfig:         tlsCfg,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      60 * time.Second,
		IdleTimeout:       120 * time.Second,
	}
}

// Serve 在给定监听器上提供 HTTPS 服务，直到 ctx 取消后优雅关闭。
func (s *TunnelServer) Serve(ctx context.Context, ln net.Listener, tlsCfg *tls.Config) error {
	srv := s.HTTPServer(tlsCfg)
	errCh := make(chan error, 1)
	go func() { errCh <- srv.Serve(tls.NewListener(ln, tlsCfg)) }()
	select {
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
		err := <-errCh
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	case err := <-errCh:
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	}
}

// ListenAndServe 监听 addr（回环地址）并提供 HTTPS 服务，直到 ctx 取消。
func (s *TunnelServer) ListenAndServe(ctx context.Context, addr string, tlsCfg *tls.Config) error {
	if tlsCfg == nil || len(tlsCfg.Certificates) == 0 {
		return errors.New("隧道回环服务缺少 TLS 证书配置")
	}
	ln, err := net.Listen("tcp", addr)
	if err != nil {
		return err
	}
	return s.Serve(ctx, ln, tlsCfg)
}

func writeData(w http.ResponseWriter, status int, data any, trace string) {
	raw, err := json.Marshal(data)
	if err != nil {
		writeError(w, http.StatusInternalServerError, "NOP-5000", "响应序列化失败", trace)
		return
	}
	writeEnvelope(w, status, protocol.Envelope{Code: protocol.CodeOK, Message: "success", Data: raw, TraceID: trace})
}

func writeError(w http.ResponseWriter, status int, code, message, trace string) {
	writeEnvelope(w, status, protocol.Envelope{Code: code, Message: message, TraceID: trace})
}

func writeEnvelope(w http.ResponseWriter, status int, env protocol.Envelope) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(env)
}

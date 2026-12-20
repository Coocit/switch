package client

import (
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"encoding/json"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

type tunnelEnv struct {
	mu       sync.Mutex
	pingHits int
	lastSync protocol.TunnelSyncRequest
	syncResp protocol.TunnelSyncResponse
}

func newTunnelServer(t *testing.T, env *tunnelEnv, siteToken string) *httptest.Server {
	t.Helper()
	now := time.Unix(1700000000, 0).UTC()
	srv := &TunnelServer{
		SiteToken: siteToken,
		Version:   "0.1.0-m0.3",
		Now:       func() time.Time { return now },
		Handler: TunnelHandlerFunc{
			PingFn: func(n time.Time) protocol.PingResponse {
				env.mu.Lock()
				env.pingHits++
				env.mu.Unlock()
				return protocol.PingResponse{ServerTime: n.UnixMilli()}
			},
			SyncFn: func(req protocol.TunnelSyncRequest, n time.Time) protocol.TunnelSyncResponse {
				env.mu.Lock()
				env.lastSync = req
				resp := env.syncResp
				env.mu.Unlock()
				if resp.Version == "" {
					resp.Version = "0.1.0-m0.3"
				}
				return resp
			},
		},
	}
	ts := httptest.NewServer(srv.HTTPHandler())
	t.Cleanup(ts.Close)
	return ts
}

func doTunnel(t *testing.T, method, url, token string, body []byte, headers map[string]string) (*http.Response, protocol.Envelope, []byte) {
	t.Helper()
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req, err := http.NewRequest(method, url, rd)
	if err != nil {
		t.Fatal(err)
	}
	if token != "" {
		req.Header.Set(protocol.HeaderSiteToken, token)
	}
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	raw, _ := io.ReadAll(resp.Body)
	var env protocol.Envelope
	_ = json.Unmarshal(raw, &env)
	return resp, env, raw
}

func TestTunnelPingAuthAndRouting(t *testing.T) {
	env := &tunnelEnv{}
	ts := newTunnelServer(t, env, "site-secret-token")

	// 正确令牌：GET 与 POST 均可。
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		resp, _, raw := doTunnel(t, method, ts.URL+"/internal/v1/ping", "site-secret-token", nil, map[string]string{protocol.HeaderTraceID: "trace-abc"})
		if resp.StatusCode != 200 {
			t.Fatalf("%s ping 状态码=%d，body=%s", method, resp.StatusCode, raw)
		}
		if resp.Header.Get(protocol.HeaderTraceID) != "trace-abc" {
			t.Errorf("应透传合法 X-Trace-Id，实际 %q", resp.Header.Get(protocol.HeaderTraceID))
		}
		var env protocol.Envelope
		_ = json.Unmarshal(raw, &env)
		var data protocol.PingResponse
		if err := json.Unmarshal(env.Data, &data); err != nil {
			t.Fatalf("解析 ping data 失败：%v（%s）", err, raw)
		}
		if env.Code != "OK" || !data.OK || data.Protocol != "internal/v1" || data.Version != "0.1.0-m0.3" || data.ServerTime != 1700000000000 {
			t.Fatalf("ping 应答不符：env=%+v data=%+v", env, data)
		}
	}
	if env.pingHits != 2 {
		t.Fatalf("Ping 调用次数=%d，期望 2", env.pingHits)
	}

	// 缺少令牌 → 401 NOP-2001。
	resp, envl, _ := doTunnel(t, http.MethodGet, ts.URL+"/internal/v1/ping", "", nil, nil)
	if resp.StatusCode != 401 || envl.Code != protocol.CodeUnauthenticated {
		t.Fatalf("缺少令牌应 401/NOP-2001：%d %+v", resp.StatusCode, envl)
	}
	// 错误令牌 → 401；前缀相同的令牌也不行。
	resp, envl, _ = doTunnel(t, http.MethodGet, ts.URL+"/internal/v1/ping", "site-secret-toke", nil, nil)
	if resp.StatusCode != 401 || envl.Code != protocol.CodeUnauthenticated {
		t.Fatalf("错误令牌应 401/NOP-2001：%d %+v", resp.StatusCode, envl)
	}
	if resp, _, _ := doTunnel(t, http.MethodPost, ts.URL+"/internal/v1/sync", "wrong", []byte(`{}`), nil); resp.StatusCode != 401 {
		t.Fatalf("错误令牌访问 sync 应 401：%d", resp.StatusCode)
	}
	// 认证失败不应触达业务处理器：非法追踪 ID 也会被替换为生成值。
	resp, _, _ = doTunnel(t, http.MethodGet, ts.URL+"/internal/v1/ping", "site-secret-token", nil, map[string]string{protocol.HeaderTraceID: "bad trace id!"})
	if got := resp.Header.Get(protocol.HeaderTraceID); got == "" || got == "bad trace id!" || !traceIDPattern.MatchString(got) {
		t.Fatalf("非法 X-Trace-Id 应被替换：%q", got)
	}

	// 未知路径 → 404，即使携带正确令牌。
	for _, p := range []string{"/", "/internal/v1/register", "/internal/v1/results", "/internal/v1/ping/extra", "/metrics"} {
		resp, _, _ := doTunnel(t, http.MethodGet, ts.URL+p, "site-secret-token", nil, nil)
		if resp.StatusCode != 404 {
			t.Errorf("路径 %s 应 404，实际 %d", p, resp.StatusCode)
		}
	}

	// 方法不允许 → 405。
	for _, tc := range []struct{ method, path string }{
		{http.MethodGet, "/internal/v1/heartbeat"},
		{http.MethodGet, "/internal/v1/sync"},
		{http.MethodDelete, "/internal/v1/ping"},
		{http.MethodPut, "/internal/v1/sync"},
	} {
		resp, envl, _ := doTunnel(t, tc.method, ts.URL+tc.path, "site-secret-token", nil, nil)
		if resp.StatusCode != 405 || envl.Code != protocol.CodeValidation {
			t.Errorf("%s %s 应 405/NOP-1001，实际 %d %+v", tc.method, tc.path, resp.StatusCode, envl)
		}
	}
}

func TestTunnelSyncAndHeartbeat(t *testing.T) {
	env := &tunnelEnv{
		syncResp: protocol.TunnelSyncResponse{
			ServerTime: 1700000000123, CollectorID: "c-1", SiteID: "s-1", Slot: "TRADING",
			Queue:           protocol.QueueInfo{Count: 2, Bytes: 512},
			LastCollectedAt: 1699999999000,
			Results: []protocol.Result{{
				Protocol: "result/v0", JobID: "j-1", SiteID: "s-1", DeviceID: "d-1", CollectedAt: 1699999998000,
				Values: []protocol.ResultValue{{OID: "1.3.6.1.2.1.1.3.0", Type: "timeticks", Value: uint64(5)}},
			}},
			HasMore: true,
		},
	}
	ts := newTunnelServer(t, env, "tok")

	body := []byte(`{"policyVersion":"pv-3","policy":{"slot":"TRADING","nextSwitchAt":1700003600000,"tradingDay":true},` +
		`"jobs":[{"protocol":"job/v0","jobId":"j-1","siteId":"s-1","deviceId":"d-1","target":"10.0.0.1","credentialRef":"cred://d-1","ops":[{"op":"get","oids":["1.3.6.1.2.1.1.3.0"]}],"intervalSec":60,"timeoutMs":2000,"retries":0,"slot":"TRADING"}],` +
		`"serverTime":1700000000000}`)
	for _, path := range []string{"/internal/v1/sync", "/internal/v1/heartbeat"} {
		resp, envl, raw := doTunnel(t, http.MethodPost, ts.URL+path, "tok", body, map[string]string{"Content-Type": "application/json"})
		if resp.StatusCode != 200 || envl.Code != "OK" {
			t.Fatalf("%s 应答异常：%d %s", path, resp.StatusCode, raw)
		}
		var data protocol.TunnelSyncResponse
		if err := json.Unmarshal(envl.Data, &data); err != nil {
			t.Fatalf("%s 解析 data 失败：%v（%s）", path, err, raw)
		}
		if !data.OK || data.CollectorID != "c-1" || data.SiteID != "s-1" || data.Slot != "TRADING" || data.Queue.Count != 2 ||
			data.LastCollectedAt != 1699999999000 || !data.HasMore || len(data.Results) != 1 || data.Results[0].JobID != "j-1" ||
			data.Version != "0.1.0-m0.3" {
			t.Fatalf("%s 应答数据不符：%+v", path, data)
		}
	}
	env.mu.Lock()
	got := env.lastSync
	env.mu.Unlock()
	if got.PolicyVersion != "pv-3" || got.ServerTime != 1700000000000 || got.Policy == nil || got.Policy.Slot != policy.SlotTrading ||
		!got.Policy.TradingDay || got.Policy.NextSwitchAt != 1700003600000 || len(got.Jobs) != 1 || got.Jobs[0].JobID != "j-1" ||
		got.Jobs[0].Target != "10.0.0.1" || len(got.Jobs[0].Ops) != 1 || got.Jobs[0].Ops[0].OID != "" || len(got.Jobs[0].Ops[0].OIDs) != 1 {
		t.Fatalf("下发的同步请求解析不符：%+v", got)
	}

	// 空请求体允许（相当于一次空同步）；无结果时 results 序列化为 [] 而非 null。
	env.mu.Lock()
	env.syncResp = protocol.TunnelSyncResponse{ServerTime: 1}
	env.mu.Unlock()
	resp, envl, raw := doTunnel(t, http.MethodPost, ts.URL+"/internal/v1/sync", "tok", nil, nil)
	if resp.StatusCode != 200 {
		t.Fatalf("空请求体应 200：%d %s", resp.StatusCode, raw)
	}
	if !strings.Contains(string(envl.Data), `"results":[]`) {
		t.Fatalf("results 应为空数组而非 null：%s", raw)
	}

	// 非法 JSON → 400 NOP-1001。
	resp, envl, _ = doTunnel(t, http.MethodPost, ts.URL+"/internal/v1/sync", "tok", []byte(`{"jobs":`), nil)
	if resp.StatusCode != 400 || envl.Code != protocol.CodeValidation {
		t.Fatalf("非法 JSON 应 400/NOP-1001：%d %+v", resp.StatusCode, envl)
	}

	// 超过 8MiB 的请求体 → 413。
	big := bytes.Repeat([]byte("a"), maxTunnelBodyBytes+16)
	// 用合法 JSON 前缀填充：构造一个超长字符串字段。
	var buf bytes.Buffer
	buf.WriteString(`{"policyVersion":"`)
	buf.Write(big)
	buf.WriteString(`"}`)
	resp, envl, _ = doTunnel(t, http.MethodPost, ts.URL+"/internal/v1/sync", "tok", buf.Bytes(), nil)
	if resp.StatusCode != http.StatusRequestEntityTooLarge || envl.Code != protocol.CodeValidation {
		t.Fatalf("超大请求体应 413：%d %+v", resp.StatusCode, envl)
	}
}

func TestTunnelFailClosedAndNoHandler(t *testing.T) {
	// 站点令牌为空 → 全部拒绝（fail closed）。
	env := &tunnelEnv{}
	ts := newTunnelServer(t, env, "")
	if resp, _, _ := doTunnel(t, http.MethodGet, ts.URL+"/internal/v1/ping", "", nil, nil); resp.StatusCode != 401 {
		t.Fatalf("未配置站点令牌时应 401：%d", resp.StatusCode)
	}
	if resp, _, _ := doTunnel(t, http.MethodGet, ts.URL+"/internal/v1/ping", "anything", nil, nil); resp.StatusCode != 401 {
		t.Fatalf("未配置站点令牌时任何令牌都应 401：%d", resp.StatusCode)
	}

	// 未注入处理器 → 503（令牌正确时）。
	srv := &TunnelServer{SiteToken: "tok"}
	h := srv.HTTPHandler()
	rec := httptest.NewRecorder()
	req := httptest.NewRequest(http.MethodPost, "/internal/v1/sync", strings.NewReader(`{}`))
	req.Header.Set(protocol.HeaderSiteToken, "tok")
	h.ServeHTTP(rec, req)
	if rec.Code != 503 {
		t.Fatalf("处理器为空应 503：%d %s", rec.Code, rec.Body.String())
	}
	var envl protocol.Envelope
	_ = json.Unmarshal(rec.Body.Bytes(), &envl)
	if envl.Code != "NOP-5000" {
		t.Fatalf("处理器为空错误码应为 NOP-5000：%+v", envl)
	}
	// 不存在的路径不要求令牌，直接 404。
	rec = httptest.NewRecorder()
	h.ServeHTTP(rec, httptest.NewRequest(http.MethodGet, "/nope", nil))
	if rec.Code != 404 {
		t.Fatalf("未知路径应 404：%d", rec.Code)
	}
}

func TestTunnelServeTLSAndGracefulShutdown(t *testing.T) {
	caPEM, _, _, cert := testCAAndLeaf(t, "127.0.0.1", []string{"localhost"})
	srv := &TunnelServer{
		SiteToken: "tok-https",
		Version:   "0.1.0-m0.3",
		Handler: TunnelHandlerFunc{
			PingFn: func(n time.Time) protocol.PingResponse { return protocol.PingResponse{ServerTime: n.UnixMilli()} },
			SyncFn: func(req protocol.TunnelSyncRequest, n time.Time) protocol.TunnelSyncResponse {
				return protocol.TunnelSyncResponse{ServerTime: n.UnixMilli()}
			},
		},
	}

	// ListenAndServe 缺少证书配置应报错。
	if err := srv.ListenAndServe(context.Background(), "127.0.0.1:0", nil); err == nil {
		t.Fatal("缺少 TLS 配置应报错")
	}
	if err := srv.ListenAndServe(context.Background(), "127.0.0.1:0", &tls.Config{MinVersion: tls.VersionTLS12}); err == nil {
		t.Fatal("缺少证书应报错")
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	tlsCfg := &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{cert}}
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- srv.Serve(ctx, ln, tlsCfg) }()

	pool := x509.NewCertPool()
	if !pool.AppendCertsFromPEM(caPEM) {
		t.Fatal("CA 追加失败")
	}
	hc := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: pool}}}
	url := "https://" + ln.Addr().String() + "/internal/v1/ping"
	req, _ := http.NewRequest(http.MethodGet, url, nil)
	req.Header.Set(protocol.HeaderSiteToken, "tok-https")
	resp, err := hc.Do(req)
	if err != nil {
		cancel()
		t.Fatalf("HTTPS 访问回环服务失败：%v", err)
	}
	raw, _ := io.ReadAll(resp.Body)
	resp.Body.Close()
	if resp.StatusCode != 200 || !strings.Contains(string(raw), `"protocol":"internal/v1"`) {
		cancel()
		t.Fatalf("HTTPS ping 应答不符：%d %s", resp.StatusCode, raw)
	}
	if resp.TLS == nil || resp.TLS.Version < tls.VersionTLS12 {
		t.Errorf("应使用 TLS 1.2+：%+v", resp.TLS)
	}

	// 不信任自签证书且未配 CA 的客户端应握手失败。
	strict := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12, ServerName: "127.0.0.1"}}}
	if _, err := strict.Get(url); err == nil {
		t.Errorf("未信任 CA 的客户端应握手失败")
	}

	// 取消 ctx 后优雅退出且返回 nil。
	cancel()
	select {
	case err := <-done:
		if err != nil {
			t.Fatalf("优雅关闭应返回 nil：%v", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("Serve 未在取消后退出")
	}
	// 关闭后端口不可再连接。
	if c, err := net.DialTimeout("tcp", ln.Addr().String(), 500*time.Millisecond); err == nil {
		c.Close()
		t.Fatal("关闭后监听器仍可连接")
	}
}

func TestTunnelHandlerFuncAdapter(t *testing.T) {
	now := time.Unix(10, 0)
	f := TunnelHandlerFunc{
		PingFn: func(n time.Time) protocol.PingResponse { return protocol.PingResponse{ServerTime: n.Unix()} },
		SyncFn: func(req protocol.TunnelSyncRequest, n time.Time) protocol.TunnelSyncResponse {
			return protocol.TunnelSyncResponse{Slot: policy.SlotNight, ServerTime: n.Unix() + int64(len(req.Jobs))}
		},
	}
	var h TunnelHandler = f
	if p := h.Ping(now); p.ServerTime != 10 {
		t.Fatalf("Ping 适配不符：%+v", p)
	}
	if r := h.Sync(protocol.TunnelSyncRequest{Jobs: []protocol.Job{{}, {}}}, now); r.Slot != policy.SlotNight || r.ServerTime != 12 {
		t.Fatalf("Sync 适配不符：%+v", r)
	}
}

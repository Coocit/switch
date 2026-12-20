package client

import (
	"compress/gzip"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

// testCert 生成自签证书（用于 TLS / mTLS 测试），返回证书 PEM、私钥 PEM 与 tls.Certificate。
func testCert(t *testing.T, cn string, dnsNames []string, isCA bool) (certPEM, keyPEM []byte, cert tls.Certificate) {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	tmpl := &x509.Certificate{
		SerialNumber:          serial,
		Subject:               pkix.Name{CommonName: cn},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:           []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		BasicConstraintsValid: true,
		IsCA:                  isCA,
		DNSNames:              dnsNames,
		IPAddresses:           []net.IP{net.ParseIP("127.0.0.1")},
	}
	if isCA {
		tmpl.Subject.Organization = []string{"NetOps Test CA"}
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, tmpl, &key.PublicKey, key)
	if err != nil {
		t.Fatal(err)
	}
	certPEM = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM = pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	cert, err = tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	return certPEM, keyPEM, cert
}

// testCAAndLeaf 生成独立 CA 与其签发的服务器/客户端叶证书（证书链可被标准 x509 校验）。
func testCAAndLeaf(t *testing.T, cn string, dnsNames []string) (caPEM, leafCertPEM, leafKeyPEM []byte, leaf tls.Certificate) {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caSerial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	caTmpl := &x509.Certificate{
		SerialNumber:          caSerial,
		Subject:               pkix.Name{CommonName: cn + "-ca", Organization: []string{"NetOps Test CA"}},
		NotBefore:             time.Now().Add(-time.Hour),
		NotAfter:              time.Now().Add(24 * time.Hour),
		KeyUsage:              x509.KeyUsageDigitalSignature | x509.KeyUsageCertSign,
		BasicConstraintsValid: true,
		IsCA:                  true,
		MaxPathLen:            0,
		MaxPathLenZero:        true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, err := x509.ParseCertificate(caDER)
	if err != nil {
		t.Fatal(err)
	}
	caPEM = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})

	leafKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	leafSerial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	leafTmpl := &x509.Certificate{
		SerialNumber: leafSerial,
		Subject:      pkix.Name{CommonName: cn},
		NotBefore:    time.Now().Add(-time.Hour),
		NotAfter:     time.Now().Add(24 * time.Hour),
		KeyUsage:     x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage:  []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		DNSNames:     dnsNames,
		IPAddresses:  []net.IP{net.ParseIP("127.0.0.1")},
	}
	leafDER, err := x509.CreateCertificate(rand.Reader, leafTmpl, caCert, &leafKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	leafCertPEM = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: leafDER})
	keyDER, err := x509.MarshalECPrivateKey(leafKey)
	if err != nil {
		t.Fatal(err)
	}
	leafKeyPEM = pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	leaf, err = tls.X509KeyPair(leafCertPEM, leafKeyPEM)
	if err != nil {
		t.Fatal(err)
	}
	return caPEM, leafCertPEM, leafKeyPEM, leaf
}

func envelopeOK(t *testing.T, data any) []byte {
	t.Helper()
	raw, err := json.Marshal(data)
	if err != nil {
		t.Fatal(err)
	}
	env, _ := json.Marshal(map[string]any{"code": "OK", "message": "success", "data": json.RawMessage(raw), "traceId": "t"})
	return env
}

func TestRegisterPingAndCredentials(t *testing.T) {
	var mu sync.Mutex
	var lastRegister protocol.RegisterRequest
	var lastTrace string
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		lastTrace = r.Header.Get("X-Trace-Id")
		mu.Unlock()
		switch r.URL.Path {
		case "/internal/v1/register":
			if r.Method != http.MethodPost || r.Header.Get("Content-Type") != "application/json" {
				t.Errorf("注册请求方法或 Content-Type 不符：%s %s", r.Method, r.Header.Get("Content-Type"))
			}
			if r.Header.Get(protocol.HeaderCollectorToken) != "" {
				t.Errorf("注册请求不应携带采集器令牌")
			}
			body, _ := io.ReadAll(r.Body)
			mu.Lock()
			_ = json.Unmarshal(body, &lastRegister)
			mu.Unlock()
			w.Header().Set("Content-Type", "application/json")
			_, _ = w.Write(envelopeOK(t, protocol.RegisterResponse{SiteID: "s-1", CollectorID: "c-1", CollectorToken: "ct_abc", HeartbeatIntervalSec: 30}))
		case "/internal/v1/ping":
			if r.Method != http.MethodGet {
				t.Errorf("ping 方法=%s", r.Method)
			}
			if r.Header.Get(protocol.HeaderCollectorToken) != "" {
				t.Errorf("ping 不应携带令牌")
			}
			_, _ = w.Write(envelopeOK(t, protocol.PingResponse{OK: true, Protocol: "internal/v1", ServerTime: 123}))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()

	c, err := New(Options{BaseURL: srv.URL + "/", TraceID: func() string { return "trace-fixed" }, UserAgent: "netops-edge-test"})
	if err != nil {
		t.Fatal(err)
	}
	reg, err := c.Register(context.Background(), protocol.RegisterRequest{
		SiteCode: "SH-BROKER-01", EnrollToken: "et_once", Role: "collector", Name: "jump-01", Version: "0.1.0-m0.3", Arch: "amd64",
		Capabilities: protocol.Capabilities{ICMP: "socket", Syslog: false, Trap: false},
	})
	if err != nil {
		t.Fatalf("Register: %v", err)
	}
	if reg.SiteID != "s-1" || reg.CollectorID != "c-1" || reg.CollectorToken != "ct_abc" || reg.HeartbeatIntervalSec != 30 {
		t.Fatalf("注册响应不符：%+v", reg)
	}
	mu.Lock()
	if lastRegister.SiteCode != "SH-BROKER-01" || lastRegister.EnrollToken != "et_once" || lastRegister.Role != "collector" ||
		lastRegister.Arch != "amd64" || lastRegister.Capabilities.ICMP != "socket" || lastRegister.Version != "0.1.0-m0.3" {
		t.Errorf("注册请求体不符：%+v", lastRegister)
	}
	if lastTrace != "trace-fixed" {
		t.Errorf("X-Trace-Id=%q，期望 trace-fixed", lastTrace)
	}
	mu.Unlock()

	ping, err := c.Ping(context.Background())
	if err != nil || !ping.OK || ping.Protocol != "internal/v1" || ping.ServerTime != 123 {
		t.Fatalf("Ping: %+v err=%v", ping, err)
	}
	c.SetCredentials("c-1", "ct_abc")
	if id, token := c.Credentials(); id != "c-1" || token != "ct_abc" {
		t.Fatalf("凭据不符：%s %s", id, token)
	}
}

func TestHeartbeatParsesPolicyAndJobs(t *testing.T) {
	var gotHeaders http.Header
	var gotBody protocol.HeartbeatRequest
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/internal/v1/heartbeat" || r.Method != http.MethodPost {
			t.Errorf("路径或方法不符：%s %s", r.Method, r.URL.Path)
		}
		if r.Header.Get("Content-Encoding") != "" {
			t.Errorf("心跳请求体不应压缩")
		}
		gotHeaders = r.Header.Clone()
		body, _ := io.ReadAll(r.Body)
		_ = json.Unmarshal(body, &gotBody)
		// 与中心 InternalController.doHeartbeat 的 data 结构一致。
		resp := map[string]any{
			"ok": true, "serverTime": 1700000000000, "pendingJobs": 2, "policyVersion": "v-9",
			"policy": map[string]any{
				"slot": "TRADING", "nextSwitchAt": 1700003600000, "tradingDay": true,
				"slotParams": map[string]any{
					"trading":   map[string]any{"criticalIntervalSec": 120, "normalIntervalSec": 300, "maxConcurrentDevices": 4, "minRequestIntervalMs": 200},
					"postClose": map[string]any{"intervalSec": 60, "allowFullWalk": true},
					"standard":  map[string]any{"intervalSec": 60, "allowFullWalk": true},
					"night":     map[string]any{"intervalSec": 30, "allowFullWalk": false},
				},
			},
			"jobs": []map[string]any{
				{"protocol": "job/v0", "jobId": "j-d-1", "siteId": "s-1", "deviceId": "d-1", "target": "10.0.0.1", "credentialRef": "cred://d-1/snmp",
					"ops":         []map[string]any{{"op": "get", "oids": []string{"1.3.6.1.2.1.1.3.0"}}, {"op": "walk", "oid": "1.3.6.1.2.1.2.2.1.2", "maxRows": 64}},
					"intervalSec": 60, "timeoutMs": 3000, "retries": 1, "slot": "TRADING", "unknownField": "ignored"},
			},
		}
		_, _ = w.Write(envelopeOK(t, resp))
	}))
	defer srv.Close()
	c, _ := New(Options{BaseURL: srv.URL, CollectorID: "c-1", CollectorToken: "ct_abc"})
	resp, err := c.Heartbeat(context.Background(), protocol.HeartbeatRequest{
		CollectorID: "c-1", SiteID: "s-1", Version: "0.1.0-m0.3", Slot: "TRADING", Queue: protocol.QueueInfo{Count: 3, Bytes: 900},
		LastCollectedAt: 1700000000000, ClientTimeMs: 1700000000123,
	})
	if err != nil {
		t.Fatalf("Heartbeat: %v", err)
	}
	if gotHeaders.Get("X-Collector-Id") != "c-1" || gotHeaders.Get("X-Collector-Token") != "ct_abc" {
		t.Fatalf("采集器认证头不符：%v", gotHeaders)
	}
	if gotHeaders.Get("X-Trace-Id") == "" {
		t.Fatal("应自动生成 X-Trace-Id")
	}
	if gotBody.Queue.Count != 3 || gotBody.Queue.Bytes != 900 || gotBody.ClientTimeMs != 1700000000123 || gotBody.Slot != "TRADING" {
		t.Fatalf("心跳请求体不符：%+v", gotBody)
	}
	if !resp.OK || resp.PendingJobs != 2 || resp.PolicyVersion != "v-9" || resp.ServerTime != 1700000000000 {
		t.Fatalf("心跳响应不符：%+v", resp)
	}
	if resp.Policy.Slot != policy.SlotTrading || resp.Policy.NextSwitchAt != 1700003600000 || !resp.Policy.TradingDay {
		t.Fatalf("策略快照不符：%+v", resp.Policy)
	}
	sp := resp.Policy.SlotParams
	if sp.Trading.CriticalIntervalSec != 120 || sp.Trading.NormalIntervalSec != 300 || sp.Trading.MaxConcurrentDevices != 4 || sp.Trading.MinRequestIntervalMs != 200 ||
		sp.Standard.IntervalSec != 60 || !sp.Standard.AllowFullWalk || sp.Night.IntervalSec != 30 || sp.Night.AllowFullWalk || sp.PostClose.IntervalSec != 60 {
		t.Fatalf("slotParams 解析不符：%+v", sp)
	}
	if len(resp.Jobs) != 1 {
		t.Fatalf("作业数=%d", len(resp.Jobs))
	}
	job := resp.Jobs[0]
	if job.Protocol != "job/v0" || job.JobID != "j-d-1" || job.Target != "10.0.0.1" || job.CredentialRef != "cred://d-1/snmp" ||
		job.IntervalSec != 60 || job.TimeoutMs != 3000 || job.Retries != 1 || len(job.Ops) != 2 ||
		job.Ops[0].Op != "get" || len(job.Ops[0].OIDs) != 1 || job.Ops[1].Op != "walk" || job.Ops[1].OID != "1.3.6.1.2.1.2.2.1.2" || job.Ops[1].MaxRows != 64 {
		t.Fatalf("作业解析不符：%+v（未知字段应被忽略）", job)
	}
}

func TestResultsGzipAndSync(t *testing.T) {
	var mu sync.Mutex
	var lastPaths []string
	var lastEncoding string
	var lastResults []protocol.Result
	var lastSync protocol.SyncRequest
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		lastPaths = append(lastPaths, r.URL.Path)
		lastEncoding = r.Header.Get("Content-Encoding")
		mu.Unlock()
		if r.Header.Get("X-Collector-Id") != "c-1" || r.Header.Get("X-Collector-Token") != "ct_abc" {
			t.Errorf("认证头缺失：%v", r.Header)
		}
		var reader io.Reader = r.Body
		if r.Header.Get("Content-Encoding") == "gzip" {
			zr, err := gzip.NewReader(r.Body)
			if err != nil {
				t.Errorf("请求体不是合法 gzip：%v", err)
				w.WriteHeader(400)
				return
			}
			defer zr.Close()
			reader = zr
		}
		body, _ := io.ReadAll(reader)
		switch r.URL.Path {
		case "/internal/v1/results":
			var req protocol.ResultsRequest
			if err := json.Unmarshal(body, &req); err != nil {
				t.Errorf("results 请求体解析失败：%v", err)
			}
			mu.Lock()
			lastResults = req.Results
			mu.Unlock()
			_, _ = w.Write(envelopeOK(t, protocol.ResultsResponse{Accepted: len(req.Results), Duplicate: 0, Rejected: 0, Results: []protocol.IngestOutcome{{JobID: "j-d-1", DeviceID: "d-1", Status: "accepted", Message: ""}}}))
		case "/internal/v1/sync":
			var req protocol.SyncRequest
			if err := json.Unmarshal(body, &req); err != nil {
				t.Errorf("sync 请求体解析失败：%v", err)
			}
			mu.Lock()
			lastSync = req
			mu.Unlock()
			_, _ = w.Write(envelopeOK(t, map[string]any{
				"ok": true,
				"heartbeat": map[string]any{"ok": true, "serverTime": 1, "pendingJobs": 0, "policyVersion": "v1",
					"policy": map[string]any{"slot": "STANDARD", "nextSwitchAt": 0, "tradingDay": false},
					"jobs":   []any{}},
				"results": map[string]any{"accepted": 1, "duplicate": 0, "rejected": 0, "results": []any{}},
			}))
		default:
			http.NotFound(w, r)
		}
	}))
	defer srv.Close()
	c, _ := New(Options{BaseURL: srv.URL, CollectorID: "c-1", CollectorToken: "ct_abc"})
	res := protocol.Result{
		Protocol: "result/v0", JobID: "j-d-1", SiteID: "s-1", DeviceID: "d-1", CollectedAt: 1700000000123,
		Values:    []protocol.ResultValue{{OID: "1.3.6.1.2.1.1.3.0", Type: "timeticks", Value: uint64(100)}, {OID: "1.3.6.1.2.1.2.2.1.10.1", Index: "1", Type: "counter64", Value: uint64(123456789)}},
		Truncated: false,
	}
	out, err := c.Results(context.Background(), []protocol.Result{res})
	if err != nil {
		t.Fatalf("Results: %v", err)
	}
	if out.Accepted != 1 || len(out.Results) != 1 || out.Results[0].Status != "accepted" {
		t.Fatalf("结果上报响应不符：%+v", out)
	}
	mu.Lock()
	if lastEncoding != "gzip" {
		t.Errorf("结果上报应 gzip 压缩，实际 Content-Encoding=%q", lastEncoding)
	}
	if len(lastResults) != 1 || lastResults[0].JobID != "j-d-1" || len(lastResults[0].Values) != 2 || lastResults[0].Values[1].Index != "1" {
		t.Errorf("上报的结果不符：%+v", lastResults)
	}
	mu.Unlock()

	syncResp, err := c.Sync(context.Background(), protocol.SyncRequest{
		Heartbeat: protocol.HeartbeatRequest{CollectorID: "c-1", Queue: protocol.QueueInfo{Count: 1, Bytes: 10}},
		Results:   []protocol.Result{res},
	})
	if err != nil {
		t.Fatalf("Sync: %v", err)
	}
	if !syncResp.OK || syncResp.Heartbeat.PolicyVersion != "v1" || syncResp.Heartbeat.Policy.Slot != policy.SlotStandard || syncResp.Results == nil || syncResp.Results.Accepted != 1 {
		t.Fatalf("sync 响应不符：%+v", syncResp)
	}
	mu.Lock()
	if lastEncoding != "gzip" || lastPaths[len(lastPaths)-1] != "/internal/v1/sync" || lastSync.Heartbeat.Queue.Count != 1 || len(lastSync.Results) != 1 {
		t.Errorf("sync 请求不符：enc=%s paths=%v sync=%+v", lastEncoding, lastPaths, lastSync)
	}
	mu.Unlock()

	// 空结果不发请求；超过 1000 条直接拒绝。
	if _, err := c.Results(context.Background(), nil); err != nil {
		t.Fatalf("空结果应直接返回：%v", err)
	}
	many := make([]protocol.Result, 1001)
	if _, err := c.Results(context.Background(), many); err == nil || !strings.Contains(err.Error(), "1000") {
		t.Fatalf("超过 1000 条应报错：%v", err)
	}
	if _, err := c.Sync(context.Background(), protocol.SyncRequest{Results: many}); err == nil {
		t.Fatal("sync 超过 1000 条应报错")
	}
}

func TestErrorMapping(t *testing.T) {
	cases := []struct {
		name       string
		status     int
		body       string
		wantCode   string
		unauth     bool
		rateLimit  bool
		wantErrSub string
	}{
		{"401 吊销", 401, `{"code":"NOP-2002","message":"采集器已吊销或不存在","data":null,"traceId":"t"}`, "NOP-2002", true, false, "采集器已吊销"},
		{"401 认证失败", 401, `{"code":"NOP-2001","message":"采集器认证失败","data":null,"traceId":"t"}`, "NOP-2001", true, false, "认证失败"},
		{"400 校验失败", 400, `{"code":"NOP-1001","message":"缺少 results","data":null,"traceId":"t"}`, "NOP-1001", false, false, "缺少 results"},
		{"429 限流", 429, `{"code":"NOP-4001","message":"请求过于频繁","data":null,"traceId":"t"}`, "NOP-4001", false, true, "频繁"},
		{"500 非 JSON", 500, `upstream exploded`, "", false, false, "upstream exploded"},
		{"503 空响应体", 503, ``, "", false, false, "Service Unavailable"},
		{"200 业务错误码", 200, `{"code":"NOP-3001","message":"站点不存在","data":null,"traceId":"t"}`, "NOP-3001", false, false, "站点不存在"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				w.WriteHeader(tc.status)
				_, _ = w.Write([]byte(tc.body))
			}))
			defer srv.Close()
			c, _ := New(Options{BaseURL: srv.URL})
			_, err := c.Heartbeat(context.Background(), protocol.HeartbeatRequest{})
			if err == nil {
				t.Fatal("应返回错误")
			}
			var ae *APIError
			if !errors.As(err, &ae) {
				t.Fatalf("应为 *APIError：%T %v", err, err)
			}
			if ae.StatusCode != tc.status || ae.Code != tc.wantCode {
				t.Fatalf("错误映射不符：%+v", ae)
			}
			if !strings.Contains(ae.Error(), tc.wantErrSub) {
				t.Fatalf("错误信息=%q，应包含 %q", ae.Error(), tc.wantErrSub)
			}
			if IsUnauthorized(err) != tc.unauth {
				t.Fatalf("IsUnauthorized=%v，期望 %v", IsUnauthorized(err), tc.unauth)
			}
			if IsRateLimited(err) != tc.rateLimit {
				t.Fatalf("IsRateLimited=%v，期望 %v", IsRateLimited(err), tc.rateLimit)
			}
		})
	}
	t.Run("数据段非法 JSON", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte(`{"code":"OK","data":"not-an-object"}`))
		}))
		defer srv.Close()
		c, _ := New(Options{BaseURL: srv.URL})
		if _, err := c.Ping(context.Background()); err == nil || !strings.Contains(err.Error(), "解析中心响应数据失败") {
			t.Fatalf("数据段类型不符应报错：%v", err)
		}
	})
	t.Run("响应不是 JSON", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			_, _ = w.Write([]byte(`<html>bad gateway</html>`))
		}))
		defer srv.Close()
		c, _ := New(Options{BaseURL: srv.URL})
		if _, err := c.Ping(context.Background()); err == nil || !strings.Contains(err.Error(), "解析中心响应失败") {
			t.Fatalf("非 JSON 响应应报错：%v", err)
		}
	})
	t.Run("网络不可达", func(t *testing.T) {
		srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {}))
		url := srv.URL
		srv.Close()
		c, _ := New(Options{BaseURL: url, Timeout: 2 * time.Second})
		if _, err := c.Ping(context.Background()); err == nil || !strings.Contains(err.Error(), "请求中心失败") {
			t.Fatalf("连接失败应报错：%v", err)
		}
	})
}

func TestNewAndTLSConfig(t *testing.T) {
	if _, err := New(Options{BaseURL: "  "}); err == nil {
		t.Fatal("空地址应报错")
	}
	if _, err := BuildTLSConfig(filepath.Join(t.TempDir(), "missing.pem"), "", "", false); err == nil {
		t.Fatal("CA 文件不存在应报错")
	}
	badCA := filepath.Join(t.TempDir(), "bad.pem")
	_ = os.WriteFile(badCA, []byte("not a pem"), 0o600)
	if _, err := BuildTLSConfig(badCA, "", "", false); err == nil {
		t.Fatal("非法 CA PEM 应报错")
	}
	if _, err := BuildTLSConfig("", "only-cert.pem", "", false); err == nil {
		t.Fatal("只配证书不配私钥应报错")
	}

	caPEM, _, _ := testCert(t, "test-ca", nil, true)
	certPEM, keyPEM, _ := testCert(t, "client", nil, false)
	dir := t.TempDir()
	caFile := filepath.Join(dir, "ca.pem")
	certFile := filepath.Join(dir, "client.pem")
	keyFile := filepath.Join(dir, "client.key")
	_ = os.WriteFile(caFile, caPEM, 0o600)
	_ = os.WriteFile(certFile, certPEM, 0o600)
	_ = os.WriteFile(keyFile, keyPEM, 0o600)
	cfg, err := BuildTLSConfig(caFile, certFile, keyFile, false)
	if err != nil {
		t.Fatalf("BuildTLSConfig: %v", err)
	}
	if cfg.MinVersion != tls.VersionTLS12 || cfg.RootCAs == nil || len(cfg.Certificates) != 1 || cfg.InsecureSkipVerify {
		t.Fatalf("TLS 配置不符：%+v", cfg)
	}
	if _, err := BuildTLSConfig(caFile, filepath.Join(dir, "nope.pem"), keyFile, false); err == nil {
		t.Fatal("客户端证书文件不存在应报错")
	}
	cfg2, err := BuildTLSConfig("", "", "", true)
	if err != nil || !cfg2.InsecureSkipVerify || cfg2.RootCAs != nil {
		t.Fatalf("跳过校验配置不符：%+v err=%v", cfg2, err)
	}
}

func TestNewTraceID(t *testing.T) {
	seen := map[string]bool{}
	for i := 0; i < 50; i++ {
		id := NewTraceID()
		if len(id) != 16 {
			t.Fatalf("追踪 ID 应为 16 位十六进制：%q", id)
		}
		for _, c := range id {
			if !strings.ContainsRune("0123456789abcdef", c) {
				t.Fatalf("追踪 ID 含非法字符：%q", id)
			}
		}
		if seen[id] {
			t.Fatalf("追踪 ID 重复：%s", id)
		}
		seen[id] = true
	}
}

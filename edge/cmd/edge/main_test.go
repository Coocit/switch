package main

import (
	"bytes"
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
	"fmt"
	"io"
	"math/big"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coocit/switch/edge/internal/buildinfo"
	"github.com/coocit/switch/edge/internal/collector"
	"github.com/coocit/switch/edge/internal/config"
	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
	"github.com/coocit/switch/edge/internal/queue"
)

func captureStdout(t *testing.T, fn func() int) (int, string) {
	t.Helper()
	old := os.Stdout
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	os.Stdout = w
	code := fn()
	_ = w.Close()
	os.Stdout = old
	out, _ := io.ReadAll(r)
	_ = r.Close()
	return code, string(out)
}

func writePolicyState(t *testing.T, dir string, snap *policy.Snapshot) {
	t.Helper()
	st := policy.State{PolicyVersion: "pv-test", Snapshot: snap, Local: policy.DefaultLocalPolicy(), UpdatedAt: 1}
	raw, err := json.MarshalIndent(st, "", "  ")
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, policyFileName), raw, 0o600); err != nil {
		t.Fatal(err)
	}
}

func TestRunDispatch(t *testing.T) {
	missing := filepath.Join(t.TempDir(), "missing.yaml")
	tmp := t.TempDir()

	if code := run(nil); code != 2 {
		t.Errorf("无参数应返回 2：%d", code)
	}
	if code, out := captureStdout(t, func() int { return run([]string{"help"}) }); code != 0 || !strings.Contains(out, "collector") || !strings.Contains(out, "upgrade") {
		t.Errorf("help 应返回 0 并打印用法：%d %q", code, out)
	}
	if code := run([]string{"unknown-subcommand"}); code != 2 {
		t.Errorf("未知子命令应返回 2：%d", code)
	}
	if code, out := captureStdout(t, func() int { return run([]string{"version"}) }); code != 0 || !strings.Contains(out, buildinfo.Version) || !strings.Contains(out, "netops-edge") {
		t.Errorf("version 输出不符：%d %q", code, out)
	}
	code, out := captureStdout(t, func() int { return run([]string{"version", "-json"}) })
	if code != 0 {
		t.Fatalf("version -json 应返回 0：%d", code)
	}
	var v map[string]string
	if err := json.Unmarshal([]byte(out), &v); err != nil {
		t.Fatalf("version -json 输出不是 JSON：%v（%q）", err, out)
	}
	if v["program"] != "netops-edge" || v["version"] != buildinfo.Version || v["os"] != runtime.GOOS || v["arch"] != runtime.GOARCH || v["commit"] != buildinfo.Commit {
		t.Errorf("version -json 字段不符：%v", v)
	}

	// 非法参数 / 错误用法返回 2。
	for _, args := range [][]string{
		{"version", "--no-such-flag"},
		{"collector", "--no-such-flag"},
		{"agent", "--no-such-flag"},
		{"install", "--no-such-flag"},
		{"uninstall", "--no-such-flag"},
		{"upgrade", "--no-such-flag"},
		{"upgrade"},
	} {
		if code := run(args); code != 2 {
			t.Errorf("run(%v)=%d，期望 2", args, code)
		}
	}

	// 配置文件不存在 / 角色非法返回 1。
	if code := run([]string{"collector", "--config", missing}); code != 1 {
		t.Errorf("collector 缺配置应返回 1：%d", code)
	}
	if code := run([]string{"agent", "--config", missing}); code != 1 {
		t.Errorf("agent 缺配置应返回 1：%d", code)
	}
	if code := run([]string{"install", "--role", "bad", "--root", tmp}); code != 1 {
		t.Errorf("install 非法角色应返回 1：%d", code)
	}
	if code := run([]string{"uninstall", "--role", "bad", "--root", tmp}); code != 1 {
		t.Errorf("uninstall 非法角色应返回 1：%d", code)
	}
}

func TestRunUpgradeExitCodes(t *testing.T) {
	dir := t.TempDir()
	pkg := filepath.Join(dir, "netops-edge-new")
	if err := os.WriteFile(pkg, []byte("NEW"), 0o755); err != nil {
		t.Fatal(err)
	}
	current := filepath.Join(dir, "opt", "bin", "netops-edge")
	if err := os.MkdirAll(filepath.Dir(current), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(current, []byte("OLD"), 0o755); err != nil {
		t.Fatal(err)
	}
	prev := filepath.Join(dir, "opt", "prev")

	// 交易时段（中心快照 TRADING 且无切换点）→ 退出码 3，旧版本不变。
	stateTrading := filepath.Join(dir, "state-trading")
	if err := os.MkdirAll(stateTrading, 0o755); err != nil {
		t.Fatal(err)
	}
	writePolicyState(t, stateTrading, &policy.Snapshot{Slot: policy.SlotTrading, NextSwitchAt: 0, TradingDay: true, SlotParams: policy.DefaultSlotParams()})
	code, _ := captureStdout(t, func() int {
		return run([]string{"upgrade", "--from", pkg, "--current", current, "--prev-dir", prev, "--state-dir", stateTrading})
	})
	if code != 3 {
		t.Fatalf("交易时段升级应返回 3：%d", code)
	}
	if raw, _ := os.ReadFile(current); string(raw) != "OLD" {
		t.Fatalf("交易时段拒绝后旧版本被改动：%q", raw)
	}

	// 非交易档位但未提供公钥（内置公钥为空）→ fail closed，退出码 1。
	stateStd := filepath.Join(dir, "state-std")
	if err := os.MkdirAll(stateStd, 0o755); err != nil {
		t.Fatal(err)
	}
	writePolicyState(t, stateStd, &policy.Snapshot{Slot: policy.SlotStandard, NextSwitchAt: 0, SlotParams: policy.DefaultSlotParams()})
	code, _ = captureStdout(t, func() int {
		return run([]string{"upgrade", "--from", pkg, "--current", current, "--prev-dir", prev, "--state-dir", stateStd})
	})
	if code != 1 {
		t.Fatalf("无公钥升级应返回 1：%d", code)
	}
	if raw, _ := os.ReadFile(current); string(raw) != "OLD" {
		t.Fatalf("验签失败后旧版本被改动：%q", raw)
	}

	// 位置参数形式 + 非法公钥 → 退出码 1。
	code, _ = captureStdout(t, func() int {
		return run([]string{"upgrade", pkg, "--current", current, "--prev-dir", prev, "--state-dir", stateStd, "--public-key", "not-base64"})
	})
	if code != 1 {
		t.Fatalf("非法公钥应返回 1：%d", code)
	}
}

func TestDecodeQueueItems(t *testing.T) {
	good := `{"protocol":"result/v0","jobId":"j-1","siteId":"s-1","deviceId":"d-1","collectedAt":1700000000000,"values":[],"truncated":false,"error":null}`
	items := []queue.Item{
		{ID: "id-1", Result: json.RawMessage(good)},
		{ID: "id-2", Result: json.RawMessage(`{not json`)},
		{ID: "id-3", Result: json.RawMessage(`{"protocol":"result/v0","jobId":"","deviceId":"d-2"}`)},
		{ID: "id-4", Result: json.RawMessage(`{"protocol":"result/v0","jobId":"j-2","deviceId":"d-3","collectedAt":1,"values":null,"error":{"code":"TIMEOUT","message":"超时"}}`)},
	}
	results, sent, corrupt := decodeQueueItems(items)
	if len(results) != 2 || len(sent) != 2 || len(corrupt) != 2 {
		t.Fatalf("分类不符：results=%d sent=%d corrupt=%d", len(results), len(sent), len(corrupt))
	}
	if results[0].JobID != "j-1" || results[0].DeviceID != "d-1" || results[0].CollectedAt != 1700000000000 || results[0].Error != nil {
		t.Fatalf("第 1 条结果不符：%+v", results[0])
	}
	if results[1].JobID != "j-2" || results[1].Error == nil || results[1].Error.Code != protocol.ErrTimeout {
		t.Fatalf("第 2 条结果不符：%+v", results[1])
	}
	if sent[0] != "id-1" || sent[1] != "id-4" || corrupt[0] != "id-2" || corrupt[1] != "id-3" {
		t.Fatalf("ID 分类不符：sent=%v corrupt=%v", sent, corrupt)
	}
	r, s, c := decodeQueueItems(nil)
	if r != nil || s != nil || c != nil {
		t.Fatalf("空输入应返回 nil：%v %v %v", r, s, c)
	}
}

func TestCollectorCredentialsFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "state", credentialsFile)
	if _, found, err := loadCollectorCredentials(path); err != nil || found {
		t.Fatalf("文件不存在应返回 found=false：%v %v", found, err)
	}
	want := collectorCredentials{SiteID: "site-1", CollectorID: "col-1", CollectorToken: "ct_secret_token", CenterURL: "https://center:443"}
	if err := saveCollectorCredentials(path, want); err != nil {
		t.Fatalf("saveCollectorCredentials: %v", err)
	}
	got, found, err := loadCollectorCredentials(path)
	if err != nil || !found || got != want {
		t.Fatalf("读取不符：%+v %v %v", got, found, err)
	}
	if runtime.GOOS != "windows" {
		fi, _ := os.Stat(path)
		if perm := fi.Mode().Perm(); perm != 0o600 {
			t.Fatalf("身份文件权限=%o，期望 600", perm)
		}
	}
	entries, _ := os.ReadDir(filepath.Dir(path))
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".credentials-") {
			t.Fatalf("残留临时文件：%s", e.Name())
		}
	}
	// 内容不完整视为未注册。
	partial := filepath.Join(dir, "partial.json")
	_ = os.WriteFile(partial, []byte(`{"siteId":"s","collectorId":"c"}`), 0o600)
	if _, found, err := loadCollectorCredentials(partial); err != nil || found {
		t.Fatalf("内容不完整应返回 found=false：%v %v", found, err)
	}
	// 非法 JSON 报错。
	bad := filepath.Join(dir, "bad.json")
	_ = os.WriteFile(bad, []byte("{bad"), 0o600)
	if _, _, err := loadCollectorCredentials(bad); err == nil {
		t.Fatal("非法 JSON 应报错")
	}
	// 路径为目录报错。
	if _, _, err := loadCollectorCredentials(dir); err == nil {
		t.Fatal("目录路径应报错")
	}
}

// ---------- 测试 PKI ----------

type testPKI struct {
	caPEM, certPEM, keyPEM []byte
	cert                   tls.Certificate
	pool                   *x509.CertPool
}

func newTestPKI(t *testing.T, cn string) testPKI {
	t.Helper()
	caKey, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	caSerial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	caTmpl := &x509.Certificate{
		SerialNumber: caSerial, Subject: pkix.Name{CommonName: cn + "-ca"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
		KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature, BasicConstraintsValid: true, IsCA: true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, _ := x509.ParseCertificate(caDER)
	caPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})

	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	serial, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
	tmpl := &x509.Certificate{
		SerialNumber: serial, Subject: pkix.Name{CommonName: cn},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
		KeyUsage:    x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth, x509.ExtKeyUsageClientAuth},
		DNSNames:    []string{"localhost"}, IPAddresses: []net.IP{net.ParseIP("127.0.0.1")},
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, caCert, &key.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
	keyDER, err := x509.MarshalECPrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	keyPEM := pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: keyDER})
	pair, err := tls.X509KeyPair(certPEM, keyPEM)
	if err != nil {
		t.Fatal(err)
	}
	pool := x509.NewCertPool()
	pool.AddCert(caCert)
	return testPKI{caPEM: caPEM, certPEM: certPEM, keyPEM: keyPEM, cert: pair, pool: pool}
}

func (p testPKI) writeFiles(t *testing.T, dir string) (caFile, certFile, keyFile string) {
	t.Helper()
	caFile = filepath.Join(dir, "ca.pem")
	certFile = filepath.Join(dir, "server.pem")
	keyFile = filepath.Join(dir, "server.key")
	for f, data := range map[string][]byte{caFile: p.caPEM, certFile: p.certPEM, keyFile: p.keyPEM} {
		if err := os.WriteFile(f, data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	return
}

func freeLoopbackAddr(t *testing.T) string {
	t.Helper()
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	_ = ln.Close()
	return addr
}

// ---------- 假 SNMP ----------

type fakeSNMPFactory struct {
	mu      sync.Mutex
	targets []string
	creds   []collector.Credential
}

func (f *fakeSNMPFactory) Open(target string, cred collector.Credential, timeout time.Duration) (collector.SNMPClient, error) {
	f.mu.Lock()
	f.targets = append(f.targets, target)
	f.creds = append(f.creds, cred)
	f.mu.Unlock()
	if target == "10.0.0.99" {
		return nil, errors.New("no route to host")
	}
	return &fakeSNMPClient{}, nil
}

type fakeSNMPClient struct{}

func (c *fakeSNMPClient) Get(oids []string) ([]collector.SNMPValue, error) {
	out := make([]collector.SNMPValue, 0, len(oids))
	for _, o := range oids {
		out = append(out, collector.SNMPValue{OID: o, Type: "timeticks", Value: uint64(123456)})
	}
	return out, nil
}

func (c *fakeSNMPClient) Walk(rootOID string, maxRows int) ([]collector.SNMPValue, bool, error) {
	return nil, false, nil
}

func (c *fakeSNMPClient) Close() error { return nil }

// ---------- 假中心（direct 模式） ----------

type fakeCenter struct {
	mu           sync.Mutex
	registerReqs []protocol.RegisterRequest
	heartbeats   []protocol.HeartbeatRequest
	heartbeatHdr []http.Header
	results      []protocol.Result
	resultHdrs   []http.Header
	jobs         []protocol.Job
	snap         policy.Snapshot
}

func newFakeCenter() *fakeCenter {
	return &fakeCenter{
		snap: policy.Snapshot{Slot: policy.SlotStandard, NextSwitchAt: 0, TradingDay: false, SlotParams: policy.DefaultSlotParams()},
		jobs: []protocol.Job{{
			Protocol: protocol.JobProtocol, JobID: "job-1", SiteID: "site-1", DeviceID: "dev-1", Target: "10.0.0.1",
			CredentialRef: "cred://dev-1/snmp", IntervalSec: 60, TimeoutMs: 2000, Retries: 0, Slot: policy.SlotStandard,
			Ops: []protocol.JobOp{{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}}},
		}},
	}
}

func writeEnv(w http.ResponseWriter, status int, code, message string, data any) {
	env := map[string]any{"code": code, "message": message, "traceId": "trace-fake"}
	if data != nil {
		raw, _ := json.Marshal(data)
		env["data"] = json.RawMessage(raw)
	}
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(env)
}

func (f *fakeCenter) handler(t *testing.T) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/internal/v1/register":
			var req protocol.RegisterRequest
			if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
				t.Errorf("注册请求解析失败：%v", err)
			}
			f.mu.Lock()
			f.registerReqs = append(f.registerReqs, req)
			f.mu.Unlock()
			writeEnv(w, 200, "OK", "success", protocol.RegisterResponse{SiteID: "site-1", CollectorID: "col-1", CollectorToken: "ct_token_123", HeartbeatIntervalSec: 1})
		case "/internal/v1/heartbeat":
			if r.Header.Get("X-Collector-Id") != "col-1" || r.Header.Get("X-Collector-Token") != "ct_token_123" {
				writeEnv(w, 401, "NOP-2002", "采集器认证失败", nil)
				return
			}
			var req protocol.HeartbeatRequest
			_ = json.NewDecoder(r.Body).Decode(&req)
			f.mu.Lock()
			f.heartbeats = append(f.heartbeats, req)
			f.heartbeatHdr = append(f.heartbeatHdr, r.Header.Clone())
			resp := map[string]any{"ok": true, "serverTime": time.Now().UnixMilli(), "pendingJobs": len(f.jobs), "policyVersion": "pv-1", "policy": f.snap, "jobs": f.jobs}
			f.mu.Unlock()
			writeEnv(w, 200, "OK", "success", resp)
		case "/internal/v1/results":
			if r.Header.Get("X-Collector-Id") != "col-1" || r.Header.Get("X-Collector-Token") != "ct_token_123" {
				writeEnv(w, 401, "NOP-2002", "采集器认证失败", nil)
				return
			}
			var reader io.Reader = r.Body
			if r.Header.Get("Content-Encoding") == "gzip" {
				zr, err := gzip.NewReader(r.Body)
				if err != nil {
					t.Errorf("results 请求体不是合法 gzip：%v", err)
					w.WriteHeader(400)
					return
				}
				defer zr.Close()
				reader = zr
			} else {
				t.Errorf("results 请求应使用 gzip 压缩")
			}
			raw, _ := io.ReadAll(reader)
			var req protocol.ResultsRequest
			if err := json.Unmarshal(raw, &req); err != nil {
				t.Errorf("results 请求解析失败：%v", err)
				w.WriteHeader(400)
				return
			}
			f.mu.Lock()
			f.results = append(f.results, req.Results...)
			f.resultHdrs = append(f.resultHdrs, r.Header.Clone())
			n := len(req.Results)
			f.mu.Unlock()
			writeEnv(w, 200, "OK", "success", protocol.ResultsResponse{Accepted: n, Results: []protocol.IngestOutcome{}})
		default:
			http.NotFound(w, r)
		}
	})
}

func (f *fakeCenter) resultCount() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.results)
}

func waitFor(t *testing.T, timeout time.Duration, cond func() bool, what string) {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for time.Now().Before(deadline) {
		if cond() {
			return
		}
		time.Sleep(50 * time.Millisecond)
	}
	t.Fatalf("等待超时：%s", what)
}

func TestCollectorDirectEndToEnd(t *testing.T) {
	center := newFakeCenter()
	srv := httptest.NewServer(center.handler(t))
	defer srv.Close()

	fakeSNMP := &fakeSNMPFactory{}
	oldFactory := snmpFactory
	snmpFactory = func() collector.SNMPFactory { return fakeSNMP }
	defer func() { snmpFactory = oldFactory }()

	stateDir := t.TempDir()
	cfg := config.DefaultCollector()
	cfg.Site = config.SiteConfig{Code: "SH-IDC-01", Name: "上海自建机房", AccessMode: config.AccessModeDirect}
	cfg.Center.URL = srv.URL
	cfg.Center.EnrollTokenRef = "secret://enroll/SH-IDC-01"
	cfg.Collector.HeartbeatSec = 1
	cfg.Collector.UploadSec = 1
	cfg.Collector.StateDir = stateDir
	cfg.Secrets = map[string]string{"enroll/SH-IDC-01": "enroll-once", "snmp/ro": "readonly-community"}
	cfg.SNMP.Default = &config.SNMPEntry{Version: "2c", CommunityRef: "secret://snmp/ro"}
	if err := cfg.Validate(); err != nil {
		t.Fatalf("测试配置无效：%v", err)
	}

	var logs []string
	var logMu sync.Mutex
	logf := func(format string, args ...any) {
		logMu.Lock()
		logs = append(logs, fmt.Sprintf(format, args...))
		logMu.Unlock()
	}
	rt, err := newCollectorRuntime(cfg, stateDir, collector.ICMPCapability{Mode: collector.ICMPModeNone}, logf)
	if err != nil {
		t.Fatalf("newCollectorRuntime: %v", err)
	}
	defer rt.close()

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- rt.runDirect(ctx) }()

	waitFor(t, 20*time.Second, func() bool { return center.resultCount() >= 1 }, "中心收到至少一条结果")
	cancel()
	select {
	case err := <-done:
		if err != nil && !errors.Is(err, context.Canceled) {
			t.Fatalf("runDirect 退出错误：%v", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("runDirect 未在取消后退出")
	}

	// 注册请求。
	center.mu.Lock()
	if len(center.registerReqs) != 1 {
		t.Fatalf("注册请求次数=%d，期望 1", len(center.registerReqs))
	}
	reg := center.registerReqs[0]
	if reg.SiteCode != "SH-IDC-01" || reg.EnrollToken != "enroll-once" || reg.Role != protocol.RoleCollector ||
		reg.Version != buildinfo.Version || reg.Arch != runtime.GOARCH || reg.Name != "" {
		t.Errorf("注册请求不符：%+v", reg)
	}
	// 心跳请求：带认证头；队列字段存在。
	if len(center.heartbeats) == 0 {
		t.Fatal("未收到心跳")
	}
	hb := center.heartbeats[0]
	if hb.CollectorID != "col-1" || hb.SiteID != "site-1" || hb.Version != buildinfo.Version || hb.ClientTimeMs <= 0 {
		t.Errorf("心跳请求体不符：%+v", hb)
	}
	if center.heartbeatHdr[0].Get("X-Trace-Id") == "" {
		t.Errorf("心跳应携带 X-Trace-Id")
	}
	// 结果：来自假 SNMP 的 timeticks 值，gzip 上报，带认证头。
	if len(center.results) < 1 {
		t.Fatal("未收到结果")
	}
	res := center.results[0]
	if res.Protocol != protocol.ResultProtocol || res.JobID != "job-1" || res.SiteID != "site-1" || res.DeviceID != "dev-1" ||
		res.CollectedAt <= 0 || res.Error != nil || len(res.Values) != 1 ||
		res.Values[0].OID != "1.3.6.1.2.1.1.3.0" || res.Values[0].Type != "timeticks" || fmt.Sprint(res.Values[0].Value) != "123456" {
		t.Errorf("结果内容不符：%+v", res)
	}
	if center.resultHdrs[0].Get("X-Collector-Id") != "col-1" || center.resultHdrs[0].Get("X-Collector-Token") != "ct_token_123" ||
		center.resultHdrs[0].Get("X-Trace-Id") == "" {
		t.Errorf("结果上报请求头不符：%v", center.resultHdrs[0])
	}
	center.mu.Unlock()

	// 假 SNMP 收到目标地址与凭据（来自本地映射）。
	fakeSNMP.mu.Lock()
	if len(fakeSNMP.targets) == 0 || fakeSNMP.targets[0] != "10.0.0.1" || fakeSNMP.creds[0].Community != "readonly-community" || fakeSNMP.creds[0].Version != "2c" {
		t.Errorf("SNMP 打开参数不符：targets=%v creds=%+v", fakeSNMP.targets, fakeSNMP.creds)
	}
	fakeSNMP.mu.Unlock()

	// 身份文件已保存且为 0600；策略副本已落盘。
	creds, found, err := loadCollectorCredentials(filepath.Join(stateDir, credentialsFile))
	if err != nil || !found || creds.CollectorID != "col-1" || creds.CollectorToken != "ct_token_123" || creds.SiteID != "site-1" || creds.CenterURL != srv.URL {
		t.Errorf("身份文件不符：%+v found=%v err=%v", creds, found, err)
	}
	if runtime.GOOS != "windows" {
		if fi, err := os.Stat(filepath.Join(stateDir, credentialsFile)); err != nil || fi.Mode().Perm() != 0o600 {
			t.Errorf("身份文件权限应为 0600：%v", err)
		}
	}
	if _, err := os.Stat(filepath.Join(stateDir, policyFileName)); err != nil {
		t.Errorf("策略副本未落盘：%v", err)
	}
	// 结果已被确认出队。
	if st := rt.queue.Stats(); st.Count != 0 {
		t.Errorf("上报成功后队列应清空：%+v", st)
	}
	// 日志不得泄露令牌或社区串。
	logMu.Lock()
	for _, l := range logs {
		if strings.Contains(l, "ct_token_123") || strings.Contains(l, "enroll-once") || strings.Contains(l, "readonly-community") {
			t.Errorf("日志泄露敏感值：%s", l)
		}
	}
	logMu.Unlock()
}

func TestCollectorTunnelEndToEnd(t *testing.T) {
	pki := newTestPKI(t, "tunnel")
	caFile, certFile, keyFile := pki.writeFiles(t, t.TempDir())

	fakeSNMP := &fakeSNMPFactory{}
	oldFactory := snmpFactory
	snmpFactory = func() collector.SNMPFactory { return fakeSNMP }
	defer func() { snmpFactory = oldFactory }()

	addr := freeLoopbackAddr(t)
	stateDir := t.TempDir()
	cfg := config.DefaultCollector()
	cfg.Site = config.SiteConfig{Code: "SH-BROKER-01", AccessMode: config.AccessModeSSHTunnel}
	cfg.Collector.Loopback = addr
	cfg.Collector.SiteTokenRef = "secret://sites/SH-BROKER-01/collector-token"
	cfg.Collector.StateDir = stateDir
	cfg.Center.TLS = config.TLSConfig{CAFile: caFile, CertFile: certFile, KeyFile: keyFile}
	cfg.Secrets = map[string]string{"sites/SH-BROKER-01/collector-token": "site-secret-token", "snmp/ro": "ro-community"}
	cfg.SNMP.Default = &config.SNMPEntry{Version: "2c", CommunityRef: "secret://snmp/ro"}
	if err := cfg.Validate(); err != nil {
		t.Fatalf("测试配置无效：%v", err)
	}
	rt, err := newCollectorRuntime(cfg, stateDir, collector.ICMPCapability{Mode: collector.ICMPModeNone}, func(string, ...any) {})
	if err != nil {
		t.Fatalf("newCollectorRuntime: %v", err)
	}
	defer rt.close()

	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan error, 1)
	go func() { done <- rt.runTunnel(ctx) }()

	hc := &http.Client{Timeout: 3 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{MinVersion: tls.VersionTLS12, RootCAs: pki.pool}}}
	pingURL := "https://" + addr + "/internal/v1/ping"
	doReq := func(method, url, token string, body []byte) (*http.Response, []byte) {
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
		if body != nil {
			req.Header.Set("Content-Type", "application/json")
		}
		resp, err := hc.Do(req)
		if err != nil {
			return nil, nil
		}
		defer resp.Body.Close()
		raw, _ := io.ReadAll(resp.Body)
		return resp, raw
	}

	// 等待回环 HTTPS 服务就绪。
	var pingRaw []byte
	waitFor(t, 10*time.Second, func() bool {
		resp, raw := doReq(http.MethodGet, pingURL, "site-secret-token", nil)
		if resp == nil || resp.StatusCode != 200 {
			return false
		}
		pingRaw = raw
		return true
	}, "隧道回环服务就绪")
	var env protocol.Envelope
	if err := json.Unmarshal(pingRaw, &env); err != nil || env.Code != "OK" {
		t.Fatalf("ping 应答不符：%s", pingRaw)
	}
	var ping protocol.PingResponse
	if err := json.Unmarshal(env.Data, &ping); err != nil || !ping.OK || ping.Protocol != protocol.InternalVersion || ping.Version != buildinfo.Version || ping.ServerTime <= 0 {
		t.Fatalf("ping 数据不符：%+v %v", ping, err)
	}
	// 错误令牌 401；未知路径 404。
	if resp, _ := doReq(http.MethodGet, pingURL, "wrong-token", nil); resp == nil || resp.StatusCode != 401 {
		t.Fatalf("错误站点令牌应 401")
	}
	if resp, _ := doReq(http.MethodGet, "https://"+addr+"/internal/v1/results", "site-secret-token", nil); resp == nil || resp.StatusCode != 404 {
		t.Fatalf("未开放路径应 404")
	}

	// 中心经隧道下发策略（NIGHT）与作业。
	syncURL := "https://" + addr + "/internal/v1/sync"
	syncBody, _ := json.Marshal(protocol.TunnelSyncRequest{
		PolicyVersion: "pv-tunnel-1",
		Policy:        &policy.Snapshot{Slot: policy.SlotNight, NextSwitchAt: 0, TradingDay: true, SlotParams: policy.DefaultSlotParams()},
		Jobs: []protocol.Job{{
			Protocol: protocol.JobProtocol, JobID: "job-t1", SiteID: "site-t", DeviceID: "dev-t1", Target: "10.0.0.1",
			CredentialRef: "cred://dev-t1/snmp", IntervalSec: 60, TimeoutMs: 2000, Slot: policy.SlotNight,
			Ops: []protocol.JobOp{{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.5.0"}}},
		}},
	})
	resp, raw := doReq(http.MethodPost, syncURL, "site-secret-token", syncBody)
	if resp == nil || resp.StatusCode != 200 {
		t.Fatalf("首次 sync 失败：%v %s", resp, raw)
	}
	_ = json.Unmarshal(raw, &env)
	var syncResp protocol.TunnelSyncResponse
	if err := json.Unmarshal(env.Data, &syncResp); err != nil || !syncResp.OK || syncResp.Slot != policy.SlotNight || syncResp.Version != buildinfo.Version {
		t.Fatalf("首次 sync 应答不符：%+v %v", syncResp, err)
	}
	if rt.scheduler.JobCount() != 1 {
		t.Fatalf("调度器作业数=%d，期望 1", rt.scheduler.JobCount())
	}
	if rt.store.Effective(time.Now()).Slot != policy.SlotNight || rt.store.State().PolicyVersion != "pv-tunnel-1" {
		t.Fatalf("策略快照未生效：%+v", rt.store.State())
	}

	// 等待采集器执行作业并排队；随后 sync 应答带回结果并出队。
	var got *protocol.Result
	// 每次同步都携带完整的策略与作业快照（中心语义：空 jobs 表示清空作业表）。
	waitFor(t, 10*time.Second, func() bool {
		resp, raw := doReq(http.MethodPost, syncURL, "site-secret-token", syncBody)
		if resp == nil || resp.StatusCode != 200 {
			return false
		}
		var e protocol.Envelope
		if json.Unmarshal(raw, &e) != nil {
			return false
		}
		var sr protocol.TunnelSyncResponse
		if json.Unmarshal(e.Data, &sr) != nil || len(sr.Results) == 0 {
			return false
		}
		got = &sr.Results[0]
		if sr.HasMore {
			return false
		}
		if sr.LastCollectedAt != got.CollectedAt {
			t.Errorf("LastCollectedAt=%d，期望 %d", sr.LastCollectedAt, got.CollectedAt)
		}
		return true
	}, "sync 应答带回采集结果")
	if got.JobID != "job-t1" || got.DeviceID != "dev-t1" || got.SiteID != "site-t" || got.Error != nil || len(got.Values) != 1 ||
		got.Values[0].OID != "1.3.6.1.2.1.1.5.0" || got.Values[0].Type != "timeticks" {
		t.Fatalf("隧道带回的结果不符：%+v", got)
	}
	// 送达即出队。
	if st := rt.queue.Stats(); st.Count != 0 {
		t.Errorf("结果送达后应出队：%+v", st)
	}

	cancel()
	select {
	case err := <-done:
		if err != nil && !errors.Is(err, context.Canceled) {
			t.Fatalf("runTunnel 退出错误：%v", err)
		}
	case <-time.After(10 * time.Second):
		t.Fatal("runTunnel 未在取消后退出")
	}
}

func TestTunnelTLSConfigErrors(t *testing.T) {
	if _, err := tunnelTLSConfig(config.TLSConfig{}); err == nil || !strings.Contains(err.Error(), "certFile") {
		t.Fatalf("缺少证书配置应报错：%v", err)
	}
	dir := t.TempDir()
	if _, err := tunnelTLSConfig(config.TLSConfig{CertFile: filepath.Join(dir, "no.pem"), KeyFile: filepath.Join(dir, "no.key")}); err == nil || !strings.Contains(err.Error(), "加载回环服务端证书失败") {
		t.Fatalf("证书文件不存在应报错：%v", err)
	}
	pki := newTestPKI(t, "t")
	caFile, certFile, keyFile := pki.writeFiles(t, t.TempDir())
	cfg, err := tunnelTLSConfig(config.TLSConfig{CAFile: caFile, CertFile: certFile, KeyFile: keyFile})
	if err != nil || cfg.MinVersion != tls.VersionTLS12 || len(cfg.Certificates) != 1 {
		t.Fatalf("tunnelTLSConfig 不符：%+v %v", cfg, err)
	}
}

func TestTunnelHandlerPingAndCorruptQueue(t *testing.T) {
	cfg := config.DefaultCollector()
	cfg.Site = config.SiteConfig{Code: "SH-BROKER-01", AccessMode: config.AccessModeDirect}
	cfg.Center.URL = "https://center"
	cfg.Collector.StateDir = t.TempDir()
	rt, err := newCollectorRuntime(cfg, cfg.Collector.StateDir, collector.ICMPCapability{Mode: collector.ICMPModeNone}, func(string, ...any) {})
	if err != nil {
		t.Fatal(err)
	}
	defer rt.close()
	h := &tunnelHandler{rt: rt}
	now := time.UnixMilli(1700000000000)
	if p := h.Ping(now); p.ServerTime != now.UnixMilli() || p.Version != buildinfo.Version {
		t.Fatalf("Ping 不符：%+v", p)
	}
	// 空队列：results 为空、HasMore=false、槽位来自本地策略。
	resp := h.Sync(protocol.TunnelSyncRequest{}, now)
	if resp.ServerTime != now.UnixMilli() || len(resp.Results) != 0 || resp.HasMore || resp.Queue.Count != 0 || resp.Slot == "" || resp.Version != buildinfo.Version {
		t.Fatalf("空 Sync 不符：%+v", resp)
	}
	// 入队两条有效结果 + 一条“无 jobId”的记录（Push 允许任意 JSON 对象）。
	good, _ := json.Marshal(protocol.NewSuccessResult(protocol.Job{JobID: "j-1", SiteID: "s-1", DeviceID: "d-1"}, 1700000000001))
	if ok, err := rt.queue.Push(queue.DedupID("j-1"), good); err != nil || !ok {
		t.Fatalf("Push 失败：%v", err)
	}
	noJob, _ := json.Marshal(map[string]any{"protocol": "result/v0", "deviceId": "d-2"})
	if _, err := rt.queue.Push(queue.DedupID("nojob"), noJob); err != nil {
		t.Fatalf("Push 失败：%v", err)
	}
	resp = h.Sync(protocol.TunnelSyncRequest{}, now)
	if len(resp.Results) != 1 || resp.Results[0].JobID != "j-1" || resp.LastCollectedAt != 1700000000001 || resp.HasMore {
		t.Fatalf("Sync 带回结果不符：%+v", resp)
	}
	if st := rt.queue.Stats(); st.Count != 0 {
		t.Fatalf("无 jobId 的坏记录应被丢弃、有效结果应出队：%+v", st)
	}
}

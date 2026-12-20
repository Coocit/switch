package agent

import (
	"bytes"
	"compress/gzip"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/hex"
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
	"runtime"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/shirou/gopsutil/v3/disk"
	"github.com/shirou/gopsutil/v3/load"
	"github.com/shirou/gopsutil/v3/mem"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

// ---------- 策略 ----------

func TestNextStrategy(t *testing.T) {
	std := policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
	trading := policy.Effective{Slot: policy.SlotTrading, Params: policy.DefaultSlotParams()}
	night := policy.Effective{Slot: policy.SlotNight, Params: policy.DefaultSlotParams()}
	post := policy.Effective{Slot: policy.SlotPostClose, Params: policy.DefaultSlotParams()}
	limits := Limits{CPUPercent: 1, MemoryMB: 64}

	cases := []struct {
		name       string
		eff        policy.Effective
		base, topN int
		usage      Usage
		limits     Limits
		want       Strategy
	}{
		{"标准档保持基础周期", std, 60, 5, Usage{}, limits, Strategy{60, 5, false}},
		{"夜档保持基础周期", night, 45, 5, Usage{}, limits, Strategy{45, 5, false}},
		{"盘后档保持基础周期", post, 60, 3, Usage{}, limits, Strategy{60, 3, false}},
		{"基础周期为零取默认 60", std, 0, 5, Usage{}, limits, Strategy{60, 5, false}},
		{"基础周期为负取默认 60", std, -10, 5, Usage{}, limits, Strategy{60, 5, false}},
		{"交易时段 60 放宽到 120 且暂停 TopN", trading, 60, 5, Usage{}, limits, Strategy{120, 0, false}},
		{"交易时段 120 保持", trading, 120, 5, Usage{}, limits, Strategy{120, 0, false}},
		{"交易时段 180 在区间内保持", trading, 180, 5, Usage{}, limits, Strategy{180, 0, false}},
		{"交易时段 300 保持", trading, 300, 5, Usage{}, limits, Strategy{300, 0, false}},
		{"交易时段 600 收窄到 300", trading, 600, 5, Usage{}, limits, Strategy{300, 0, false}},
		{"交易时段零基础周期按 120", trading, 0, 5, Usage{}, limits, Strategy{120, 0, false}},
		{"CPU 超限周期翻倍并暂停 TopN", std, 60, 5, Usage{CPUPercent: 1.5}, limits, Strategy{120, 0, true}},
		{"内存超限周期翻倍并暂停 TopN", night, 45, 5, Usage{MemoryMB: 64.1}, limits, Strategy{90, 0, true}},
		{"恰好达到上限不降级", std, 60, 5, Usage{CPUPercent: 1, MemoryMB: 64}, limits, Strategy{60, 5, false}},
		{"未配置上限不限流", std, 60, 5, Usage{CPUPercent: 99, MemoryMB: 9999}, Limits{}, Strategy{60, 5, false}},
		{"交易时段叠加资源超限", trading, 60, 5, Usage{CPUPercent: 2}, limits, Strategy{240, 0, true}},
		{"负 TopN 归零", night, 60, -1, Usage{}, limits, Strategy{60, 0, false}},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := NextStrategy(tc.eff, tc.base, tc.topN, tc.usage, tc.limits)
			if got != tc.want {
				t.Fatalf("NextStrategy=%+v，期望 %+v", got, tc.want)
			}
		})
	}
}

// ---------- 进程 TopN ----------

func TestTopN(t *testing.T) {
	orig := []protocol.ProcessInfo{
		{PID: 10, Name: "a", CPUPct: 5.0, RSSByte: 100},
		{PID: 11, Name: "b", CPUPct: 20.0, RSSByte: 50},
		{PID: 12, Name: "c", CPUPct: 5.0, RSSByte: 300},
		{PID: 13, Name: "d", CPUPct: 5.0, RSSByte: 100},
		{PID: 14, Name: "e", CPUPct: 1.0, RSSByte: 999},
	}
	backup := append([]protocol.ProcessInfo(nil), orig...)

	got := TopN(orig, 3)
	want := []int32{11, 12, 10} // CPU 20 → 5/RSS 300 → 5/RSS 100/PID 10
	if len(got) != 3 {
		t.Fatalf("长度=%d，期望 3", len(got))
	}
	for i, w := range want {
		if got[i].PID != w {
			t.Fatalf("第 %d 位 PID=%d，期望 %d（结果 %+v）", i, got[i].PID, w, got)
		}
	}
	// 不修改入参。
	for i := range orig {
		if orig[i] != backup[i] {
			t.Fatalf("TopN 修改了入参：[%d] %+v != %+v", i, orig[i], backup[i])
		}
	}
	// n 大于列表长度返回全部（仍排序）。
	if all := TopN(orig, 99); len(all) != 5 || all[0].PID != 11 || all[4].PID != 14 {
		t.Fatalf("n 超过长度时应返回全部：%+v", all)
	}
	if TopN(orig, 0) != nil || TopN(orig, -1) != nil {
		t.Fatal("n<=0 应返回 nil")
	}
	if TopN(nil, 5) != nil {
		t.Fatal("空列表应返回 nil")
	}
	single := []protocol.ProcessInfo{{PID: 1, Name: "x"}}
	out := TopN(single, 1)
	if len(out) != 1 || out[0].PID != 1 {
		t.Fatalf("单元素不符：%+v", out)
	}
	// 返回的是副本：修改结果不影响入参。
	out[0].Name = "changed"
	if single[0].Name != "x" {
		t.Fatal("TopN 返回的切片不应与入参共享底层数组")
	}
}

// ---------- 采样器 ----------

func fullSampler(usage Usage) *Sampler {
	return &Sampler{
		CPUPercent: func(ctx context.Context) (float64, error) { return 12.345, nil },
		VirtualMem: func(ctx context.Context) (*mem.VirtualMemoryStat, error) {
			return &mem.VirtualMemoryStat{Total: 8000, Used: 3000, UsedPercent: 37.5}, nil
		},
		LoadAvg: func(ctx context.Context) (*load.AvgStat, error) {
			return &load.AvgStat{Load1: 0.51, Load5: 0.334, Load15: 0.2}, nil
		},
		Uptime: func(ctx context.Context) (uint64, error) { return 86400, nil },
		DiskUsage: func(ctx context.Context, path string) (*disk.UsageStat, error) {
			if path != "/data" {
				return nil, errors.New("unexpected path " + path)
			}
			return &disk.UsageStat{Total: 1000, Used: 600, UsedPercent: 60}, nil
		},
		NetIO: func(ctx context.Context) (uint64, uint64, error) { return 111, 222, nil },
		Processes: func(ctx context.Context) ([]protocol.ProcessInfo, error) {
			return []protocol.ProcessInfo{{PID: 1}, {PID: 2, CPUPct: 9}, {PID: 3, CPUPct: 3}}, nil
		},
		DiskPath:    "/data",
		SelfUsageFn: func() Usage { return usage },
	}
}

func TestSamplerCollectFull(t *testing.T) {
	s := fullSampler(Usage{})
	hm, procs, err := s.Collect(context.Background(), 2)
	if err != nil {
		t.Fatalf("Collect: %v", err)
	}
	if hm.CPUPct != 12.35 || hm.MemTotalBytes != 8000 || hm.MemUsedBytes != 3000 || hm.MemPct != 37.5 ||
		hm.Load1 != 0.51 || hm.Load5 != 0.33 || hm.Load15 != 0.2 || hm.UptimeSec != 86400 ||
		hm.DiskTotalBytes != 1000 || hm.DiskUsedBytes != 600 || hm.DiskPct != 60 ||
		hm.NetRxBytes != 111 || hm.NetTxBytes != 222 {
		t.Fatalf("主机指标不符：%+v", hm)
	}
	if len(procs) != 2 || procs[0].PID != 2 || procs[1].PID != 3 {
		t.Fatalf("进程 TopN 不符：%+v", procs)
	}

	// topN <= 0：不采集进程。
	s = fullSampler(Usage{})
	called := false
	s.Processes = func(ctx context.Context) ([]protocol.ProcessInfo, error) { called = true; return nil, nil }
	_, procs, err = s.Collect(context.Background(), 0)
	if err != nil || procs != nil || called {
		t.Fatalf("topN=0 不应采集进程：procs=%v called=%v err=%v", procs, called, err)
	}
}

func TestSamplerCollectPartialAndTotalFailure(t *testing.T) {
	// 部分失败：失败项取零值，整体不报错。
	s := fullSampler(Usage{})
	s.CPUPercent = func(ctx context.Context) (float64, error) { return 0, errors.New("cpu 失败") }
	s.DiskUsage = func(ctx context.Context, path string) (*disk.UsageStat, error) { return nil, errors.New("disk 失败") }
	hm, procs, err := s.Collect(context.Background(), 1)
	if err != nil {
		t.Fatalf("部分失败不应返回错误：%v", err)
	}
	if hm.CPUPct != 0 || hm.DiskTotalBytes != 0 || hm.MemTotalBytes != 8000 || hm.UptimeSec != 86400 || len(procs) != 1 {
		t.Fatalf("部分失败结果不符：%+v procs=%+v", hm, procs)
	}

	// 进程采集失败但主机指标正常 → 不报错。
	s = fullSampler(Usage{})
	s.Processes = func(ctx context.Context) ([]protocol.ProcessInfo, error) { return nil, errors.New("proc 失败") }
	hm, procs, err = s.Collect(context.Background(), 3)
	if err != nil || procs != nil || hm.CPUPct == 0 {
		t.Fatalf("进程失败应容忍：err=%v procs=%v hm=%+v", err, procs, hm)
	}

	// 全部失败（且无可返回数据）→ 返回首个错误。
	fail := func() *Sampler {
		return &Sampler{
			CPUPercent: func(ctx context.Context) (float64, error) { return 0, errors.New("e1") },
			VirtualMem: func(ctx context.Context) (*mem.VirtualMemoryStat, error) { return nil, errors.New("e2") },
			LoadAvg:    func(ctx context.Context) (*load.AvgStat, error) { return nil, errors.New("e3") },
			Uptime:     func(ctx context.Context) (uint64, error) { return 0, errors.New("e4") },
			DiskUsage:  func(ctx context.Context, path string) (*disk.UsageStat, error) { return nil, errors.New("e5") },
			NetIO:      func(ctx context.Context) (uint64, uint64, error) { return 0, 0, errors.New("e6") },
		}
	}
	hm, procs, err = fail().Collect(context.Background(), 3)
	if err == nil || err.Error() != "e1" || hm != (protocol.HostMetrics{}) || procs != nil {
		t.Fatalf("全部失败应返回首个错误：err=%v hm=%+v", err, hm)
	}

	// 所有采集函数为 nil → 零值且无错误。
	hm, procs, err = (&Sampler{}).Collect(context.Background(), 3)
	if err != nil || hm != (protocol.HostMetrics{}) || procs != nil {
		t.Fatalf("空采样器应返回零值：err=%v hm=%+v procs=%v", err, hm, procs)
	}

	// 取消的上下文应透传给采集函数（默认 DiskPath 为 "/"）。
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	s = &Sampler{
		Uptime: func(c context.Context) (uint64, error) { return 0, c.Err() },
		DiskUsage: func(c context.Context, path string) (*disk.UsageStat, error) {
			if path != "/" {
				t.Errorf("默认磁盘路径应为 /：%q", path)
			}
			return nil, c.Err()
		},
	}
	_, _, err = s.Collect(ctx, 0)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("应返回 context.Canceled：%v", err)
	}
}

func TestDefaultSamplerOnThisHost(t *testing.T) {
	s := DefaultSampler()
	if s.DiskPath != "/" || s.SelfUsageFn == nil || s.Processes == nil {
		t.Fatalf("默认采样器配置不完整：%+v", s)
	}
	// 本机实测（环境不支持时跳过进程列表检查，其余字段允许为零但不应 panic）。
	hm, _, err := s.Collect(context.Background(), 0)
	if err != nil {
		t.Skipf("当前环境不支持主机指标采集：%v", err)
	}
	_ = hm
	u := SelfUsage()
	if u.CPUPercent < 0 || u.MemoryMB < 0 {
		t.Fatalf("自身资源占用为负：%+v", u)
	}
}

// ---------- 身份文件 ----------

func TestIdentitySaveLoad(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "state", "agent-identity.json")

	if _, found, err := LoadIdentity(path); err != nil || found {
		t.Fatalf("文件不存在应返回 found=false：found=%v err=%v", found, err)
	}
	want := Identity{AgentID: "ag-1", AgentToken: "at_secret_token", SiteCode: "SH-BROKER-01", CollectorURL: "https://10.0.0.1:8444"}
	if err := SaveIdentity(path, want); err != nil {
		t.Fatalf("SaveIdentity: %v", err)
	}
	got, found, err := LoadIdentity(path)
	if err != nil || !found || got != want {
		t.Fatalf("LoadIdentity=(%+v,%v,%v)，期望 %+v", got, found, err, want)
	}
	if runtime.GOOS != "windows" {
		fi, err := os.Stat(path)
		if err != nil {
			t.Fatal(err)
		}
		if perm := fi.Mode().Perm(); perm != 0o600 {
			t.Fatalf("身份文件权限=%o，期望 600", perm)
		}
	}
	// 临时文件不应残留。
	entries, _ := os.ReadDir(filepath.Dir(path))
	for _, e := range entries {
		if strings.HasPrefix(e.Name(), ".agent-identity-") {
			t.Fatalf("残留临时文件：%s", e.Name())
		}
	}

	// 非法 JSON。
	bad := filepath.Join(dir, "bad.json")
	_ = os.WriteFile(bad, []byte("{not json"), 0o600)
	if _, _, err := LoadIdentity(bad); err == nil || !strings.Contains(err.Error(), "解析 Agent 身份文件失败") {
		t.Fatalf("非法 JSON 应报错：%v", err)
	}
	// 缺少字段。
	partial := filepath.Join(dir, "partial.json")
	_ = os.WriteFile(partial, []byte(`{"agentId":"ag-1"}`), 0o600)
	if _, _, err := LoadIdentity(partial); err == nil || !strings.Contains(err.Error(), "缺少 agentId 或 agentToken") {
		t.Fatalf("缺少字段应报错：%v", err)
	}
	// 路径为目录 → 读取失败。
	if _, _, err := LoadIdentity(dir); err == nil || !strings.Contains(err.Error(), "读取 Agent 身份文件失败") {
		t.Fatalf("目录路径应报读取失败：%v", err)
	}
}

// ---------- Reporter ----------

func TestReporterValidationAndErrors(t *testing.T) {
	if _, err := NewReporter(ReporterOptions{URL: " "}); err == nil {
		t.Fatal("空地址应报错")
	}
	r, err := NewReporter(ReporterOptions{URL: "http://127.0.0.1:1", TraceID: func() string { return "tr-1" }})
	if err != nil {
		t.Fatal(err)
	}
	// 空结果不发请求。
	if _, err := r.PostMetrics(context.Background(), nil); err != nil {
		t.Fatalf("空结果应直接返回：%v", err)
	}
	r.SetIdentity("ag-9", "at_9")
	if id, tok := r.Identity(); id != "ag-9" || tok != "at_9" {
		t.Fatalf("身份不符：%s %s", id, tok)
	}
	// 不可达地址 → 请求失败（环境不允许外连时失败即可）。
	r2, _ := NewReporter(ReporterOptions{URL: "http://127.0.0.1:1", Timeout: 500 * time.Millisecond})
	if _, err := r2.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h"}}); err == nil || !strings.Contains(err.Error(), "请求采集器失败") {
		t.Fatalf("不可达应报请求失败：%v", err)
	}
	if IsUnauthorized(errors.New("x")) || IsUnauthorized(nil) {
		t.Fatal("非 APIError 不应判为 401")
	}
}

func TestReporterHeadersTruncationAndErrors(t *testing.T) {
	var mu sync.Mutex
	var gotPath, gotEncoding, gotTrace, gotID, gotToken, gotUA string
	var gotReports []protocol.MetricsReport
	status := 200
	body := ""
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var reader io.Reader = r.Body
		enc := r.Header.Get("Content-Encoding")
		if enc == "gzip" {
			zr, err := gzip.NewReader(r.Body)
			if err != nil {
				t.Errorf("请求体不是 gzip：%v", err)
			} else {
				reader = zr
				defer zr.Close()
			}
		}
		raw, _ := io.ReadAll(reader)
		if r.URL.Path == "/internal/v1/metrics" {
			var req protocol.MetricsRequest
			_ = json.Unmarshal(raw, &req)
			mu.Lock()
			gotReports = req.Reports
			gotPath, gotEncoding, gotTrace = r.URL.Path, enc, r.Header.Get(protocol.HeaderTraceID)
			gotID, gotToken, gotUA = r.Header.Get(protocol.HeaderAgentID), r.Header.Get(protocol.HeaderAgentToken), r.Header.Get("User-Agent")
			mu.Unlock()
		}
		w.WriteHeader(status)
		if body != "" {
			_, _ = w.Write([]byte(body))
		} else {
			_, _ = w.Write([]byte(`{"code":"OK","message":"success","data":{"accepted":1,"rejected":0}}`))
		}
	}))
	defer srv.Close()

	r, _ := NewReporter(ReporterOptions{URL: srv.URL, AgentID: "ag-1", AgentToken: "at_1", TraceID: func() string { return "trace-r" }, HTTPClient: srv.Client()})
	resp, err := r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h1", CollectedAt: 1}})
	if err != nil || resp.Accepted != 1 {
		t.Fatalf("PostMetrics: %+v %v", resp, err)
	}
	mu.Lock()
	if gotPath != "/internal/v1/metrics" || gotEncoding != "gzip" || gotTrace != "trace-r" || gotID != "ag-1" || gotToken != "at_1" || gotUA != "netops-edge-agent" {
		t.Fatalf("请求头不符：path=%s enc=%s trace=%s id=%s token=%s ua=%s", gotPath, gotEncoding, gotTrace, gotID, gotToken, gotUA)
	}
	mu.Unlock()

	// 超过 120 条时截断为 120 条。
	many := make([]protocol.MetricsReport, 130)
	for i := range many {
		many[i] = protocol.MetricsReport{Hostname: "h", CollectedAt: int64(i + 1)}
	}
	if _, err := r.PostMetrics(context.Background(), many); err != nil {
		t.Fatalf("PostMetrics: %v", err)
	}
	mu.Lock()
	if len(gotReports) != maxReportsPerRequest {
		t.Fatalf("应截断为 %d 条：%d", maxReportsPerRequest, len(gotReports))
	}
	mu.Unlock()

	// 401 → APIError 且 IsUnauthorized 为真。
	mu.Lock()
	status, body = 401, `{"code":"NOP-2001","message":"Agent 认证失败"}`
	mu.Unlock()
	_, err = r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h", CollectedAt: 1}})
	var ae *APIError
	if !errors.As(err, &ae) || ae.StatusCode != 401 || ae.Code != "NOP-2001" || ae.Message != "Agent 认证失败" || !IsUnauthorized(err) {
		t.Fatalf("401 映射不符：%+v %v", ae, err)
	}
	if !strings.Contains(err.Error(), "采集器返回错误：HTTP 401") {
		t.Fatalf("错误信息不符：%v", err)
	}
	// 500 非 JSON 响应体 → 使用状态文本。
	mu.Lock()
	status, body = 500, `oops`
	mu.Unlock()
	_, err = r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h", CollectedAt: 1}})
	if !errors.As(err, &ae) || ae.StatusCode != 500 || ae.Message != "Internal Server Error" || IsUnauthorized(err) {
		t.Fatalf("500 映射不符：%+v %v", ae, err)
	}
	// 200 但业务错误码。
	mu.Lock()
	status, body = 200, `{"code":"NOP-1001","message":"单次上报须为 1–100 条"}`
	mu.Unlock()
	_, err = r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h", CollectedAt: 1}})
	if !errors.As(err, &ae) || ae.Code != "NOP-1001" || ae.StatusCode != 200 {
		t.Fatalf("业务错误码映射不符：%+v %v", ae, err)
	}
	// 200 非 JSON。
	mu.Lock()
	status, body = 200, `<html/>`
	mu.Unlock()
	if _, err = r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h", CollectedAt: 1}}); err == nil || !strings.Contains(err.Error(), "解析采集器响应失败") {
		t.Fatalf("非 JSON 响应应报错：%v", err)
	}
	// 200 数据段类型不符。
	mu.Lock()
	status, body = 200, `{"code":"OK","data":"str"}`
	mu.Unlock()
	if _, err = r.PostMetrics(context.Background(), []protocol.MetricsReport{{Hostname: "h", CollectedAt: 1}}); err == nil || !strings.Contains(err.Error(), "解析采集器响应数据失败") {
		t.Fatalf("数据段类型不符应报错：%v", err)
	}
}

// ---------- Runtime ----------

type staticSlots struct{ eff policy.Effective }

func (s staticSlots) Effective(time.Time) policy.Effective { return s.eff }

type fakeCollectorServer struct {
	mu            sync.Mutex
	registerReqs  []protocol.RegisterRequest
	metricsReqs   []protocol.MetricsRequest
	metricsHdrs   []http.Header
	encodings     []string
	validToken    string
	registerCount int
	registerFail  bool
	metricsStatus int
	regRespID     []string
}

func (f *fakeCollectorServer) handler(t *testing.T) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/internal/v1/register":
			raw, _ := io.ReadAll(r.Body)
			var req protocol.RegisterRequest
			_ = json.Unmarshal(raw, &req)
			f.mu.Lock()
			f.registerReqs = append(f.registerReqs, req)
			f.registerCount++
			n := f.registerCount
			fail := f.registerFail
			f.mu.Unlock()
			if fail {
				w.WriteHeader(401)
				_, _ = w.Write([]byte(`{"code":"NOP-2001","message":"注册令牌无效"}`))
				return
			}
			token := "at_valid_" + string(rune('0'+n))
			id := "ag-" + string(rune('0'+n))
			if n-1 < len(f.regRespID) && f.regRespID[n-1] == "empty" {
				id = ""
			}
			if n == 1 {
				token = "at_stale"
			}
			f.mu.Lock()
			f.validToken = token
			f.mu.Unlock()
			data, _ := json.Marshal(protocol.AgentRegisterResponse{AgentID: id, AgentToken: token, SiteCode: req.SiteCode, IntervalSec: 60})
			env, _ := json.Marshal(map[string]any{"code": "OK", "message": "success", "data": json.RawMessage(data)})
			_, _ = w.Write(env)
		case "/internal/v1/metrics":
			enc := r.Header.Get("Content-Encoding")
			var reader io.Reader = r.Body
			if enc == "gzip" {
				zr, err := gzip.NewReader(r.Body)
				if err != nil {
					t.Errorf("metrics 请求体不是 gzip：%v", err)
					w.WriteHeader(400)
					return
				}
				defer zr.Close()
				reader = zr
			}
			raw, _ := io.ReadAll(reader)
			var req protocol.MetricsRequest
			_ = json.Unmarshal(raw, &req)
			f.mu.Lock()
			f.metricsReqs = append(f.metricsReqs, req)
			f.metricsHdrs = append(f.metricsHdrs, r.Header.Clone())
			f.encodings = append(f.encodings, enc)
			valid := f.validToken
			status := f.metricsStatus
			f.mu.Unlock()
			if status != 0 {
				w.WriteHeader(status)
				_, _ = w.Write([]byte(`{"code":"NOP-2001","message":"Agent 认证失败"}`))
				return
			}
			if r.Header.Get(protocol.HeaderAgentID) == "" || r.Header.Get(protocol.HeaderAgentToken) != valid {
				w.WriteHeader(401)
				_, _ = w.Write([]byte(`{"code":"NOP-2001","message":"Agent 认证失败"}`))
				return
			}
			_, _ = w.Write([]byte(`{"code":"OK","message":"success","data":{"accepted":1,"rejected":0}}`))
		default:
			http.NotFound(w, r)
		}
	})
}

func newTestRuntime(t *testing.T, srv *httptest.Server, slots SlotProvider, usage Usage, registered func(protocol.AgentRegisterResponse)) *Runtime {
	t.Helper()
	rep, err := NewReporter(ReporterOptions{URL: srv.URL, HTTPClient: srv.Client(), TraceID: func() string { return "trace-rt" }})
	if err != nil {
		t.Fatal(err)
	}
	now := time.UnixMilli(1700000000123)
	return &Runtime{
		Reporter:        rep,
		Sampler:         fullSampler(usage),
		Policy:          slots,
		EnrollToken:     "enroll-once",
		SiteCode:        "SH-BROKER-01",
		Hostname:        "trade-host-01",
		Version:         "0.1.0-m0.3",
		BaseIntervalSec: 60,
		TopN:            5,
		Limits:          Limits{CPUPercent: 1, MemoryMB: 64},
		Now:             func() time.Time { return now },
		OnRegistered:    registered,
	}
}

func TestRuntimeRegisterAndTick(t *testing.T) {
	fake := &fakeCollectorServer{}
	srv := httptest.NewServer(fake.handler(t))
	defer srv.Close()

	var regs []protocol.AgentRegisterResponse
	rt := newTestRuntime(t, srv, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, func(r protocol.AgentRegisterResponse) {
		regs = append(regs, r)
	})
	if err := rt.Register(context.Background()); err != nil {
		t.Fatalf("Register: %v", err)
	}
	if len(regs) != 1 || regs[0].AgentID != "ag-1" || regs[0].AgentToken != "at_stale" {
		t.Fatalf("OnRegistered 回调不符：%+v", regs)
	}
	if id, tok := rt.Reporter.Identity(); id != "ag-1" || tok != "at_stale" {
		t.Fatalf("注册后 Reporter 身份不符：%s %s", id, tok)
	}

	interval, err := rt.Tick(context.Background())
	if err != nil {
		t.Fatalf("Tick: %v", err)
	}
	if interval != 60 {
		t.Fatalf("标准档 Tick 间隔=%d，期望 60", interval)
	}
	fake.mu.Lock()
	if len(fake.registerReqs) != 1 || fake.registerReqs[0].Role != protocol.RoleAgent || fake.registerReqs[0].EnrollToken != "enroll-once" ||
		fake.registerReqs[0].SiteCode != "SH-BROKER-01" || fake.registerReqs[0].Name != "trade-host-01" || fake.registerReqs[0].Version != "0.1.0-m0.3" ||
		fake.registerReqs[0].Arch != runtime.GOARCH || fake.registerReqs[0].Capabilities.ICMP != "none" {
		t.Errorf("注册请求不符：%+v", fake.registerReqs)
	}
	if len(fake.metricsReqs) != 1 {
		t.Fatalf("metrics 请求次数=%d，期望 1", len(fake.metricsReqs))
	}
	if fake.encodings[0] != "gzip" || fake.metricsHdrs[0].Get(protocol.HeaderAgentID) != "ag-1" || fake.metricsHdrs[0].Get(protocol.HeaderAgentToken) != "at_stale" ||
		fake.metricsHdrs[0].Get(protocol.HeaderTraceID) != "trace-rt" {
		t.Errorf("metrics 请求头不符：enc=%s hdr=%v", fake.encodings[0], fake.metricsHdrs[0])
	}
	reps := fake.metricsReqs[0].Reports
	fake.mu.Unlock()
	if len(reps) != 1 {
		t.Fatalf("上报条数=%d", len(reps))
	}
	rep := reps[0]
	if rep.Protocol != "metrics/v0" || rep.AgentID != "ag-1" || rep.SiteCode != "SH-BROKER-01" || rep.Hostname != "trade-host-01" ||
		rep.Version != "0.1.0-m0.3" || rep.Slot != policy.SlotStandard || rep.CollectedAt != 1700000000123 {
		t.Fatalf("上报内容不符：%+v", rep)
	}
	if rep.Host == nil || rep.Host.CPUPct != 12.35 || rep.Host.MemTotalBytes != 8000 || rep.Host.UptimeSec != 86400 {
		t.Fatalf("上报主机指标不符：%+v", rep.Host)
	}
	if len(rep.Processes) != 5 && len(rep.Processes) != 3 {
		t.Fatalf("上报进程数=%d", len(rep.Processes))
	}

	// 交易时段：间隔放宽到 120 且不采集进程。
	rt.Policy = staticSlots{policy.Effective{Slot: policy.SlotTrading, Params: policy.DefaultSlotParams()}}
	interval, err = rt.Tick(context.Background())
	if err != nil {
		t.Fatalf("Tick trading: %v", err)
	}
	if interval != 120 {
		t.Fatalf("交易时段 Tick 间隔=%d，期望 120", interval)
	}
	fake.mu.Lock()
	last := fake.metricsReqs[len(fake.metricsReqs)-1].Reports[0]
	fake.mu.Unlock()
	if last.Slot != policy.SlotTrading || len(last.Processes) != 0 {
		t.Fatalf("交易时段上报应暂停进程 TopN：slot=%s procs=%d", last.Slot, len(last.Processes))
	}

	// 自身资源超限：间隔翻倍、进程暂停。
	rt.Policy = staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}
	rt.Sampler = fullSampler(Usage{MemoryMB: 200})
	interval, err = rt.Tick(context.Background())
	if err != nil {
		t.Fatalf("Tick throttled: %v", err)
	}
	if interval != 120 {
		t.Fatalf("资源超限 Tick 间隔=%d，期望 120", interval)
	}
	fake.mu.Lock()
	last = fake.metricsReqs[len(fake.metricsReqs)-1].Reports[0]
	fake.mu.Unlock()
	if len(last.Processes) != 0 {
		t.Fatalf("资源超限应暂停进程 TopN：%d", len(last.Processes))
	}
}

func TestRuntimeTickReRegistersOn401(t *testing.T) {
	fake := &fakeCollectorServer{regRespID: []string{"ag-1", "ag-2"}}
	srv := httptest.NewServer(fake.handler(t))
	defer srv.Close()

	var regs []protocol.AgentRegisterResponse
	rt := newTestRuntime(t, srv, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, func(r protocol.AgentRegisterResponse) {
		regs = append(regs, r)
	})
	// 首次注册得到 at_stale；服务端在第二次注册后把有效令牌换成 at_valid_2。
	if err := rt.Register(context.Background()); err != nil {
		t.Fatalf("Register: %v", err)
	}
	// 让服务端把有效令牌改为仅第二次注册签发的值：第一次 Tick 将 401 → 自动重新注册 → 重试成功。
	fake.mu.Lock()
	fake.validToken = "at_valid_2"
	fake.mu.Unlock()
	interval, err := rt.Tick(context.Background())
	if err != nil {
		t.Fatalf("401 后自动重新注册应成功：%v", err)
	}
	if interval != 60 {
		t.Fatalf("间隔=%d，期望 60", interval)
	}
	fake.mu.Lock()
	if fake.registerCount != 2 || len(fake.metricsReqs) != 2 {
		t.Fatalf("注册次数=%d、metrics 次数=%d，期望 2 与 2", fake.registerCount, len(fake.metricsReqs))
	}
	if fake.metricsHdrs[0].Get(protocol.HeaderAgentToken) != "at_stale" || fake.metricsHdrs[1].Get(protocol.HeaderAgentToken) != "at_valid_2" ||
		fake.metricsHdrs[1].Get(protocol.HeaderAgentID) != "ag-2" {
		t.Fatalf("重试时的身份头不符：%v / %v", fake.metricsHdrs[0], fake.metricsHdrs[1])
	}
	// 重试上报的 AgentID 使用新身份。
	if fake.metricsReqs[1].Reports[0].AgentID != "ag-2" {
		t.Errorf("重试上报的 agentId=%q，期望 ag-2", fake.metricsReqs[1].Reports[0].AgentID)
	}
	fake.mu.Unlock()
	if len(regs) != 2 || regs[1].AgentID != "ag-2" || regs[1].AgentToken != "at_valid_2" {
		t.Fatalf("注册回调不符：%+v", regs)
	}
}

func TestRuntimeTickErrors(t *testing.T) {
	// 未配置 Reporter/Sampler。
	rt := &Runtime{}
	if iv, err := rt.Tick(context.Background()); err == nil || iv != 60 {
		t.Fatalf("未配置运行时应报错并返回 60：iv=%d err=%v", iv, err)
	}

	// 采样失败 → 不上报，返回间隔与错误。
	fake := &fakeCollectorServer{}
	srv := httptest.NewServer(fake.handler(t))
	defer srv.Close()
	rt = newTestRuntime(t, srv, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, nil)
	rt.Sampler = &Sampler{CPUPercent: func(ctx context.Context) (float64, error) { return 0, errors.New("采样失败") }}
	if iv, err := rt.Tick(context.Background()); err == nil || iv != 60 {
		t.Fatalf("采样失败应返回错误：iv=%d err=%v", iv, err)
	}
	fake.mu.Lock()
	if len(fake.metricsReqs) != 0 {
		t.Errorf("采样失败不应上报")
	}
	fake.mu.Unlock()

	// 注册失败（注册令牌无效）→ 返回错误。
	fake = &fakeCollectorServer{registerFail: true}
	srv2 := httptest.NewServer(fake.handler(t))
	defer srv2.Close()
	rt = newTestRuntime(t, srv2, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, nil)
	if err := rt.Register(context.Background()); !IsUnauthorized(err) {
		t.Fatalf("注册失败应为 401：%v", err)
	}
	// 注册响应缺少令牌 → 报错。
	fake = &fakeCollectorServer{regRespID: []string{"empty"}}
	srv3 := httptest.NewServer(fake.handler(t))
	defer srv3.Close()
	rt = newTestRuntime(t, srv3, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, nil)
	if err := rt.Register(context.Background()); err == nil || !strings.Contains(err.Error(), "缺少 agentId 或 agentToken") {
		t.Fatalf("缺少令牌应报错：%v", err)
	}
	// 未注册（无身份）上报 → 401；无注册令牌时直接返回错误。
	fake = &fakeCollectorServer{}
	srv4 := httptest.NewServer(fake.handler(t))
	defer srv4.Close()
	rt = newTestRuntime(t, srv4, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, nil)
	rt.EnrollToken = ""
	if _, err := rt.Tick(context.Background()); !IsUnauthorized(err) {
		t.Fatalf("未注册上报应返回 401：%v", err)
	}
	// metrics 持续 500：即使重新注册成功，重试仍失败 → 返回错误。
	fake = &fakeCollectorServer{metricsStatus: 500}
	srv5 := httptest.NewServer(fake.handler(t))
	defer srv5.Close()
	rt = newTestRuntime(t, srv5, staticSlots{policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}}, Usage{}, nil)
	rt.Reporter.SetIdentity("ag-1", "at_stale")
	if _, err := rt.Tick(context.Background()); err == nil {
		t.Fatal("metrics 500 应返回错误")
	}
	// Policy 为 nil 时使用 STANDARD 兜底。
	fake = &fakeCollectorServer{}
	srv6 := httptest.NewServer(fake.handler(t))
	defer srv6.Close()
	rt = newTestRuntime(t, srv6, nil, Usage{}, nil)
	rt.Reporter.SetIdentity("ag-1", "at_stale")
	if iv, err := rt.Tick(context.Background()); err != nil || iv != 60 {
		t.Fatalf("无策略时应按 STANDARD 兜底：iv=%d err=%v", iv, err)
	}
	fake.mu.Lock()
	if reps := fake.metricsReqs[0].Reports; len(reps) != 1 || reps[0].Slot != policy.SlotStandard {
		t.Errorf("兜底档位不符：%+v", reps)
	}
	fake.mu.Unlock()
}

// ---------- Ingest（8444 端口） ----------

func TestNewIngestValidation(t *testing.T) {
	if _, err := NewIngest(IngestOptions{SiteCode: "S"}); err == nil {
		t.Fatal("注册令牌为空应报错（fail closed）")
	}
	if _, err := NewIngest(IngestOptions{EnrollToken: "   "}); err == nil {
		t.Fatal("空白注册令牌应报错")
	}
	// 状态文件不存在 → 正常创建。
	s, err := NewIngest(IngestOptions{EnrollToken: "tok", StatePath: filepath.Join(t.TempDir(), "agents.json")})
	if err != nil || s.AgentCount() != 0 {
		t.Fatalf("NewIngest: %v", err)
	}
	// 损坏的状态文件：忽略并从空状态开始。
	corrupt := filepath.Join(t.TempDir(), "agents.json")
	_ = os.WriteFile(corrupt, []byte("{bad"), 0o600)
	if s, err := NewIngest(IngestOptions{EnrollToken: "tok", StatePath: corrupt}); err != nil || s.AgentCount() != 0 {
		t.Fatalf("损坏状态文件应容忍：%v", err)
	}
	// 状态路径为目录 → 读取失败。
	if _, err := NewIngest(IngestOptions{EnrollToken: "tok", StatePath: t.TempDir()}); err == nil || !strings.Contains(err.Error(), "读取 Agent 注册状态失败") {
		t.Fatalf("目录状态路径应报错：%v", err)
	}
}

func doJSON(t *testing.T, h http.Handler, method, path string, body []byte, headers map[string]string) (*httptest.ResponseRecorder, protocol.Envelope) {
	t.Helper()
	var rd io.Reader
	if body != nil {
		rd = bytes.NewReader(body)
	}
	req := httptest.NewRequest(method, path, rd)
	for k, v := range headers {
		req.Header.Set(k, v)
	}
	rec := httptest.NewRecorder()
	h.ServeHTTP(rec, req)
	var env protocol.Envelope
	_ = json.Unmarshal(rec.Body.Bytes(), &env)
	return rec, env
}

func TestIngestPingAndRouting(t *testing.T) {
	now := time.UnixMilli(1700000000000)
	s, err := NewIngest(IngestOptions{SiteCode: "SH-BROKER-01", EnrollToken: "enroll-tok", Version: "0.1.0-m0.3", Now: func() time.Time { return now }})
	if err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	for _, method := range []string{http.MethodGet, http.MethodPost} {
		rec, env := doJSON(t, h, method, "/internal/v1/ping", nil, map[string]string{protocol.HeaderTraceID: "trace-1"})
		if rec.Code != 200 || env.Code != "OK" || rec.Header().Get(protocol.HeaderTraceID) != "trace-1" {
			t.Fatalf("%s ping 不符：%d %+v", method, rec.Code, env)
		}
		var p protocol.PingResponse
		if err := json.Unmarshal(env.Data, &p); err != nil || !p.OK || p.Protocol != "internal/v1" || p.ServerTime != 1700000000000 || p.Version != "0.1.0-m0.3" {
			t.Fatalf("ping 数据不符：%+v err=%v", p, err)
		}
	}
	// 非法 traceId 被替换。
	rec, _ := doJSON(t, h, http.MethodGet, "/internal/v1/ping", nil, map[string]string{protocol.HeaderTraceID: "bad trace!"})
	if got := rec.Header().Get(protocol.HeaderTraceID); got == "" || got == "bad trace!" || len(got) != 16 {
		t.Fatalf("非法 traceId 应替换为 16 位随机值：%q", got)
	}
	// 方法不允许与未知路径。
	if rec, env := doJSON(t, h, http.MethodPut, "/internal/v1/ping", nil, nil); rec.Code != 405 || env.Code != protocol.CodeValidation {
		t.Fatalf("PUT ping 应 405：%d %+v", rec.Code, env)
	}
	if rec, _ := doJSON(t, h, http.MethodGet, "/internal/v1/register", nil, nil); rec.Code != 405 {
		t.Fatalf("GET register 应 405：%d", rec.Code)
	}
	if rec, _ := doJSON(t, h, http.MethodGet, "/internal/v1/metrics", nil, nil); rec.Code != 405 {
		t.Fatalf("GET metrics 应 405：%d", rec.Code)
	}
	if rec, _ := doJSON(t, h, http.MethodGet, "/internal/v1/other", nil, nil); rec.Code != 404 {
		t.Fatalf("未知路径应 404：%d", rec.Code)
	}
}

func TestIngestRegister(t *testing.T) {
	statePath := filepath.Join(t.TempDir(), "agents.json")
	var logs []string
	s, err := NewIngest(IngestOptions{
		SiteCode: "SH-BROKER-01", EnrollToken: "enroll-tok", Version: "0.1.0-m0.3",
		Now: func() time.Time { return time.UnixMilli(1700000000000) }, StatePath: statePath,
		Logf: func(format string, args ...any) { logs = append(logs, format) },
	})
	if err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	post := func(body string) (*httptest.ResponseRecorder, protocol.Envelope) {
		return doJSON(t, h, http.MethodPost, "/internal/v1/register", []byte(body), map[string]string{"Content-Type": "application/json"})
	}

	if rec, env := post(`{"siteCode":`); rec.Code != 400 || env.Code != protocol.CodeValidation {
		t.Fatalf("非法 JSON 应 400：%d %+v", rec.Code, env)
	}
	if rec, env := post(`{"siteCode":"SH-BROKER-01","enrollToken":"enroll-tok","role":"collector"}`); rec.Code != 400 || env.Code != protocol.CodeValidation {
		t.Fatalf("非 Agent 角色应 400：%d %+v", rec.Code, env)
	}
	if rec, env := post(`{"siteCode":"OTHER","enrollToken":"enroll-tok","role":"agent"}`); rec.Code != 401 || env.Code != protocol.CodeUnauthenticated {
		t.Fatalf("站点编码不匹配应 401：%d %+v", rec.Code, env)
	}
	if rec, env := post(`{"siteCode":"SH-BROKER-01","enrollToken":"wrong","role":"agent"}`); rec.Code != 401 || env.Code != protocol.CodeUnauthenticated {
		t.Fatalf("注册令牌错误应 401：%d %+v", rec.Code, env)
	}
	if s.AgentCount() != 0 {
		t.Fatalf("失败的注册不应写入状态：%d", s.AgentCount())
	}

	rec, env := post(`{"siteCode":"SH-BROKER-01","enrollToken":"enroll-tok","role":"agent","name":"trade-host-01","version":"0.1.0-m0.3","arch":"amd64","capabilities":{"icmp":"none"}}`)
	if rec.Code != 200 || env.Code != "OK" {
		t.Fatalf("注册失败：%d %s", rec.Code, rec.Body.String())
	}
	var reg protocol.AgentRegisterResponse
	if err := json.Unmarshal(env.Data, &reg); err != nil {
		t.Fatal(err)
	}
	if !strings.HasPrefix(reg.AgentID, "ag-") || len(reg.AgentID) != 3+16 {
		t.Fatalf("agentId 格式不符：%q", reg.AgentID)
	}
	if !strings.HasPrefix(reg.AgentToken, "at_") || len(reg.AgentToken) != 3+64 {
		t.Fatalf("agentToken 格式不符（应为 at_ + 64 位十六进制）：%q", reg.AgentToken)
	}
	if reg.SiteCode != "SH-BROKER-01" || reg.IntervalSec != 60 {
		t.Fatalf("注册应答不符：%+v", reg)
	}
	if s.AgentCount() != 1 {
		t.Fatalf("AgentCount=%d，期望 1", s.AgentCount())
	}
	// 两次注册得到不同令牌。
	_, env2 := post(`{"siteCode":"SH-BROKER-01","enrollToken":"enroll-tok","role":"agent"}`)
	var reg2 protocol.AgentRegisterResponse
	_ = json.Unmarshal(env2.Data, &reg2)
	if reg2.AgentID == reg.AgentID || reg2.AgentToken == reg.AgentToken || s.AgentCount() != 2 {
		t.Fatalf("第二次注册应得到不同身份：%+v vs %+v", reg, reg2)
	}

	// 持久化文件只保存令牌哈希，不含明文令牌。
	raw, err := os.ReadFile(statePath)
	if err != nil {
		t.Fatalf("读取状态文件失败：%v", err)
	}
	content := string(raw)
	if strings.Contains(content, reg.AgentToken) || strings.Contains(content, reg2.AgentToken) {
		t.Fatalf("状态文件不应包含明文 Agent 令牌")
	}
	sum := sha256.Sum256([]byte(reg.AgentToken))
	if !strings.Contains(content, hex.EncodeToString(sum[:])) {
		t.Fatalf("状态文件应包含令牌 SHA-256")
	}
	// 日志不输出令牌明文。
	for _, l := range logs {
		if strings.Contains(l, reg.AgentToken) || strings.Contains(l, "enroll-tok") {
			t.Fatalf("日志泄露令牌：%s", l)
		}
	}

	// 重启恢复：新实例从状态文件加载，旧令牌仍可认证（通过 Latest 前的认证路径验证）。
	s2, err := NewIngest(IngestOptions{SiteCode: "SH-BROKER-01", EnrollToken: "enroll-tok", StatePath: statePath})
	if err != nil {
		t.Fatal(err)
	}
	if s2.AgentCount() != 2 {
		t.Fatalf("恢复后 AgentCount=%d，期望 2", s2.AgentCount())
	}
	rec, env = doJSON(t, s2.Handler(), http.MethodPost, "/internal/v1/metrics",
		[]byte(`{"reports":[{"protocol":"metrics/v0","hostname":"trade-host-01","collectedAt":1700000000001,"host":{"cpuPct":1}}]}`),
		map[string]string{protocol.HeaderAgentID: reg.AgentID, protocol.HeaderAgentToken: reg.AgentToken})
	if rec.Code != 200 || env.Code != "OK" {
		t.Fatalf("恢复后旧令牌应可认证：%d %s", rec.Code, rec.Body.String())
	}
}

func TestIngestMetrics(t *testing.T) {
	nowMs := int64(1700000000000)
	s, err := NewIngest(IngestOptions{SiteCode: "SH-BROKER-01", EnrollToken: "enroll-tok", Version: "0.1.0-m0.3", Now: func() time.Time { return time.UnixMilli(nowMs) }})
	if err != nil {
		t.Fatal(err)
	}
	h := s.Handler()
	_, env := doJSON(t, h, http.MethodPost, "/internal/v1/register", []byte(`{"siteCode":"SH-BROKER-01","enrollToken":"enroll-tok","role":"agent","name":"h1"}`), nil)
	var reg protocol.AgentRegisterResponse
	_ = json.Unmarshal(env.Data, &reg)
	auth := map[string]string{protocol.HeaderAgentID: reg.AgentID, protocol.HeaderAgentToken: reg.AgentToken, "Content-Type": "application/json"}

	post := func(body []byte, hdr map[string]string) (*httptest.ResponseRecorder, protocol.Envelope) {
		return doJSON(t, h, http.MethodPost, "/internal/v1/metrics", body, hdr)
	}
	// 认证失败分支。
	if rec, e := post([]byte(`{"reports":[]}`), nil); rec.Code != 401 || e.Code != protocol.CodeUnauthenticated {
		t.Fatalf("无认证头应 401：%d %+v", rec.Code, e)
	}
	if rec, _ := post([]byte(`{"reports":[]}`), map[string]string{protocol.HeaderAgentID: reg.AgentID, protocol.HeaderAgentToken: reg.AgentToken + "x"}); rec.Code != 401 {
		t.Fatalf("错误令牌应 401：%d", rec.Code)
	}
	if rec, _ := post([]byte(`{"reports":[]}`), map[string]string{protocol.HeaderAgentID: "ag-unknown", protocol.HeaderAgentToken: reg.AgentToken}); rec.Code != 401 {
		t.Fatalf("未知 Agent 应 401：%d", rec.Code)
	}
	if rec, _ := post([]byte(`{"reports":[]}`), map[string]string{protocol.HeaderAgentID: reg.AgentID}); rec.Code != 401 {
		t.Fatalf("缺少令牌应 401：%d", rec.Code)
	}

	// 请求体校验。
	if rec, e := post([]byte(`{bad`), auth); rec.Code != 400 || e.Code != protocol.CodeValidation {
		t.Fatalf("非法 JSON 应 400：%d %+v", rec.Code, e)
	}
	if rec, e := post([]byte(`{"reports":[]}`), auth); rec.Code != 400 || e.Code != protocol.CodeValidation || !strings.Contains(e.Message, "1–100") {
		t.Fatalf("空批次应 400：%d %+v", rec.Code, e)
	}
	tooMany, _ := json.Marshal(protocol.MetricsRequest{Reports: make([]protocol.MetricsReport, 101)})
	if rec, e := post(tooMany, auth); rec.Code != 400 || e.Code != protocol.CodeValidation {
		t.Fatalf("超过 100 条应 400：%d %+v", rec.Code, e)
	}
	// gzip 声明但内容非法。
	badGzip := map[string]string{protocol.HeaderAgentID: reg.AgentID, protocol.HeaderAgentToken: reg.AgentToken, "Content-Encoding": "gzip"}
	if rec, e := post([]byte("not gzip"), badGzip); rec.Code != 400 || !strings.Contains(e.Message, "gzip") {
		t.Fatalf("非法 gzip 应 400：%d %+v", rec.Code, e)
	}

	// 明文 JSON：1 条合法 + 1 条缺 host + 1 条 collectedAt<=0 → accepted 1 / rejected 2。
	plain := `{"reports":[` +
		`{"protocol":"metrics/v0","hostname":"h1","collectedAt":1700000000000,"slot":"STANDARD","host":{"cpuPct":12.5,"memTotalBytes":1000},"processes":[{"pid":1,"name":"init","cpuPct":0.5}]},` +
		`{"protocol":"metrics/v0","hostname":"h1","collectedAt":1700000000001},` +
		`{"protocol":"metrics/v0","hostname":"h1","collectedAt":0,"host":{"cpuPct":1}}]}`
	rec, e := post([]byte(plain), auth)
	if rec.Code != 200 || e.Code != "OK" {
		t.Fatalf("明文上报失败：%d %s", rec.Code, rec.Body.String())
	}
	var mr protocol.MetricsResponse
	_ = json.Unmarshal(e.Data, &mr)
	if mr.Accepted != 1 || mr.Rejected != 2 {
		t.Fatalf("应答计数不符：%+v", mr)
	}
	rep, ok := s.Latest(reg.AgentID)
	if !ok || rep.AgentID != reg.AgentID || rep.Host == nil || rep.Host.CPUPct != 12.5 || rep.CollectedAt != 1700000000000 || len(rep.Processes) != 1 {
		t.Fatalf("Latest 不符：%+v ok=%v", rep, ok)
	}
	if _, ok := s.Latest("ag-none"); ok {
		t.Fatal("未知 Agent 不应有 Latest")
	}

	// gzip 上报：更新的 collectedAt 覆盖。
	var buf bytes.Buffer
	zw := gzip.NewWriter(&buf)
	_, _ = zw.Write([]byte(`{"reports":[{"protocol":"metrics/v0","hostname":"h1","collectedAt":1700000000500,"host":{"cpuPct":99}}]}`))
	_ = zw.Close()
	gzHdr := map[string]string{protocol.HeaderAgentID: reg.AgentID, protocol.HeaderAgentToken: reg.AgentToken, "Content-Encoding": "gzip", protocol.HeaderTraceID: "trace-gz"}
	rec, e = post(buf.Bytes(), gzHdr)
	if rec.Code != 200 || rec.Header().Get(protocol.HeaderTraceID) != "trace-gz" {
		t.Fatalf("gzip 上报失败：%d %s", rec.Code, rec.Body.String())
	}
	rep, _ = s.Latest(reg.AgentID)
	if rep.Host.CPUPct != 99 || rep.CollectedAt != 1700000000500 || rep.Slot != "" {
		t.Fatalf("gzip 上报未更新 Latest：%+v", rep)
	}

	// 迟到的旧数据：不覆盖 Latest，但仍计入 accepted。
	late := `{"reports":[{"protocol":"metrics/v0","hostname":"h1","collectedAt":1700000000100,"host":{"cpuPct":1}}]}`
	rec, _ = post([]byte(late), auth)
	if rec.Code != 200 {
		t.Fatalf("迟到数据应接受：%d", rec.Code)
	}
	rep, _ = s.Latest(reg.AgentID)
	if rep.Host.CPUPct != 99 || rep.CollectedAt != 1700000000500 {
		t.Fatalf("旧数据不应覆盖 Latest：%+v", rep)
	}
}

// ---------- 8444 端口 mTLS ----------

type testPKI struct {
	caPEM, serverCertPEM, serverKeyPEM, clientCertPEM, clientKeyPEM []byte
	serverCert                                                      tls.Certificate
	clientCert                                                      tls.Certificate
	caPool                                                          *x509.CertPool
}

func newTestPKI(t *testing.T) testPKI {
	t.Helper()
	newKey := func() *ecdsa.PrivateKey {
		k, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			t.Fatal(err)
		}
		return k
	}
	keyPEM := func(k *ecdsa.PrivateKey) []byte {
		der, err := x509.MarshalECPrivateKey(k)
		if err != nil {
			t.Fatal(err)
		}
		return pem.EncodeToMemory(&pem.Block{Type: "EC PRIVATE KEY", Bytes: der})
	}
	serial := func() *big.Int {
		n, _ := rand.Int(rand.Reader, big.NewInt(1<<62))
		return n
	}
	caKey := newKey()
	caTmpl := &x509.Certificate{
		SerialNumber: serial(), Subject: pkix.Name{CommonName: "netops-test-ca"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
		KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature, BasicConstraintsValid: true, IsCA: true,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caCert, _ := x509.ParseCertificate(caDER)
	var out testPKI
	out.caPEM = pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER})
	out.caPool = x509.NewCertPool()
	out.caPool.AddCert(caCert)

	issue := func(cn string, usage x509.ExtKeyUsage) ([]byte, []byte, tls.Certificate) {
		k := newKey()
		tmpl := &x509.Certificate{
			SerialNumber: serial(), Subject: pkix.Name{CommonName: cn},
			NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(24 * time.Hour),
			KeyUsage:    x509.KeyUsageDigitalSignature | x509.KeyUsageKeyEncipherment,
			ExtKeyUsage: []x509.ExtKeyUsage{usage},
			DNSNames:    []string{"localhost"},
			IPAddresses: []net.IP{net.ParseIP("127.0.0.1")},
		}
		der, err := x509.CreateCertificate(rand.Reader, tmpl, caCert, &k.PublicKey, caKey)
		if err != nil {
			t.Fatal(err)
		}
		certPEM := pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der})
		kPEM := keyPEM(k)
		pair, err := tls.X509KeyPair(certPEM, kPEM)
		if err != nil {
			t.Fatal(err)
		}
		return certPEM, kPEM, pair
	}
	out.serverCertPEM, out.serverKeyPEM, out.serverCert = issue("collector", x509.ExtKeyUsageServerAuth)
	out.clientCertPEM, out.clientKeyPEM, out.clientCert = issue("agent-host", x509.ExtKeyUsageClientAuth)
	return out
}

func TestIngestTLSConfig(t *testing.T) {
	dir := t.TempDir()
	write := func(name string, data []byte) string {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, data, 0o600); err != nil {
			t.Fatal(err)
		}
		return p
	}
	if _, err := IngestTLSConfig("", "", ""); err == nil || !strings.Contains(err.Error(), "必须配置 caFile") {
		t.Fatalf("缺少参数应报错：%v", err)
	}
	if _, err := IngestTLSConfig(write("ca.pem", []byte("x")), filepath.Join(dir, "no.pem"), filepath.Join(dir, "no.key")); err == nil {
		t.Fatal("证书文件不存在应报错")
	}
	pki := newTestPKI(t)
	caFile := write("ca.pem", pki.caPEM)
	srvCert := write("server.pem", pki.serverCertPEM)
	srvKey := write("server.key", pki.serverKeyPEM)
	if _, err := IngestTLSConfig(write("badca.pem", []byte("not pem")), srvCert, srvKey); err == nil || !strings.Contains(err.Error(), "不是有效的 PEM") {
		t.Fatalf("非法 CA 应报错：%v", err)
	}
	cfg, err := IngestTLSConfig(caFile, srvCert, srvKey)
	if err != nil {
		t.Fatalf("IngestTLSConfig: %v", err)
	}
	if cfg.MinVersion != tls.VersionTLS12 || cfg.ClientAuth != tls.RequireAndVerifyClientCert || cfg.ClientCAs == nil || len(cfg.Certificates) != 1 {
		t.Fatalf("mTLS 配置不符：%+v", cfg)
	}
}

func TestIngestMTLSHandshake(t *testing.T) {
	dir := t.TempDir()
	write := func(name string, data []byte) string {
		p := filepath.Join(dir, name)
		if err := os.WriteFile(p, data, 0o600); err != nil {
			t.Fatal(err)
		}
		return p
	}
	pki := newTestPKI(t)
	tlsCfg, err := IngestTLSConfig(write("ca.pem", pki.caPEM), write("server.pem", pki.serverCertPEM), write("server.key", pki.serverKeyPEM))
	if err != nil {
		t.Fatal(err)
	}
	s, err := NewIngest(IngestOptions{SiteCode: "SH-BROKER-01", EnrollToken: "enroll-tok", Version: "0.1.0-m0.3"})
	if err != nil {
		t.Fatal(err)
	}
	srv := httptest.NewUnstartedServer(s.Handler())
	srv.TLS = tlsCfg
	srv.StartTLS()
	defer srv.Close()
	url := srv.URL + "/internal/v1/ping"

	// 携带受信任客户端证书 → 握手成功并得到 200。
	clientCert, err := tls.X509KeyPair(pki.clientCertPEM, pki.clientKeyPEM)
	if err != nil {
		t.Fatal(err)
	}
	hc := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{
		MinVersion: tls.VersionTLS12, RootCAs: pki.caPool, Certificates: []tls.Certificate{clientCert}, ServerName: "127.0.0.1",
	}}}
	resp, err := hc.Get(url)
	if err != nil {
		t.Fatalf("mTLS 请求失败：%v", err)
	}
	resp.Body.Close()
	if resp.StatusCode != 200 {
		t.Fatalf("mTLS ping 状态码=%d", resp.StatusCode)
	}

	// 不带客户端证书 → TLS 握手失败（RequireAndVerifyClientCert）。
	noCert := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{
		MinVersion: tls.VersionTLS12, RootCAs: pki.caPool, ServerName: "127.0.0.1",
	}}}
	if _, err := noCert.Get(url); err == nil {
		t.Fatal("未提供客户端证书应握手失败")
	}

	// 携带其他 CA 签发的客户端证书 → 握手失败。
	other := newTestPKI(t)
	otherCert, err := tls.X509KeyPair(other.clientCertPEM, other.clientKeyPEM)
	if err != nil {
		t.Fatal(err)
	}
	foreign := &http.Client{Timeout: 5 * time.Second, Transport: &http.Transport{TLSClientConfig: &tls.Config{
		MinVersion: tls.VersionTLS12, RootCAs: pki.caPool, Certificates: []tls.Certificate{otherCert}, ServerName: "127.0.0.1",
	}}}
	if _, err := foreign.Get(url); err == nil {
		t.Fatal("非受信任 CA 签发的客户端证书应握手失败")
	}
}

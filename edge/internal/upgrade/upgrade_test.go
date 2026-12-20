package upgrade

import (
	"context"
	"crypto/ed25519"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/coocit/switch/edge/internal/policy"
)

// ---------- 测试夹具 ----------

type fakeRunner struct {
	mu         sync.Mutex
	cmds       []string
	out        map[string]string
	failAlways map[string]error
	failTimes  map[string]int
}

func newFakeRunner() *fakeRunner {
	active := "active"
	return &fakeRunner{
		out: map[string]string{
			"systemctl is-active netops-collector":        active,
			"systemctl is-active netops-agent":            active,
			"systemctl --user is-active netops-collector": active,
			"systemctl --user is-active netops-agent":     active,
		},
		failAlways: map[string]error{},
		failTimes:  map[string]int{},
	}
}

func (f *fakeRunner) Run(ctx context.Context, name string, args ...string) (string, error) {
	line := strings.TrimSpace(name + " " + strings.Join(args, " "))
	f.mu.Lock()
	f.cmds = append(f.cmds, line)
	f.mu.Unlock()
	f.mu.Lock()
	defer f.mu.Unlock()
	if err, ok := f.failAlways[line]; ok {
		return "", err
	}
	if err, ok := f.failAlways[name]; ok {
		return "", err
	}
	if n := f.failTimes[line]; n > 0 {
		f.failTimes[line] = n - 1
		return "restart failed", errors.New("exit status 1")
	}
	return f.out[line], nil
}

func (f *fakeRunner) LookPath(name string) bool { return name == "systemctl" }

func (f *fakeRunner) commands() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.cmds...)
}

func (f *fakeRunner) count(exact string) int {
	n := 0
	for _, c := range f.commands() {
		if c == exact {
			n++
		}
	}
	return n
}

type fakeClock struct {
	mu  sync.Mutex
	now time.Time
}

func newFakeClock() *fakeClock { return &fakeClock{now: time.UnixMilli(1700000000000)} }

func (c *fakeClock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.now
}

func (c *fakeClock) Sleep(ctx context.Context, d time.Duration) {
	c.mu.Lock()
	c.now = c.now.Add(d)
	c.mu.Unlock()
}

type release struct {
	dir      string
	binPath  string
	sumsPath string
	sigPath  string
	pub      ed25519.PublicKey
	priv     ed25519.PrivateKey
	data     []byte
	sha      string
}

func sha256Hex(b []byte) string {
	s := sha256.Sum256(b)
	return hex.EncodeToString(s[:])
}

// newRelease 生成一个签名正确的升级包目录：二进制、SHA256SUMS、<二进制>.sig。
func newRelease(t *testing.T, name string, data []byte) *release {
	t.Helper()
	pub, priv, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	binPath := filepath.Join(dir, name)
	if err := os.WriteFile(binPath, data, 0o755); err != nil {
		t.Fatal(err)
	}
	sum := sha256Hex(data)
	sumsPath := filepath.Join(dir, "SHA256SUMS")
	if err := os.WriteFile(sumsPath, []byte(sum+"  "+name+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	sigPath := binPath + ".sig"
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(priv, data))
	if err := os.WriteFile(sigPath, []byte(sig+"\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	return &release{dir: dir, binPath: binPath, sumsPath: sumsPath, sigPath: sigPath, pub: pub, priv: priv, data: data, sha: sum}
}

func stdSlot(time.Time) policy.Effective {
	return policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
}

// setupInstall 准备“已安装旧版本”的目录结构：<root>/opt/netops/bin/netops-edge 与 <root>/opt/netops/prev。
func setupInstall(t *testing.T, oldContent string) (currentPath, prevDir string) {
	t.Helper()
	root := t.TempDir()
	currentPath = filepath.Join(root, "opt", "netops", "bin", "netops-edge")
	prevDir = filepath.Join(root, "opt", "netops", "prev")
	if err := os.MkdirAll(filepath.Dir(currentPath), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(currentPath, []byte(oldContent), 0o755); err != nil {
		t.Fatal(err)
	}
	return currentPath, prevDir
}

func readFile(t *testing.T, p string) string {
	t.Helper()
	raw, err := os.ReadFile(p)
	if err != nil {
		t.Fatalf("读取 %s 失败：%v", p, err)
	}
	return string(raw)
}

// ---------- 公钥与校验文件解析 ----------

func TestParsePublicKey(t *testing.T) {
	pub, _, err := ed25519.GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	b64 := base64.StdEncoding.EncodeToString(pub)
	got, err := ParsePublicKey("  " + b64 + "\n")
	if err != nil || !got.Equal(pub) {
		t.Fatalf("ParsePublicKey 失败：%v", err)
	}
	if _, err := ParsePublicKey(""); !errors.Is(err, ErrNoPublicKey) {
		t.Fatalf("空公钥应为 ErrNoPublicKey：%v", err)
	}
	if _, err := ParsePublicKey("   "); !errors.Is(err, ErrNoPublicKey) {
		t.Fatalf("空白公钥应为 ErrNoPublicKey：%v", err)
	}
	if _, err := ParsePublicKey("!!!not-base64!!!"); err == nil || !strings.Contains(err.Error(), "不是合法 Base64") {
		t.Fatalf("非法 Base64 应报错：%v", err)
	}
	if _, err := ParsePublicKey(base64.StdEncoding.EncodeToString([]byte("short"))); err == nil || !strings.Contains(err.Error(), "长度无效") {
		t.Fatalf("长度不符应报错：%v", err)
	}
	if _, err := ParsePublicKey(base64.StdEncoding.EncodeToString(make([]byte, 64))); err == nil || !strings.Contains(err.Error(), "长度无效") {
		t.Fatalf("64 字节公钥应报错：%v", err)
	}
}

func TestParseSums(t *testing.T) {
	rel := newRelease(t, "netops-edge-linux-amd64", []byte("binary"))
	dir := t.TempDir()
	content := "# 注释行\n\n" +
		strings.ToUpper(rel.sha) + "  netops-edge-linux-amd64\n" +
		rel.sha + " *./other-file\n" +
		"short  ignored-file\n" +
		"onlyonecolumn\n" +
		"  " + rel.sha + "   sub/dir/third.bin\r\n"
	sumsPath := filepath.Join(dir, "SHA256SUMS")
	if err := os.WriteFile(sumsPath, []byte(content), 0o644); err != nil {
		t.Fatal(err)
	}
	sums, err := ParseSums(sumsPath)
	if err != nil {
		t.Fatalf("ParseSums: %v", err)
	}
	if len(sums) != 3 {
		t.Fatalf("条目数=%d，期望 3：%v", len(sums), sums)
	}
	if sums["netops-edge-linux-amd64"] != rel.sha || sums["other-file"] != rel.sha || sums["third.bin"] != rel.sha {
		t.Fatalf("解析结果不符：%v", sums)
	}
	if _, err := ParseSums(filepath.Join(dir, "missing")); err == nil || !strings.Contains(err.Error(), "读取 SHA256SUMS 失败") {
		t.Fatalf("文件不存在应报错：%v", err)
	}
}

func TestVerifyFile(t *testing.T) {
	data := []byte("new-binary-content")
	rel := newRelease(t, "netops-edge-linux-amd64", data)

	// 成功：默认 sums/sig 路径（同目录 SHA256SUMS 与 <bin>.sig）。
	pkg, err := VerifyFile(rel.binPath, "", "", rel.pub)
	if err != nil {
		t.Fatalf("VerifyFile: %v", err)
	}
	if pkg.Path != rel.binPath || pkg.SHA256 != rel.sha || pkg.Size != int64(len(data)) {
		t.Fatalf("Package 不符：%+v", pkg)
	}

	// 无公钥 → ErrNoPublicKey。
	if _, err := VerifyFile(rel.binPath, "", "", nil); !errors.Is(err, ErrNoPublicKey) {
		t.Fatalf("nil 公钥应为 ErrNoPublicKey：%v", err)
	}
	if _, err := VerifyFile("  ", "", "", rel.pub); err == nil {
		t.Fatalf("空路径应报错")
	}

	// 篡改二进制但保留原 sums/sig → 哈希不一致。
	bad := newRelease(t, "netops-edge-linux-amd64", []byte("original"))
	if err := os.WriteFile(bad.binPath, []byte("tampered"), 0o755); err != nil {
		t.Fatal(err)
	}
	if _, err := VerifyFile(bad.binPath, "", "", bad.pub); !errors.Is(err, ErrHashMismatch) {
		t.Fatalf("篡改二进制应为 ErrHashMismatch：%v", err)
	}

	// 攻击者重算 SHA256SUMS 但无法伪造签名 → 签名校验失败。
	if err := os.WriteFile(bad.sumsPath, []byte(sha256Hex([]byte("tampered"))+"  netops-edge-linux-amd64\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := VerifyFile(bad.binPath, "", "", bad.pub); !errors.Is(err, ErrSignatureInvalid) {
		t.Fatalf("重算哈希但签名不符应为 ErrSignatureInvalid：%v", err)
	}

	// SHA256SUMS 中没有该文件条目。
	other := filepath.Join(rel.dir, "unlisted.bin")
	if err := os.WriteFile(other, data, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(other+".sig", []byte(base64.StdEncoding.EncodeToString(ed25519.Sign(rel.priv, data))), 0o644); err != nil {
		t.Fatal(err)
	}
	if _, err := VerifyFile(other, "", "", rel.pub); !errors.Is(err, ErrHashMismatch) || !strings.Contains(err.Error(), "没有 unlisted.bin 的条目") {
		t.Fatalf("缺少条目应为 ErrHashMismatch：%v", err)
	}

	// 签名文件缺失。
	noSig := filepath.Join(rel.dir, "netops-edge-linux-amd64-nosig")
	_ = os.WriteFile(noSig, data, 0o755)
	_ = os.WriteFile(filepath.Join(rel.dir, "SHA256SUMS"), []byte(rel.sha+"  netops-edge-linux-amd64\n"+rel.sha+"  netops-edge-linux-amd64-nosig\n"), 0o644)
	if _, err := VerifyFile(noSig, "", "", rel.pub); err == nil || !strings.Contains(err.Error(), "读取签名文件失败") {
		t.Fatalf("缺少签名文件应报错：%v", err)
	}

	// 签名格式无效（非 Base64 / 长度不符）。
	sigCases := map[string]string{
		"非 Base64": "!!!not-base64!!!",
		"长度不符":     base64.StdEncoding.EncodeToString([]byte("short")),
		"空文件":      "  \n",
	}
	for name, content := range sigCases {
		if err := os.WriteFile(rel.sigPath, []byte(content), 0o644); err != nil {
			t.Fatal(err)
		}
		if _, err := VerifyFile(rel.binPath, "", "", rel.pub); !errors.Is(err, ErrSignatureInvalid) || !strings.Contains(err.Error(), "签名文件格式无效") {
			t.Errorf("%s 应为签名格式无效：%v", name, err)
		}
	}

	// 其他密钥签发的签名。
	_, otherPriv, _ := ed25519.GenerateKey(rand.Reader)
	_ = os.WriteFile(rel.sigPath, []byte(base64.StdEncoding.EncodeToString(ed25519.Sign(otherPriv, rel.data))), 0o644)
	if _, err := VerifyFile(rel.binPath, "", "", rel.pub); !errors.Is(err, ErrSignatureInvalid) {
		t.Fatalf("其他密钥签名应为 ErrSignatureInvalid：%v", err)
	}
	// 使用正确密钥但签的是别的数据。
	_ = os.WriteFile(rel.sigPath, []byte(base64.StdEncoding.EncodeToString(ed25519.Sign(rel.priv, []byte("other")))), 0o644)
	if _, err := VerifyFile(rel.binPath, "", "", rel.pub); !errors.Is(err, ErrSignatureInvalid) {
		t.Fatalf("签名对象不符应为 ErrSignatureInvalid：%v", err)
	}

	// 正确签名（带换行折行与空白）可通过。
	sig := base64.StdEncoding.EncodeToString(ed25519.Sign(rel.priv, rel.data))
	wrapped := sig[:20] + "\n" + sig[20:40] + "\r\n  " + sig[40:] + "\n"
	_ = os.WriteFile(rel.sigPath, []byte(wrapped), 0o644)
	if _, err := VerifyFile(rel.binPath, "", "", rel.pub); err != nil {
		t.Fatalf("折行签名应通过：%v", err)
	}

	// 自定义 sums/sig 路径。
	custom := filepath.Join(t.TempDir(), "CUSTOM.sums")
	_ = os.WriteFile(custom, []byte(rel.sha+"  netops-edge-linux-amd64\n"), 0o644)
	if _, err := VerifyFile(rel.binPath, custom, rel.sigPath+".copy", rel.pub); err == nil {
		t.Fatalf("自定义签名路径不存在应报错")
	}
	if _, err := VerifyFile(rel.binPath, custom, "", rel.pub); err != nil {
		t.Fatalf("自定义 sums 路径应通过：%v", err)
	}
}

// ---------- Apply ----------

func TestApplyValidationAndTradingProtection(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	current, prevDir := setupInstall(t, "OLD")
	runner := newFakeRunner()

	baseClock := newFakeClock()
	base := Options{PackagePath: rel.binPath, CurrentPath: current, PrevDir: prevDir, Service: "netops-collector", Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: baseClock.Now, Sleep: baseClock.Sleep}

	// 缺少必填项。
	for name, mutate := range map[string]func(o *Options){
		"缺升级包":  func(o *Options) { o.PackagePath = "" },
		"缺当前路径": func(o *Options) { o.CurrentPath = "" },
		"缺服务名":  func(o *Options) { o.Service = "" },
	} {
		o := base
		mutate(&o)
		if _, err := NewApplier(o).Apply(ctx); err == nil {
			t.Errorf("%s 应报错", name)
		}
	}

	// Slot 为 nil → fail closed。
	o := base
	o.Slot = nil
	res, err := NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrTradingProtected) || res.Replaced || res.BackedUp {
		t.Fatalf("Slot 为 nil 应拒绝升级：res=%+v err=%v", res, err)
	}

	// 交易时段拒绝升级，旧版本原样保留、不执行任何 systemctl。
	o = base
	o.Slot = func(time.Time) policy.Effective {
		return policy.Effective{Slot: policy.SlotTrading, NextSwitchAt: 1700003600000, Params: policy.DefaultSlotParams()}
	}
	clk := newFakeClock()
	o.Now, o.Sleep = clk.Now, clk.Sleep
	res, err = NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrTradingProtected) || !strings.Contains(err.Error(), "当前档位=TRADING") || res.Verified || res.Replaced || res.Restarted {
		t.Fatalf("交易时段应拒绝升级：res=%+v err=%v", res, err)
	}
	if got := readFile(t, current); got != "OLD" {
		t.Fatalf("交易时段拒绝后当前版本被改动：%q", got)
	}
	if len(runner.commands()) != 0 {
		t.Fatalf("交易时段拒绝不应执行命令：%v", runner.commands())
	}
	if _, err := os.Stat(filepath.Join(prevDir, "netops-edge.prev")); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("交易时段拒绝不应产生备份：%v", err)
	}

	// 多个非交易档位均允许（STANDARD / POST_CLOSE / NIGHT）。
	for _, slot := range []string{policy.SlotStandard, policy.SlotPostClose, policy.SlotNight} {
		c, p := setupInstall(t, "OLD")
		r := newFakeRunner()
		clk := newFakeClock()
		o := base
		o.CurrentPath, o.PrevDir, o.Runner = c, p, r
		o.Now, o.Sleep = clk.Now, clk.Sleep
		o.Slot = func(time.Time) policy.Effective {
			return policy.Effective{Slot: slot, Params: policy.DefaultSlotParams()}
		}
		if res, err := NewApplier(o).Apply(ctx); err != nil || !res.HealthOK {
			t.Errorf("档位 %s 应允许升级：res=%+v err=%v", slot, res, err)
		}
	}
}

func TestApplyVerifyFailuresLeaveCurrentUntouched(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	runner := newFakeRunner()
	clk := newFakeClock()
	mk := func(current, prevDir string, mutate func(o *Options)) Options {
		o := Options{PackagePath: rel.binPath, CurrentPath: current, PrevDir: prevDir, Service: "netops-collector", Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep}
		if mutate != nil {
			mutate(&o)
		}
		return o
	}

	// 无公钥（且内置公钥为空）→ fail closed。
	current, prev := setupInstall(t, "OLD")
	oldBuiltin := ReleasePublicKeyB64
	ReleasePublicKeyB64 = ""
	res, err := NewApplier(mk(current, prev, func(o *Options) { o.PublicKey = nil })).Apply(ctx)
	ReleasePublicKeyB64 = oldBuiltin
	if !errors.Is(err, ErrNoPublicKey) || res.Verified || res.Replaced || readFile(t, current) != "OLD" {
		t.Fatalf("无公钥应拒绝且不触碰旧版本：res=%+v err=%v", res, err)
	}

	// 公钥 Base64 非法。
	res, err = NewApplier(mk(current, prev, func(o *Options) { o.PublicKey = nil; o.PublicKeyB64 = "bad" })).Apply(ctx)
	if err == nil || res.Replaced || readFile(t, current) != "OLD" {
		t.Fatalf("非法公钥应拒绝：res=%+v err=%v", res, err)
	}

	// 签名不符（换一把公钥）。
	otherPub, _, _ := ed25519.GenerateKey(rand.Reader)
	res, err = NewApplier(mk(current, prev, func(o *Options) { o.PublicKey = otherPub })).Apply(ctx)
	if !errors.Is(err, ErrSignatureInvalid) || res.Verified || res.Replaced || readFile(t, current) != "OLD" {
		t.Fatalf("签名不符应拒绝：res=%+v err=%v", res, err)
	}

	// 哈希不符。
	if err := os.WriteFile(rel.binPath, []byte("NEW-TAMPERED"), 0o755); err != nil {
		t.Fatal(err)
	}
	res, err = NewApplier(mk(current, prev, nil)).Apply(ctx)
	if !errors.Is(err, ErrHashMismatch) || res.Replaced || readFile(t, current) != "OLD" {
		t.Fatalf("哈希不符应拒绝：res=%+v err=%v", res, err)
	}
	_ = os.WriteFile(rel.binPath, []byte("NEW"), 0o755) // 还原

	// 升级包不存在。
	res, err = NewApplier(mk(current, prev, func(o *Options) { o.PackagePath = filepath.Join(rel.dir, "missing") })).Apply(ctx)
	if err == nil || res.Replaced || readFile(t, current) != "OLD" {
		t.Fatalf("升级包不存在应拒绝：res=%+v err=%v", res, err)
	}

	if len(runner.commands()) != 0 {
		t.Fatalf("校验失败不应执行任何 systemctl 命令：%v", runner.commands())
	}
	if _, err := os.Stat(prev); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("校验失败不应创建备份目录：%v", err)
	}
}

func TestApplySuccessSystem(t *testing.T) {
	ctx := context.Background()
	oldContent := "OLD-BINARY"
	rel := newRelease(t, "netops-edge", []byte("NEW-BINARY"))
	current, prev := setupInstall(t, oldContent)
	runner := newFakeRunner()
	clk := newFakeClock()
	var logs []string
	var healthCalls int
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthCheck: func(ctx context.Context) error { healthCalls++; return nil },
		Logf:        func(format string, args ...any) { logs = append(logs, format) },
	}
	res, err := NewApplier(o).Apply(ctx)
	if err != nil {
		t.Fatalf("Apply: %v", err)
	}
	if !res.Verified || res.SHA256 != rel.sha || !res.BackedUp || res.BackupPath != filepath.Join(prev, "netops-edge.prev") ||
		!res.Replaced || !res.Restarted || !res.HealthOK || res.RolledBack || res.Message != "升级成功" ||
		res.CurrentPath != current || res.Service != "netops-collector" || res.Package != rel.binPath {
		t.Fatalf("升级结果不符：%+v", res)
	}
	if got := readFile(t, current); got != "NEW-BINARY" {
		t.Fatalf("当前二进制未替换：%q", got)
	}
	if got := readFile(t, res.BackupPath); got != oldContent {
		t.Fatalf("备份内容不符：%q", got)
	}
	if runner.count("systemctl restart netops-collector") != 1 {
		t.Fatalf("应重启服务一次：%v", runner.commands())
	}
	// 注入的 HealthCheck 每次成功；StablePeriod 默认 2s、间隔 500ms → 5 次检查（t=0,0.5,1.0,1.5,2.0）。
	if healthCalls != 5 {
		t.Fatalf("健康检查次数=%d，期望 5（连续稳定 2 秒）", healthCalls)
	}
	// 默认记录文件路径：PrevDir/upgrade-record.json。
	rec, err := ReadRecord(filepath.Join(prev, "upgrade-record.json"))
	if err != nil || rec == nil {
		t.Fatalf("读取升级记录失败：%v", err)
	}
	if rec["service"] != "netops-collector" || rec["sha256"] != rel.sha || rec["package"] != rel.binPath ||
		rec["backupPath"] != res.BackupPath || rec["previousHash"] != sha256Hex([]byte(oldContent)) ||
		rec["size"] != float64(len("NEW-BINARY")) || rec["appliedAt"].(float64) <= 0 {
		t.Fatalf("升级记录不符：%v", rec)
	}
	if len(logs) == 0 {
		t.Errorf("应输出升级日志")
	}
}

func TestApplySuccessUserModeWithDefaultLivenessAndHealthURL(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-agent", []byte("AGENT-V2"))
	current, prev := setupInstall(t, "AGENT-V1")
	runner := newFakeRunner()

	// 健康端点：第一次 500，之后校验 X-Site-Token 后返回 200。
	var mu sync.Mutex
	var tokens []string
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		calls++
		n := calls
		tokens = append(tokens, r.Header.Get("X-Site-Token"))
		mu.Unlock()
		if n == 1 {
			w.WriteHeader(500)
			return
		}
		if r.Header.Get("X-Site-Token") != "site-tok" {
			w.WriteHeader(401)
			return
		}
		w.WriteHeader(200)
	}))
	defer srv.Close()

	clk := newFakeClock()
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-agent", UserMode: true,
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthURL: srv.URL + "/internal/v1/ping", HealthToken: "site-tok", HTTPClient: srv.Client(),
	}
	res, err := NewApplier(o).Apply(ctx)
	if err != nil {
		t.Fatalf("Apply: %v", err)
	}
	if !res.HealthOK || res.RolledBack || readFile(t, current) != "AGENT-V2" {
		t.Fatalf("升级结果不符：%+v", res)
	}
	// 用户级 systemctl 参数。
	if runner.count("systemctl --user restart netops-agent") != 1 {
		t.Fatalf("应以 --user 重启：%v", runner.commands())
	}
	if runner.count("systemctl --user is-active netops-agent") < 5 {
		t.Fatalf("应通过 systemctl --user is-active 检查进程存活：%v", runner.commands())
	}
	// 第 1 次 500 → 重置稳定计时；之后需连续 2s（5 次 200）。
	if calls != 6 {
		t.Fatalf("健康端点调用次数=%d，期望 6", calls)
	}
	for _, tok := range tokens[1:] {
		if tok != "site-tok" {
			t.Errorf("健康探测应携带 X-Site-Token：%q", tok)
		}
	}
}

func TestApplyRollbackOnHealthFailure(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("BROKEN-NEW"))
	current, prev := setupInstall(t, "GOOD-OLD")
	runner := newFakeRunner()
	clk := newFakeClock()
	calls := 0
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthCheck: func(ctx context.Context) error { calls++; return errors.New("进程已退出") },
	}
	res, err := NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrHealthCheck) {
		t.Fatalf("健康检查失败应返回 ErrHealthCheck：%v", err)
	}
	if !res.RolledBack || res.Replaced || res.HealthOK || res.Message != "已回滚到上一版本" || !res.BackedUp || !res.Restarted {
		t.Fatalf("回滚结果不符：%+v", res)
	}
	if got := readFile(t, current); got != "GOOD-OLD" {
		t.Fatalf("健康检查失败后应回滚到旧版本：%q", got)
	}
	// 重启新版本 1 次 + 回滚后重启 1 次。
	if runner.count("systemctl restart netops-collector") != 2 {
		t.Fatalf("应重启两次（新版本 + 回滚）：%v", runner.commands())
	}
	// 20s 超时 / 500ms 间隔 → 41 次检查。
	if calls != 41 {
		t.Fatalf("健康检查次数=%d，期望 41", calls)
	}
}

func TestApplyRollbackWhenRestartFails(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	clk := newFakeClock()
	base := func(current, prev string, runner *fakeRunner) Options {
		return Options{
			PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
			Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
			HealthCheck: func(ctx context.Context) error { return nil },
		}
	}

	// 首次 restart 失败，回滚时 restart 成功。
	current, prev := setupInstall(t, "OLD")
	runner := newFakeRunner()
	runner.failTimes["systemctl restart netops-collector"] = 1
	res, err := NewApplier(base(current, prev, runner)).Apply(ctx)
	if err == nil || !strings.Contains(err.Error(), "重启服务失败") || errors.Is(err, ErrHealthCheck) {
		t.Fatalf("重启失败应返回重启错误：%v", err)
	}
	if !res.RolledBack || res.Replaced || res.HealthOK || readFile(t, current) != "OLD" {
		t.Fatalf("重启失败应回滚：res=%+v content=%q", res, readFile(t, current))
	}
	if runner.count("systemctl restart netops-collector") != 2 {
		t.Fatalf("重启失败后应再次重启回滚后的旧版本：%v", runner.commands())
	}

	// 回滚后的 restart 也失败 → 错误信息说明回滚后重启失败，但文件已恢复。
	current, prev = setupInstall(t, "OLD")
	runner = newFakeRunner()
	runner.failTimes["systemctl restart netops-collector"] = 2
	res, err = NewApplier(base(current, prev, runner)).Apply(ctx)
	if err == nil || !strings.Contains(err.Error(), "回滚后重启服务失败") {
		t.Fatalf("回滚重启失败应说明：%v", err)
	}
	if !res.RolledBack || readFile(t, current) != "OLD" {
		t.Fatalf("文件应已恢复为旧版本：res=%+v content=%q", res, readFile(t, current))
	}
}

func TestApplyWithoutPreviousBinary(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))

	// 全新安装（无旧版本）：不备份，成功后直接写入记录且 previousHash 为空。
	root := t.TempDir()
	current := filepath.Join(root, "opt", "netops", "bin", "netops-edge")
	prev := filepath.Join(root, "opt", "netops", "prev")
	runner := newFakeRunner()
	clk := newFakeClock()
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthCheck: func(ctx context.Context) error { return nil },
	}
	res, err := NewApplier(o).Apply(ctx)
	if err != nil {
		t.Fatalf("Apply: %v", err)
	}
	if res.BackedUp || res.BackupPath != "" || !res.Replaced || !res.HealthOK || readFile(t, current) != "NEW" {
		t.Fatalf("无旧版本时结果不符：%+v", res)
	}
	rec, _ := ReadRecord(filepath.Join(prev, "upgrade-record.json"))
	if rec == nil || rec["previousHash"] != "" {
		t.Fatalf("无旧版本时 previousHash 应为空：%v", rec)
	}

	// 无旧版本且健康检查失败：无法回滚，报告未回滚。
	current2 := filepath.Join(t.TempDir(), "opt", "netops", "bin", "netops-edge")
	o.CurrentPath = current2
	o.PrevDir = filepath.Join(filepath.Dir(filepath.Dir(current2)), "prev")
	o.HealthCheck = func(ctx context.Context) error { return errors.New("bad") }
	res, err = NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrHealthCheck) || res.RolledBack || res.HealthOK {
		t.Fatalf("无备份时健康失败应报告未回滚：res=%+v err=%v", res, err)
	}
	// 无备份无法回滚：新版本文件保留，且 rollback 不再额外重启。
	if got := readFile(t, current2); got != "NEW" {
		t.Fatalf("无备份时新版本文件应保留：%q", got)
	}
	if n := runner.count("systemctl restart netops-collector"); n != 2 {
		t.Fatalf("两次升级各重启一次，共 2 次：%v", runner.commands())
	}
}

func TestApplyCustomRecordPathAndPublicKeyResolution(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	b64 := base64.StdEncoding.EncodeToString(rel.pub)

	// PublicKeyB64 路径 + 自定义记录路径。
	current, prev := setupInstall(t, "OLD")
	record := filepath.Join(t.TempDir(), "rec", "upgrade.json")
	clk1 := newFakeClock()
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, RecordPath: record, Service: "netops-collector",
		Runner: newFakeRunner(), PublicKeyB64: b64, Slot: stdSlot, Now: clk1.Now, Sleep: clk1.Sleep,
		HealthCheck: func(ctx context.Context) error { return nil },
	}
	res, err := NewApplier(o).Apply(ctx)
	if err != nil || !res.HealthOK {
		t.Fatalf("PublicKeyB64 升级失败：res=%+v err=%v", res, err)
	}
	if rec, err := ReadRecord(record); err != nil || rec == nil || rec["sha256"] != rel.sha {
		t.Fatalf("自定义记录路径不符：%v %v", rec, err)
	}

	// 内置公钥（ReleasePublicKeyB64）路径。
	oldBuiltin := ReleasePublicKeyB64
	ReleasePublicKeyB64 = b64
	defer func() { ReleasePublicKeyB64 = oldBuiltin }()
	current, prev = setupInstall(t, "OLD")
	clk2 := newFakeClock()
	o = Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: newFakeRunner(), Slot: stdSlot, Now: clk2.Now, Sleep: clk2.Sleep,
		HealthCheck: func(ctx context.Context) error { return nil },
	}
	if res, err := NewApplier(o).Apply(ctx); err != nil || !res.HealthOK {
		t.Fatalf("内置公钥升级失败：res=%+v err=%v", res, err)
	}
}

func TestApplyDefaultProcessAliveStates(t *testing.T) {
	ctx := context.Background()
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	clk := newFakeClock()

	cases := []struct {
		name    string
		out     string
		failErr error
		wantOK  bool
	}{
		{"active", "active\n", nil, true},
		{"activating 视为未就绪", "activating", nil, false},
		{"auto-restart 视为未就绪", "auto-restart", nil, false},
		{"failed", "failed", nil, false},
		{"systemctl 报错", "", errors.New("exit status 3"), false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			current, prev := setupInstall(t, "OLD")
			runner := newFakeRunner()
			runner.out["systemctl is-active netops-collector"] = tc.out
			if tc.failErr != nil {
				runner.failAlways["systemctl is-active netops-collector"] = tc.failErr
			}
			o := Options{
				PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
				Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
				HealthTimeout: 2 * time.Second, HealthInterval: 500 * time.Millisecond, StablePeriod: time.Second,
			}
			res, err := NewApplier(o).Apply(ctx)
			if tc.wantOK {
				if err != nil || !res.HealthOK || readFile(t, current) != "NEW" {
					t.Fatalf("应升级成功：res=%+v err=%v", res, err)
				}
				// 连续稳定 1s、间隔 500ms → t=0,0.5,1.0 共 3 次。
				if n := runner.count("systemctl is-active netops-collector"); n != 3 {
					t.Fatalf("is-active 调用次数=%d，期望 3", n)
				}
			} else {
				if !errors.Is(err, ErrHealthCheck) || !res.RolledBack || res.HealthOK || readFile(t, current) != "OLD" {
					t.Fatalf("应判定不健康并回滚：res=%+v err=%v", res, err)
				}
			}
		})
	}
}

func TestApplyHealthCheckContextCanceled(t *testing.T) {
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	current, prev := setupInstall(t, "OLD")
	runner := newFakeRunner()
	clk := newFakeClock()
	ctx, cancel := context.WithCancel(context.Background())
	calls := 0
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthCheck: func(ctx context.Context) error {
			calls++
			if calls == 2 {
				cancel()
			}
			return errors.New("尚未就绪")
		},
	}
	res, err := NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrHealthCheck) || !res.RolledBack || readFile(t, current) != "OLD" {
		t.Fatalf("取消上下文应回滚：res=%+v err=%v", res, err)
	}
	if calls != 2 {
		t.Fatalf("取消后应立即停止健康检查：calls=%d", calls)
	}
}

func TestApplyContextAlreadyCanceled(t *testing.T) {
	rel := newRelease(t, "netops-edge", []byte("NEW"))
	current, prev := setupInstall(t, "OLD")
	runner := newFakeRunner()
	clk := newFakeClock()
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	calls := 0
	o := Options{
		PackagePath: rel.binPath, CurrentPath: current, PrevDir: prev, Service: "netops-collector",
		Runner: runner, PublicKey: rel.pub, Slot: stdSlot, Now: clk.Now, Sleep: clk.Sleep,
		HealthCheck: func(ctx context.Context) error { calls++; return errors.New("x") },
	}
	res, err := NewApplier(o).Apply(ctx)
	if !errors.Is(err, ErrHealthCheck) || !res.RolledBack || calls != 1 {
		t.Fatalf("已取消上下文应在首次检查后退出并回滚：calls=%d res=%+v err=%v", calls, res, err)
	}
}

func TestReadRecordAndDefaults(t *testing.T) {
	if rec, err := ReadRecord(filepath.Join(t.TempDir(), "none.json")); err != nil || rec != nil {
		t.Fatalf("记录不存在应返回 nil,nil：%v %v", rec, err)
	}
	bad := filepath.Join(t.TempDir(), "bad.json")
	_ = os.WriteFile(bad, []byte("{bad"), 0o644)
	if _, err := ReadRecord(bad); err == nil {
		t.Fatal("非法记录文件应报错")
	}
	// NewApplier 补齐默认值：PrevDir 由 CurrentPath 推导为 <root>/opt/netops/prev。
	a := NewApplier(Options{CurrentPath: "/opt/netops/bin/netops-edge"})
	if a.opt.PrevDir != filepath.FromSlash("/opt/netops/prev") && filepath.Base(a.opt.PrevDir) != "prev" {
		t.Fatalf("PrevDir 推导不符：%s", a.opt.PrevDir)
	}
	if a.opt.RecordPath != filepath.Join(a.opt.PrevDir, "upgrade-record.json") ||
		a.opt.HealthTimeout != DefaultHealthTimeout || a.opt.HealthInterval != 500*time.Millisecond || a.opt.StablePeriod != 2*time.Second {
		t.Fatalf("默认值不符：%+v", a.opt)
	}
	if a.opt.Now == nil || a.opt.Sleep == nil {
		t.Fatal("Now/Sleep 应有默认实现")
	}
}

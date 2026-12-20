package installer

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
)

type fakeRunner struct {
	mu    sync.Mutex
	cmds  []string
	look  map[string]bool
	outs  map[string]string // 完整命令行 → 输出
	fails map[string]error  // 完整命令行或命令名 → 错误
}

func newFakeRunner(look ...string) *fakeRunner {
	f := &fakeRunner{look: map[string]bool{}, outs: map[string]string{}, fails: map[string]error{}}
	for _, l := range look {
		f.look[l] = true
	}
	return f
}

func (f *fakeRunner) Run(ctx context.Context, name string, args ...string) (string, error) {
	line := strings.TrimSpace(name + " " + strings.Join(args, " "))
	f.mu.Lock()
	f.cmds = append(f.cmds, line)
	f.mu.Unlock()
	if err, ok := f.fails[line]; ok {
		return "", err
	}
	if err, ok := f.fails[name]; ok {
		return "", err
	}
	return f.outs[line], nil
}

func (f *fakeRunner) LookPath(name string) bool { return f.look[name] }

func (f *fakeRunner) commands() []string {
	f.mu.Lock()
	defer f.mu.Unlock()
	return append([]string(nil), f.cmds...)
}

func (f *fakeRunner) find(prefix string) []string {
	var out []string
	for _, c := range f.commands() {
		if c == prefix || strings.HasPrefix(c, prefix+" ") {
			out = append(out, c)
		}
	}
	return out
}

func (f *fakeRunner) has(exact string) bool {
	for _, c := range f.commands() {
		if c == exact {
			return true
		}
	}
	return false
}

func stepNames(res *Result) []string {
	out := make([]string, 0, len(res.Steps))
	for _, s := range res.Steps {
		out = append(out, s.Name)
	}
	return out
}

func containsStep(res *Result, name string) bool {
	for _, s := range res.Steps {
		if s.Name == name {
			return true
		}
	}
	return false
}

func hasWarning(res *Result, sub string) bool {
	for _, w := range res.Warnings {
		if strings.Contains(w, sub) {
			return true
		}
	}
	return false
}

func TestUnitNameAndDefaultPaths(t *testing.T) {
	if UnitName(RoleCollector) != CollectorUnit || UnitName(RoleAgent) != AgentUnit || UnitName("other") != CollectorUnit {
		t.Fatalf("UnitName 不符：%s %s", UnitName(RoleCollector), UnitName(RoleAgent))
	}
	root := t.TempDir()
	p := DefaultPaths(root, RoleCollector, false, "msrm")
	if p.BinDir != filepath.Join(root, "opt", "netops", "bin") ||
		p.BinPath != filepath.Join(root, "opt", "netops", "bin", BinaryName) ||
		p.EtcDir != filepath.Join(root, "etc", "netops-edge") ||
		p.ConfigPath != filepath.Join(root, "etc", "netops-edge", "config.yaml") ||
		p.UnitDir != filepath.Join(root, "etc", "systemd", "system") ||
		p.UnitPath != filepath.Join(root, "etc", "systemd", "system", CollectorUnit) ||
		p.SysctlFile != filepath.Join(root, "etc", "sysctl.d", "90-netops-ping.conf") ||
		p.DataOwner != "msrm" || p.Root != root {
		t.Fatalf("采集器系统级路径不符：%+v", p)
	}
	if p.StateDir != filepath.Join(root, "var", "lib", "netops-edge") {
		t.Fatalf("状态目录不符：%s", p.StateDir)
	}

	pa := DefaultPaths(root, RoleAgent, false, "msrm")
	if pa.UnitPath != filepath.Join(root, "etc", "systemd", "system", AgentUnit) || pa.ConfigPath != filepath.Join(root, "etc", "netops-edge", "agent.yaml") {
		t.Fatalf("Agent 路径不符：%+v", pa)
	}

	pu := DefaultPaths(root, RoleCollector, true, "tina")
	home := filepath.Join(root, "home", "tina")
	if pu.UnitDir != filepath.Join(home, ".config", "systemd", "user") ||
		pu.UnitPath != filepath.Join(home, ".config", "systemd", "user", CollectorUnit) ||
		pu.StateDir != filepath.Join(home, ".local", "state", "netops-edge") ||
		pu.BinPath != p.BinPath || pu.EtcDir != p.EtcDir {
		t.Fatalf("用户级路径不符：%+v", pu)
	}
	// 空 Root 默认 "/"。
	pd := DefaultPaths("", RoleCollector, false, "msrm")
	if pd.Root != string(filepath.Separator) {
		t.Fatalf("空 Root 应默认为根目录：%q", pd.Root)
	}
}

func TestSystemdUnitContent(t *testing.T) {
	p := DefaultPaths("/opt-root", RoleCollector, false, "msrm")
	unit := SystemdUnit(RoleCollector, p, false)
	wantLines := []string{
		"[Unit]",
		"Description=NetOps Edge Collector",
		"After=network-online.target",
		"Wants=network-online.target",
		"[Service]",
		"Type=simple",
		"User=msrm",
		"Group=msrm",
		"ExecStart=" + p.BinPath + " collector --config " + p.ConfigPath,
		"Restart=always",
		"RestartSec=5",
		"NoNewPrivileges=true",
		"ProtectSystem=strict",
		"ProtectHome=true",
		"PrivateTmp=true",
		"ReadWritePaths=" + p.StateDir,
		"RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX",
		"LimitNOFILE=65536",
		"[Install]",
		"WantedBy=multi-user.target",
	}
	for _, l := range wantLines {
		if !hasLine(unit, l) {
			t.Errorf("采集器系统级单元缺少行 %q\n%s", l, unit)
		}
	}

	agentUnit := SystemdUnit(RoleAgent, DefaultPaths("/opt-root", RoleAgent, false, "msrm"), false)
	for _, l := range []string{"Description=NetOps Edge Agent", "WantedBy=multi-user.target"} {
		if !hasLine(agentUnit, l) {
			t.Errorf("Agent 系统级单元缺少行 %q\n%s", l, agentUnit)
		}
	}
	if strings.Contains(agentUnit, " collector ") || !strings.Contains(agentUnit, " agent --config ") {
		t.Errorf("Agent 单元 ExecStart 应使用 agent 子命令：\n%s", agentUnit)
	}

	// 用户级单元：不含 User/Group/Protect*，WantedBy=default.target。
	up := DefaultPaths("/opt-root", RoleCollector, true, "tina")
	userUnit := SystemdUnit(RoleCollector, up, true)
	for _, forbidden := range []string{"User=", "Group=", "ProtectSystem", "ProtectHome"} {
		if strings.Contains(userUnit, forbidden) {
			t.Errorf("用户级单元不应包含 %q：\n%s", forbidden, userUnit)
		}
	}
	for _, l := range []string{"NoNewPrivileges=true", "PrivateTmp=true", "WantedBy=default.target", "ReadWritePaths=" + up.StateDir, "ExecStart=" + up.BinPath + " collector --config " + up.ConfigPath} {
		if !hasLine(userUnit, l) {
			t.Errorf("用户级单元缺少行 %q\n%s", l, userUnit)
		}
	}
	if SysctlPingContent != "net.ipv4.ping_group_range = 0 2147483647\n" {
		t.Errorf("SysctlPingContent 不符：%q", SysctlPingContent)
	}
}

func hasLine(s, line string) bool {
	for _, l := range strings.Split(s, "\n") {
		if l == line {
			return true
		}
	}
	return false
}

func writeSourceBinary(t *testing.T, content string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "netops-edge-linux-amd64")
	if err := os.WriteFile(p, []byte(content), 0o755); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestInstallCollectorSystem(t *testing.T) {
	root := t.TempDir()
	src := writeSourceBinary(t, "FAKE-BINARY-CONTENT")
	runner := newFakeRunner("useradd", "sysctl", "systemctl", "firewall-cmd")
	res, err := Install(context.Background(), Options{
		Root: root, Role: RoleCollector, SiteCode: "SH-IDC-01", SourceBinary: src, OpenAgentPort: true, Runner: runner,
	})
	if err != nil {
		t.Fatalf("Install: %v", err)
	}
	p := res.Paths
	if res.Username != DefaultUser || res.ICMPMode != "socket" {
		t.Fatalf("结果不符：user=%s icmp=%s", res.Username, res.ICMPMode)
	}
	// 目录。
	for _, d := range []string{p.BinDir, p.EtcDir, p.StateDir} {
		if fi, err := os.Stat(d); err != nil || !fi.IsDir() {
			t.Errorf("目录未创建：%s", d)
		}
	}
	// 二进制已复制且内容一致。
	if raw, err := os.ReadFile(p.BinPath); err != nil || string(raw) != "FAKE-BINARY-CONTENT" {
		t.Fatalf("二进制复制失败：%v %q", err, raw)
	}
	// 单元文件内容与返回值一致。
	raw, err := os.ReadFile(p.UnitPath)
	if err != nil || string(raw) != res.UnitContent || res.UnitContent != SystemdUnit(RoleCollector, p, false) {
		t.Fatalf("单元文件内容不符：%v", err)
	}
	// sysctl 文件已写入。
	if raw, err := os.ReadFile(p.SysctlFile); err != nil || string(raw) != SysctlPingContent {
		t.Fatalf("sysctl 文件不符：%v %q", err, raw)
	}

	// 命令序列。
	wantCmds := []string{
		"id -u " + DefaultUser,
		"useradd --system --no-create-home --home-dir " + p.StateDir + " --shell /sbin/nologin " + DefaultUser,
		"sysctl -w net.ipv4.ping_group_range=0 2147483647",
		"firewall-cmd --permanent --add-port=8444/tcp",
		"firewall-cmd --reload",
		"systemctl daemon-reload",
		"systemctl enable --now " + CollectorUnit,
	}
	cmds := runner.commands()
	if len(cmds) != len(wantCmds) {
		t.Fatalf("命令数量=%d，期望 %d：\n%s", len(cmds), len(wantCmds), strings.Join(cmds, "\n"))
	}
	for i, w := range wantCmds {
		if cmds[i] != w {
			t.Errorf("第 %d 条命令=%q，期望 %q", i, cmds[i], w)
		}
	}
	for _, s := range []string{"directories", "user", "binary", "systemd-unit", "icmp", "firewalld", "systemd-enable", "done"} {
		if !containsStep(res, s) {
			t.Errorf("缺少步骤 %s（实际 %v）", s, stepNames(res))
		}
	}
	if containsStep(res, "selinux") {
		t.Errorf("测试根目录下不应判定 SELinux 启用：%v", stepNames(res))
	}
	if len(res.Warnings) != 0 {
		t.Errorf("不应有警告：%v", res.Warnings)
	}
}

func TestInstallUserModeAgent(t *testing.T) {
	root := t.TempDir()
	t.Setenv("USER", "tina")
	runner := newFakeRunner("systemctl")
	res, err := Install(context.Background(), Options{
		Root: root, Role: RoleAgent, UserMode: true, SiteCode: "SH-BROKER-01", SourceBinary: "", Runner: runner,
	})
	if err != nil {
		t.Fatalf("Install: %v", err)
	}
	if res.Username != "tina" {
		t.Fatalf("用户级安装应使用当前用户：%q", res.Username)
	}
	p := res.Paths
	home := filepath.Join(root, "home", "tina")
	if p.UnitPath != filepath.Join(home, ".config", "systemd", "user", AgentUnit) {
		t.Fatalf("用户级单元路径不符：%s", p.UnitPath)
	}
	if _, err := os.Stat(p.UnitPath); err != nil {
		t.Fatalf("单元文件未写入：%v", err)
	}
	if _, err := os.Stat(p.StateDir); err != nil {
		t.Fatalf("用户级状态目录未创建：%v", err)
	}
	// 不写 sysctl、不调用 useradd、不调用 firewall-cmd。
	if _, err := os.Stat(p.SysctlFile); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("用户级安装不应写 sysctl 文件：%v", err)
	}
	if len(runner.find("useradd")) != 0 || len(runner.find("firewall-cmd")) != 0 || len(runner.find("sysctl")) != 0 {
		t.Errorf("用户级安装不应执行提权命令：%v", runner.commands())
	}
	wantCmds := []string{"systemctl --user daemon-reload", "systemctl --user enable --now " + AgentUnit}
	cmds := runner.commands()
	if len(cmds) != len(wantCmds) || cmds[0] != wantCmds[0] || cmds[1] != wantCmds[1] {
		t.Fatalf("用户级命令序列不符：%v", cmds)
	}
	if res.ICMPMode != "none" || !hasWarning(res, "loginctl enable-linger tina") || len(res.Warnings) != 1 {
		t.Fatalf("用户级警告或 ICMP 模式不符：icmp=%s warnings=%v", res.ICMPMode, res.Warnings)
	}
	unit := res.UnitContent
	if strings.Contains(unit, "User=") || !strings.Contains(unit, "WantedBy=default.target") {
		t.Errorf("用户级单元内容不符：\n%s", unit)
	}
	// 未指定源二进制 → 跳过复制。
	var binDetail string
	for _, s := range res.Steps {
		if s.Name == "binary" {
			binDetail = s.Detail
		}
	}
	if !strings.Contains(binDetail, "跳过复制") {
		t.Errorf("未指定源二进制应跳过复制：%q", binDetail)
	}
	if containsStep(res, "icmp") || containsStep(res, "firewalld") || containsStep(res, "selinux") {
		t.Errorf("Agent 用户级安装不应含 icmp/firewalld/selinux 步骤：%v", stepNames(res))
	}
}

func TestInstallExistingUserAndSameBinary(t *testing.T) {
	root := t.TempDir()
	runner := newFakeRunner("useradd", "sysctl", "systemctl")
	runner.outs["id -u "+DefaultUser] = "999"
	// 源二进制与目标相同：先安装一次，再以目标路径作为源重装。
	first, err := Install(context.Background(), Options{Root: root, Role: RoleCollector, SourceBinary: writeSourceBinary(t, "BIN"), Runner: runner})
	if err != nil {
		t.Fatalf("首次安装失败：%v", err)
	}
	runner2 := newFakeRunner("useradd", "sysctl", "systemctl")
	runner2.outs["id -u "+DefaultUser] = "999"
	second, err := Install(context.Background(), Options{Root: root, Role: RoleCollector, SourceBinary: first.Paths.BinPath, Runner: runner2})
	if err != nil {
		t.Fatalf("重装失败：%v", err)
	}
	if len(runner2.find("useradd")) != 0 {
		t.Errorf("用户已存在时不应调用 useradd：%v", runner2.commands())
	}
	if !hasWarning(second, "") && len(second.Warnings) != 0 {
		t.Errorf("用户已存在且不开放端口时不应有警告：%v", second.Warnings)
	}
	for _, s := range second.Steps {
		if s.Name == "user" && !strings.Contains(s.Detail, "已存在") {
			t.Errorf("用户步骤应说明已存在：%q", s.Detail)
		}
		if s.Name == "binary" && !strings.Contains(s.Detail, "跳过复制") {
			t.Errorf("源与目标相同时应跳过复制：%q", s.Detail)
		}
	}
	if raw, _ := os.ReadFile(first.Paths.BinPath); string(raw) != "BIN" {
		t.Errorf("二进制内容被破坏：%q", raw)
	}
}

func TestInstallICMPFallbacks(t *testing.T) {
	t.Run("sysctl 失败降级 setcap", func(t *testing.T) {
		root := t.TempDir()
		runner := newFakeRunner("sysctl", "setcap", "systemctl")
		runner.fails["sysctl"] = errors.New("sysctl 不可用")
		res, err := Install(context.Background(), Options{Root: root, Role: RoleCollector, SysctlFail: true, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "setcap" || len(runner.find("setcap")) != 1 || runner.find("setcap")[0] != "setcap cap_net_raw+ep "+res.Paths.BinPath {
			t.Fatalf("应降级到 setcap：mode=%s cmds=%v", res.ICMPMode, runner.commands())
		}
		if _, err := os.Stat(res.Paths.SysctlFile); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("SysctlFail 时不应写 sysctl 文件")
		}
		if hasWarning(res, "ICMP 不可用") {
			t.Errorf("setcap 可用时不应警告 ICMP 不可用：%v", res.Warnings)
		}
	})
	t.Run("sysctl 命令失败降级 setcap", func(t *testing.T) {
		root := t.TempDir()
		runner := newFakeRunner("sysctl", "setcap", "systemctl")
		runner.fails["sysctl"] = errors.New("权限不足")
		res, err := Install(context.Background(), Options{Root: root, Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "setcap" || len(runner.find("setcap")) != 1 {
			t.Fatalf("sysctl 命令失败应降级 setcap：mode=%s cmds=%v", res.ICMPMode, runner.commands())
		}
	})
	t.Run("sysctl 与 setcap 均失败降级 none", func(t *testing.T) {
		root := t.TempDir()
		runner := newFakeRunner("sysctl", "setcap", "systemctl")
		runner.fails["setcap"] = errors.New("不支持")
		res, err := Install(context.Background(), Options{Root: root, Role: RoleCollector, SysctlFail: true, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "none" || !hasWarning(res, "ICMP 不可用") || !hasWarning(res, "TCP 探测") {
			t.Fatalf("应降级 none 并警告：mode=%s warnings=%v", res.ICMPMode, res.Warnings)
		}
	})
	t.Run("无 setcap 命令降级 none", func(t *testing.T) {
		runner := newFakeRunner("sysctl", "systemctl")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, PingMode: "", SysctlFail: true, SetcapFail: false, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "none" || len(runner.find("setcap")) != 0 {
			t.Fatalf("无 setcap 命令应降级 none：mode=%s cmds=%v", res.ICMPMode, runner.commands())
		}
	})
	t.Run("无 sysctl 命令时跳过 socket 路径", func(t *testing.T) {
		runner := newFakeRunner("setcap", "systemctl")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "setcap" || len(runner.find("sysctl")) != 0 || len(runner.find("setcap")) != 1 {
			t.Fatalf("缺少 sysctl 命令应直接尝试 setcap：mode=%s cmds=%v", res.ICMPMode, runner.commands())
		}
		if _, err := os.Stat(res.Paths.SysctlFile); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("缺少 sysctl 命令时不应写 sysctl 文件")
		}
	})
	t.Run("预置检测结果", func(t *testing.T) {
		runner := newFakeRunner("sysctl", "setcap", "systemctl")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, PingMode: "socket", Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if res.ICMPMode != "socket" || len(runner.find("sysctl")) != 0 || len(runner.find("setcap")) != 0 {
			t.Fatalf("预置模式不应执行 sysctl/setcap：mode=%s cmds=%v", res.ICMPMode, runner.commands())
		}
		for _, s := range res.Steps {
			if s.Name == "icmp" && !strings.Contains(s.Detail, "预置") {
				t.Errorf("icmp 步骤应说明使用预置结果：%q", s.Detail)
			}
		}
	})
}

func TestInstallAgentSkipsICMPAndFirewall(t *testing.T) {
	runner := newFakeRunner("useradd", "sysctl", "setcap", "systemctl", "firewall-cmd")
	res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleAgent, SiteCode: "SH-BROKER-01", OpenAgentPort: true, Runner: runner})
	if err != nil {
		t.Fatal(err)
	}
	if res.ICMPMode != "none" || containsStep(res, "icmp") || containsStep(res, "firewalld") {
		t.Fatalf("Agent 安装不应处理 ICMP 或防火墙：icmp=%s steps=%v", res.ICMPMode, stepNames(res))
	}
	if len(runner.find("sysctl")) != 0 || len(runner.find("setcap")) != 0 || len(runner.find("firewall-cmd")) != 0 {
		t.Errorf("Agent 安装不应执行 sysctl/setcap/firewall-cmd：%v", runner.commands())
	}
	if !runner.has("systemctl enable --now " + AgentUnit) {
		t.Errorf("应启用 Agent 单元：%v", runner.commands())
	}
}

func TestInstallSELinuxAndFirewallBranches(t *testing.T) {
	newRootWithSELinux := func(t *testing.T) string {
		root := t.TempDir()
		if err := os.MkdirAll(filepath.Join(root, "sys", "fs", "selinux"), 0o755); err != nil {
			t.Fatal(err)
		}
		return root
	}
	t.Run("SELinux 启用并执行 restorecon", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl", "restorecon")
		res, err := Install(context.Background(), Options{Root: newRootWithSELinux(t), Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		want := "restorecon -R " + res.Paths.StateDir + " " + res.Paths.EtcDir
		if !containsStep(res, "selinux") || !runner.has(want) {
			t.Fatalf("应执行 restorecon：steps=%v cmds=%v", stepNames(res), runner.commands())
		}
	})
	t.Run("SELinux 启用但 restorecon 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl", "restorecon")
		runner.fails["restorecon"] = errors.New("exit status 1")
		res, err := Install(context.Background(), Options{Root: newRootWithSELinux(t), Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatalf("restorecon 失败不应中断安装：%v", err)
		}
		if !hasWarning(res, "SELinux 打标失败") || !hasWarning(res, "ausearch -m avc") {
			t.Fatalf("应给出 SELinux 打标失败警告：%v", res.Warnings)
		}
		if containsStep(res, "selinux") {
			t.Errorf("restorecon 失败不应记为成功步骤")
		}
	})
	t.Run("SELinux 启用但没有 restorecon", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		res, err := Install(context.Background(), Options{Root: newRootWithSELinux(t), Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if !hasWarning(res, "未找到 restorecon") {
			t.Fatalf("应警告缺少 restorecon：%v", res.Warnings)
		}
	})
	t.Run("无 firewalld 命令", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, OpenAgentPort: true, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if !hasWarning(res, "未找到 firewall-cmd") || containsStep(res, "firewalld") {
			t.Fatalf("应警告缺少 firewall-cmd：%v", res.Warnings)
		}
	})
	t.Run("firewall-cmd 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl", "firewall-cmd")
		runner.fails["firewall-cmd"] = errors.New("exit status 1")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, OpenAgentPort: true, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if !hasWarning(res, "firewalld 放行 8444/tcp 失败") || containsStep(res, "firewalld") {
			t.Fatalf("应警告 firewalld 失败：%v", res.Warnings)
		}
	})
	t.Run("firewall-cmd reload 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl", "firewall-cmd")
		runner.fails["firewall-cmd --reload"] = errors.New("exit status 1")
		res, err := Install(context.Background(), Options{Root: t.TempDir(), Role: RoleCollector, OpenAgentPort: true, Runner: runner})
		if err != nil {
			t.Fatal(err)
		}
		if !hasWarning(res, "firewall-cmd --reload 失败") || containsStep(res, "firewalld") {
			t.Fatalf("应警告 reload 失败：%v", res.Warnings)
		}
	})
}

func TestInstallErrorsAndWarnings(t *testing.T) {
	ctx := context.Background()
	if _, err := Install(ctx, Options{Root: t.TempDir(), Role: "bad", Runner: newFakeRunner()}); err == nil || !strings.Contains(err.Error(), "安装角色无效") {
		t.Fatalf("非法角色应报错：%v", err)
	}
	t.Run("useradd 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		runner.fails["useradd"] = errors.New("exit status 1")
		if _, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, Runner: runner}); err == nil || !strings.Contains(err.Error(), "创建系统用户") {
			t.Fatalf("useradd 失败应报错：%v", err)
		}
	})
	t.Run("daemon-reload 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		runner.fails["systemctl daemon-reload"] = errors.New("exit status 1")
		if _, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, Runner: runner}); err == nil || !strings.Contains(err.Error(), "daemon-reload 失败") {
			t.Fatalf("daemon-reload 失败应报错：%v", err)
		}
	})
	t.Run("enable 失败", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		runner.fails["systemctl enable --now "+CollectorUnit] = errors.New("exit status 1")
		if _, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, Runner: runner}); err == nil || !strings.Contains(err.Error(), "启用服务") {
			t.Fatalf("enable 失败应报错：%v", err)
		}
	})
	t.Run("源二进制不存在", func(t *testing.T) {
		runner := newFakeRunner("useradd", "sysctl", "systemctl")
		if _, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, SourceBinary: filepath.Join(t.TempDir(), "missing"), Runner: runner}); err == nil || !strings.Contains(err.Error(), "安装二进制失败") {
			t.Fatalf("源二进制不存在应报错：%v", err)
		}
		if len(runner.find("systemctl")) != 0 {
			t.Errorf("二进制安装失败后不应继续启动服务：%v", runner.commands())
		}
	})
	t.Run("缺少系统命令时警告但继续", func(t *testing.T) {
		runner := newFakeRunner() // useradd、sysctl、setcap、systemctl 均不存在
		res, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, Runner: runner})
		if err != nil {
			t.Fatalf("缺少系统命令不应中断：%v", err)
		}
		if !hasWarning(res, "未找到 useradd") || !hasWarning(res, "未找到 systemctl") || !hasWarning(res, "ICMP 不可用") {
			t.Fatalf("警告不全：%v", res.Warnings)
		}
		if res.ICMPMode != "none" || containsStep(res, "systemd-enable") {
			t.Fatalf("无 systemctl 时不应有 systemd-enable 步骤：%v", stepNames(res))
		}
	})
	t.Run("用户级 daemon-reload 失败不中断但 enable 失败报错", func(t *testing.T) {
		runner := newFakeRunner("systemctl")
		runner.fails["systemctl --user daemon-reload"] = errors.New("exit status 1")
		res, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, UserMode: true, UserName: "tina", Runner: runner})
		if err != nil {
			t.Fatalf("用户级 daemon-reload 失败不应中断：%v", err)
		}
		if !containsStep(res, "systemd-enable") {
			t.Errorf("应继续启用用户级服务：%v", stepNames(res))
		}
		runner2 := newFakeRunner("systemctl")
		runner2.fails["systemctl --user enable --now "+CollectorUnit] = errors.New("exit status 1")
		if _, err := Install(ctx, Options{Root: t.TempDir(), Role: RoleCollector, UserMode: true, UserName: "tina", Runner: runner2}); err == nil || !strings.Contains(err.Error(), "启用服务") {
			t.Fatalf("用户级 enable 失败应报错：%v", err)
		}
	})
}

func TestUninstall(t *testing.T) {
	ctx := context.Background()
	if _, err := Uninstall(ctx, Options{Root: t.TempDir(), Role: "bad", Runner: newFakeRunner()}); err == nil || !strings.Contains(err.Error(), "卸载角色无效") {
		t.Fatalf("非法角色应报错：%v", err)
	}

	// 先安装，再默认卸载：单元移除，状态与配置目录保留。
	root := t.TempDir()
	installRunner := newFakeRunner("useradd", "sysctl", "systemctl")
	installed, err := Install(ctx, Options{Root: root, Role: RoleCollector, SourceBinary: writeSourceBinary(t, "BIN"), Runner: installRunner})
	if err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(installed.Paths.EtcDir, "config.yaml"), []byte("site: {}"), 0o600); err != nil {
		t.Fatal(err)
	}
	runner := newFakeRunner("systemctl")
	res, err := Uninstall(ctx, Options{Root: root, Role: RoleCollector, Runner: runner})
	if err != nil {
		t.Fatalf("Uninstall: %v", err)
	}
	wantCmds := []string{"systemctl disable --now " + CollectorUnit, "systemctl daemon-reload"}
	cmds := runner.commands()
	if len(cmds) != 2 || cmds[0] != wantCmds[0] || cmds[1] != wantCmds[1] {
		t.Fatalf("卸载命令序列不符：%v", cmds)
	}
	if _, err := os.Stat(installed.Paths.UnitPath); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("单元文件应被移除：%v", err)
	}
	for _, d := range []string{installed.Paths.StateDir, installed.Paths.EtcDir} {
		if _, err := os.Stat(d); err != nil {
			t.Errorf("默认卸载应保留目录 %s：%v", d, err)
		}
	}
	if !hasWarning(res, "已保留") || !hasWarning(res, "--purge") || containsStep(res, "purge") {
		t.Fatalf("默认卸载应提示保留并提供 --purge：%v steps=%v", res.Warnings, stepNames(res))
	}

	// 再次卸载（单元已不存在）不应报错。
	runner = newFakeRunner("systemctl")
	if _, err := Uninstall(ctx, Options{Root: root, Role: RoleCollector, Runner: runner}); err != nil {
		t.Fatalf("重复卸载应容忍单元不存在：%v", err)
	}

	// Purge：清理状态目录与配置目录（含其中的配置文件）。
	runner = newFakeRunner("systemctl")
	res, err = Uninstall(ctx, Options{Root: root, Role: RoleCollector, Purge: true, Runner: runner})
	if err != nil {
		t.Fatalf("Purge 卸载失败：%v", err)
	}
	for _, d := range []string{installed.Paths.StateDir, installed.Paths.EtcDir} {
		if _, err := os.Stat(d); !errors.Is(err, os.ErrNotExist) {
			t.Errorf("Purge 后目录仍存在 %s：%v", d, err)
		}
	}
	if hasWarning(res, "已保留") {
		t.Errorf("Purge 不应提示保留：%v", res.Warnings)
	}
	purgeSteps := 0
	for _, s := range res.Steps {
		if s.Name == "purge" {
			purgeSteps++
		}
	}
	if purgeSteps != 2 {
		t.Errorf("应有 2 条 purge 步骤：%v", stepNames(res))
	}
	// 二进制目录（/opt/netops/bin）不在清理范围内。
	if _, err := os.Stat(installed.Paths.BinPath); err != nil {
		t.Errorf("卸载不应删除二进制：%v", err)
	}

	// 用户级卸载。
	root2 := t.TempDir()
	ur := newFakeRunner("systemctl")
	if _, err := Install(ctx, Options{Root: root2, Role: RoleAgent, UserMode: true, UserName: "tina", Runner: ur}); err != nil {
		t.Fatal(err)
	}
	ur2 := newFakeRunner("systemctl")
	if _, err := Uninstall(ctx, Options{Root: root2, Role: RoleAgent, UserMode: true, UserName: "tina", Purge: true, Runner: ur2}); err != nil {
		t.Fatalf("用户级卸载失败：%v", err)
	}
	ucmds := ur2.commands()
	if len(ucmds) != 2 || ucmds[0] != "systemctl --user disable --now "+AgentUnit || ucmds[1] != "systemctl --user daemon-reload" {
		t.Fatalf("用户级卸载命令不符：%v", ucmds)
	}

	// 没有 systemctl 时仍移除单元文件。
	root3 := t.TempDir()
	if _, err := Install(ctx, Options{Root: root3, Role: RoleCollector, UserMode: true, UserName: "tina", Runner: newFakeRunner()}); err != nil {
		t.Fatal(err)
	}
	ur3 := newFakeRunner()
	res3, err := Uninstall(ctx, Options{Root: root3, Role: RoleCollector, UserMode: true, UserName: "tina", Runner: ur3})
	if err != nil {
		t.Fatalf("无 systemctl 卸载失败：%v", err)
	}
	if len(ur3.commands()) != 0 || containsStep(res3, "systemd") {
		t.Errorf("无 systemctl 时不应执行命令：%v", ur3.commands())
	}
	if _, err := os.Stat(DefaultPaths(root3, RoleCollector, true, "tina").UnitPath); !errors.Is(err, os.ErrNotExist) {
		t.Errorf("无 systemctl 时单元文件仍应被移除：%v", err)
	}
}

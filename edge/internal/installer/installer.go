// Package installer 实现边缘端系统级 / 用户级安装：创建专用用户与目录、写入 systemd 单元、
// 处理 ICMP 能力（sysctl → setcap → 降级 TCP）、SELinux 数据目录打标与 firewalld 放行，
// 以及卸载（见 13 号部署手册 §4.2、§4.3、§5、§7）。
//
// 所有系统命令通过 CommandRunner 执行，文件写入以 Options.Root 为根前缀，便于在测试中校验生成的
// 单元内容与命令序列而不触碰真实系统。
package installer

import (
	"context"
	"errors"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"time"
)

// 角色常量。
const (
	RoleCollector = "collector"
	RoleAgent     = "agent"
)

// 默认值（与 13 号部署手册一致）。
const (
	DefaultUser     = "msrm"
	DefaultSiteUser = "msrm"
	BinaryName      = "netops-edge"
	CollectorUnit   = "netops-collector.service"
	AgentUnit       = "netops-agent.service"
)

// CommandRunner 抽象系统命令执行（测试注入假实现）。
type CommandRunner interface {
	// Run 执行命令并返回合并输出；命令不存在或退出码非 0 时返回错误。
	Run(ctx context.Context, name string, args ...string) (string, error)
	// LookPath 判断命令是否存在。
	LookPath(name string) bool
}

// OSCommandRunner 为基于 os/exec 的真实实现。
type OSCommandRunner struct{}

// Run 实现 CommandRunner。
func (OSCommandRunner) Run(ctx context.Context, name string, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, name, args...)
	out, err := cmd.CombinedOutput()
	return strings.TrimSpace(string(out)), err
}

// LookPath 实现 CommandRunner。
func (OSCommandRunner) LookPath(name string) bool {
	_, err := exec.LookPath(name)
	return err == nil
}

// Paths 为安装涉及的路径（均已应用 Root 前缀）。
type Paths struct {
	Root        string
	BinDir      string
	BinPath     string
	EtcDir      string
	ConfigPath  string
	StateDir    string
	UnitDir     string
	UnitPath    string
	SysctlFile  string
	DataOwner   string
}

// Options 为安装参数。
type Options struct {
	// Root 为根目录前缀，默认 "/"（测试传临时目录）。
	Root string
	// Role 为 collector 或 agent。
	Role string
	// UserMode 为 true 时安装为用户级 systemd 单元（无需 root）。
	UserMode bool
	// SiteCode 为站点编码（写入日志与配置提示）。
	SiteCode string
	// UserName 为专用系统用户名（默认 msrm）；用户级安装使用当前用户名。
	UserName string
	// SourceBinary 为待安装的二进制路径；与目标相同或为空时跳过复制。
	SourceBinary string
	// OpenAgentPort 为 true 时（采集器、系统级）用 firewalld 放行 8444/tcp（给本机房 Agent）。
	OpenAgentPort bool
	// Purge 仅供 Uninstall 使用：同时清理状态目录与配置目录。
	Purge bool
	// Runner 为命令执行器；nil 时使用 OSCommandRunner。
	Runner CommandRunner
	// PingMode 为预置的 ICMP 能力检测结果（socket|setcap|none）；为空时按 sysctl → setcap 顺序处理。
	PingMode string
	// SysctlFail / SetcapFail 仅供测试注入：模拟对应路径不可用。
	SysctlFail bool
	SetcapFail bool
	// SELinuxEnforceFile 为 SELinux 启用判定文件（默认 /sys/fs/selinux/enforce）。
	Now func() time.Time
}

// Step 为安装步骤记录。
type Step struct {
	Name   string
	Detail string
}

// Result 为安装结果。
type Result struct {
	Steps       []Step
	Warnings    []string
	Paths       Paths
	UnitContent string
	ICMPMode    string
	Username    string
}

// UnitName 返回角色对应的 systemd 单元文件名。
func UnitName(role string) string {
	if role == RoleAgent {
		return AgentUnit
	}
	return CollectorUnit
}

// DefaultPaths 计算角色对应的安装路径。
func DefaultPaths(root, role string, userMode bool, user string) Paths {
	if strings.TrimSpace(root) == "" {
		root = string(filepath.Separator)
	}
	r := func(p string) string {
		return filepath.Join(root, filepath.FromSlash(strings.TrimPrefix(p, "/")))
	}
	unit := UnitName(role)
	cfg := "config.yaml"
	if role == RoleAgent {
		cfg = "agent.yaml"
	}
	p := Paths{
		Root:       root,
		BinDir:     r("/opt/netops/bin"),
		BinPath:    filepath.Join(r("/opt/netops/bin"), BinaryName),
		EtcDir:     r("/etc/netops-edge"),
		ConfigPath: filepath.Join(r("/etc/netops-edge"), cfg),
		StateDir:   r("/var/lib/netops-edge"),
		UnitDir:    r("/etc/systemd/system"),
		SysctlFile: r("/etc/sysctl.d/90-netops-ping.conf"),
		DataOwner:  user,
	}
	if userMode {
		home := filepath.Join(r("/home"), user)
		p.StateDir = filepath.Join(home, ".local", "state", "netops-edge")
		p.UnitDir = filepath.Join(home, ".config", "systemd", "user")
	} else if runtimeGOOS() == "windows" {
		p.StateDir = filepath.Join(root, "var", "lib", "netops-edge")
	}
	p.UnitPath = filepath.Join(p.UnitDir, unit)
	return p
}

// SystemdUnit 生成 systemd 单元内容。系统级单元与 13 号部署手册 §4.2 一致，
// 并启用 NoNewPrivileges / ProtectSystem=strict / ProtectHome / PrivateTmp 等加固项。
func SystemdUnit(role string, p Paths, userMode bool) string {
	sub := "collector"
	desc := "NetOps Edge Collector"
	cfg := p.ConfigPath
	if role == RoleAgent {
		sub = "agent"
		desc = "NetOps Edge Agent"
	}
	execStart := fmt.Sprintf("%s %s --config %s", p.BinPath, sub, cfg)
	var b strings.Builder
	b.WriteString("[Unit]\n")
	b.WriteString("Description=" + desc + "\n")
	b.WriteString("After=network-online.target\n")
	b.WriteString("Wants=network-online.target\n\n")
	b.WriteString("[Service]\n")
	b.WriteString("Type=simple\n")
	if !userMode {
		b.WriteString("User=" + p.DataOwner + "\n")
		b.WriteString("Group=" + p.DataOwner + "\n")
	}
	b.WriteString("ExecStart=" + execStart + "\n")
	b.WriteString("Restart=always\n")
	b.WriteString("RestartSec=5\n")
	b.WriteString("NoNewPrivileges=true\n")
	if !userMode {
		b.WriteString("ProtectSystem=strict\n")
		b.WriteString("ProtectHome=true\n")
	}
	b.WriteString("PrivateTmp=true\n")
	b.WriteString("ReadWritePaths=" + p.StateDir + "\n")
	b.WriteString("RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX\n")
	b.WriteString("LimitNOFILE=65536\n\n")
	b.WriteString("[Install]\n")
	if userMode {
		b.WriteString("WantedBy=default.target\n")
	} else {
		b.WriteString("WantedBy=multi-user.target\n")
	}
	return b.String()
}

// SysctlPingContent 为启用非特权 ICMP 的 sysctl 配置内容。
const SysctlPingContent = "net.ipv4.ping_group_range = 0 2147483647\n"

// Install 执行安装。
func Install(ctx context.Context, opt Options) (*Result, error) {
	if opt.Role != RoleCollector && opt.Role != RoleAgent {
		return nil, fmt.Errorf("安装角色无效：%q（应为 %s 或 %s）", opt.Role, RoleCollector, RoleAgent)
	}
	runner := opt.Runner
	if runner == nil {
		runner = OSCommandRunner{}
	}
	user := strings.TrimSpace(opt.UserName)
	if user == "" {
		if opt.UserMode {
			if u := os.Getenv("USER"); u != "" {
				user = u
			} else if u := os.Getenv("USERNAME"); u != "" {
				user = u
			} else {
				user = DefaultUser
			}
		} else {
			user = DefaultUser
		}
	}
	p := DefaultPaths(opt.Root, opt.Role, opt.UserMode, user)
	res := &Result{Paths: p, Username: user}
	step := func(name, detail string) { res.Steps = append(res.Steps, Step{Name: name, Detail: detail}) }
	warn := func(format string, args ...any) { res.Warnings = append(res.Warnings, fmt.Sprintf(format, args...)) }

	// 1. 目录
	for _, d := range []struct {
		path string
		mode os.FileMode
	}{{p.BinDir, 0o755}, {p.EtcDir, 0o755}, {p.StateDir, 0o750}} {
		if err := os.MkdirAll(d.path, d.mode); err != nil {
			return res, fmt.Errorf("创建目录失败：%w", err)
		}
	}
	step("directories", fmt.Sprintf("已创建目录 %s、%s、%s", p.BinDir, p.EtcDir, p.StateDir))

	// 2. 专用系统用户（仅系统级）
	if !opt.UserMode {
		if idOut, err := runner.Run(ctx, "id", "-u", user); err == nil && idOut != "" {
			step("user", fmt.Sprintf("系统用户 %s 已存在", user))
		} else if runner.LookPath("useradd") {
			_, uerr := runner.Run(ctx, "useradd", "--system", "--no-create-home", "--home-dir", p.StateDir,
				"--shell", "/sbin/nologin", user)
			if uerr != nil {
				return res, fmt.Errorf("创建系统用户 %s 失败：%w", user, uerr)
			}
			step("user", fmt.Sprintf("已创建系统用户 %s（nologin，无家目录）", user))
		} else {
			warn("未找到 useradd，请手工创建系统用户 %s", user)
		}
	}

	// 3. 安装二进制（先写临时文件再原子替换）
	if src := strings.TrimSpace(opt.SourceBinary); src != "" && !samePath(src, p.BinPath) {
		if err := copyFileAtomic(src, p.BinPath, 0o755); err != nil {
			return res, fmt.Errorf("安装二进制失败：%w", err)
		}
		step("binary", fmt.Sprintf("已安装二进制到 %s", p.BinPath))
	} else {
		step("binary", "二进制已在目标位置或未指定源文件，跳过复制")
	}

	// 4. systemd 单元
	unit := SystemdUnit(opt.Role, p, opt.UserMode)
	if err := writeFileAtomic(p.UnitPath, []byte(unit), 0o644); err != nil {
		return res, fmt.Errorf("写入 systemd 单元失败：%w", err)
	}
	res.UnitContent = unit
	step("systemd-unit", fmt.Sprintf("已写入单元 %s", p.UnitPath))

	// 5. ICMP 能力（仅采集器）
	res.ICMPMode = "none"
	if opt.Role == RoleCollector {
		mode, detail, err := setupICMP(ctx, runner, p, opt)
		if err != nil {
			warn("ICMP 能力处理异常：%v（已按降级 TCP 探测处理）", err)
		}
		res.ICMPMode = mode
		step("icmp", detail)
		if mode == "none" {
			warn("ICMP 不可用：已降级为 TCP 探测，并在采集器能力中上报 icmp=none")
		}
	}

	// 6. SELinux 数据目录打标
	if !opt.UserMode && selinuxActive(p.Root, runner) {
		if runner.LookPath("restorecon") {
			if _, err := runner.Run(ctx, "restorecon", "-R", p.StateDir, p.EtcDir); err != nil {
				warn("SELinux 打标失败（restorecon）：%v；请执行 ausearch -m avc -ts recent 排查", err)
			} else {
				step("selinux", fmt.Sprintf("已对 %s 与 %s 执行 restorecon", p.StateDir, p.EtcDir))
			}
		} else {
			warn("SELinux 处于启用状态但未找到 restorecon，请手工执行 ausearch -m avc -ts recent 排查")
		}
	}

	// 7. firewalld（按需放行 Agent 接入端口 8444）
	if opt.OpenAgentPort && opt.Role == RoleCollector && !opt.UserMode {
		if runner.LookPath("firewall-cmd") {
			if _, err := runner.Run(ctx, "firewall-cmd", "--permanent", "--add-port=8444/tcp"); err != nil {
				warn("firewalld 放行 8444/tcp 失败：%v；请手工执行 firewall-cmd --add-port=8444/tcp", err)
			} else if _, err := runner.Run(ctx, "firewall-cmd", "--reload"); err != nil {
				warn("firewall-cmd --reload 失败：%v", err)
			} else {
				step("firewalld", "已放行 8444/tcp（仅给本机房 Agent）")
			}
		} else {
			warn("未找到 firewall-cmd；如需接收本机房 Agent，请手工放行 8444/tcp")
		}
	}

	// 8. 启用并启动服务
	unitName := UnitName(opt.Role)
	systemctlArgs := func(args ...string) []string {
		if opt.UserMode {
			return append([]string{"--user"}, args...)
		}
		return args
	}
	if runner.LookPath("systemctl") {
		if opt.UserMode {
			_, _ = runner.Run(ctx, "systemctl", systemctlArgs("daemon-reload")...)
		} else {
			if _, err := runner.Run(ctx, "systemctl", "daemon-reload"); err != nil {
				return res, fmt.Errorf("systemctl daemon-reload 失败：%w", err)
			}
		}
		if _, err := runner.Run(ctx, "systemctl", systemctlArgs("enable", "--now", unitName)...); err != nil {
			return res, fmt.Errorf("启用服务 %s 失败：%w", unitName, err)
		}
		step("systemd-enable", fmt.Sprintf("已启用并启动 %s", unitName))
		if opt.UserMode {
			warn("用户级服务需管理员执行一次 loginctl enable-linger %s 才能在注销后继续运行", user)
		}
	} else {
		warn("未找到 systemctl，无法自动启用服务 %s", unitName)
	}
	step("done", fmt.Sprintf("安装完成：role=%s，site=%s", opt.Role, opt.SiteCode))
	return res, nil
}

// setupICMP 按 13 号手册 §2.3 的顺序处理 ICMP 能力：
// ① 写 /etc/sysctl.d/90-netops-ping.conf 并 sysctl -w；② setcap cap_net_raw+ep；③ 都不行则 none。
func setupICMP(ctx context.Context, runner CommandRunner, p Paths, opt Options) (mode, detail string, err error) {
	if opt.PingMode != "" {
		return opt.PingMode, fmt.Sprintf("使用预置 ICMP 能力检测结果：%s", opt.PingMode), nil
	}
	if opt.UserMode {
		// 用户级安装无 root 权限，无法写 sysctl 或 setcap。
		return "none", "用户级安装无法调整 sysctl 或 setcap，将自动降级并在能力中上报", nil
	}
	if !opt.SysctlFail && runner.LookPath("sysctl") {
		werr := writeFileAtomic(p.SysctlFile, []byte(SysctlPingContent), 0o644)
		if werr == nil {
			_, serr := runner.Run(ctx, "sysctl", "-w", "net.ipv4.ping_group_range=0 2147483647")
			if serr == nil {
				return "socket", "已写入 " + p.SysctlFile + " 并启用非特权 ICMP（ping_group_range）", nil
			}
			_ = werr
		}
	}
	if !opt.SetcapFail && runner.LookPath("setcap") {
		if _, serr := runner.Run(ctx, "setcap", "cap_net_raw+ep", p.BinPath); serr == nil {
			return "setcap", "已为 " + p.BinPath + " 设置 cap_net_raw+ep", nil
		}
	}
	return "none", "sysctl 与 setcap 均不可用，降级为 TCP 探测", nil
}

func selinuxActive(root string, runner CommandRunner) bool {
	r := root
	if r == "" {
		r = string(filepath.Separator)
	}
	_, err := os.Stat(filepath.Join(r, "sys", "fs", "selinux"))
	if err == nil {
		return true
	}
	if runtimeGOOS() == "linux" && runner.LookPath("getenforce") {
		out, gerr := runner.Run(context.Background(), "getenforce")
		return gerr == nil && (strings.EqualFold(out, "Enforcing") || strings.EqualFold(out, "Permissive"))
	}
	return false
}

// Uninstall 停止并移除 systemd 单元；默认保留状态目录与配置目录，Purge 为 true 时一并删除。
func Uninstall(ctx context.Context, opt Options) (*Result, error) {
	if opt.Role != RoleCollector && opt.Role != RoleAgent {
		return nil, fmt.Errorf("卸载角色无效：%q", opt.Role)
	}
	runner := opt.Runner
	if runner == nil {
		runner = OSCommandRunner{}
	}
	user := strings.TrimSpace(opt.UserName)
	if user == "" {
		user = DefaultUser
	}
	p := DefaultPaths(opt.Root, opt.Role, opt.UserMode, user)
	res := &Result{Paths: p, Username: user}
	unitName := UnitName(opt.Role)
	if runner.LookPath("systemctl") {
		args := []string{"disable", "--now", unitName}
		if opt.UserMode {
			args = append([]string{"--user"}, args...)
		}
		_, _ = runner.Run(ctx, "systemctl", args...)
		if err := os.Remove(p.UnitPath); err != nil && !errors.Is(err, os.ErrNotExist) {
			return res, fmt.Errorf("删除 systemd 单元失败：%w", err)
		}
		reload := []string{"daemon-reload"}
		if opt.UserMode {
			reload = append([]string{"--user"}, reload...)
		}
		_, _ = runner.Run(ctx, "systemctl", reload...)
		res.Steps = append(res.Steps, Step{Name: "systemd", Detail: "已停止并移除 " + unitName})
	} else if err := os.Remove(p.UnitPath); err != nil && !errors.Is(err, os.ErrNotExist) {
		return res, fmt.Errorf("删除 systemd 单元失败：%w", err)
	}
	if opt.Purge {
		for _, d := range []string{p.StateDir, p.EtcDir} {
			// 仅删除本产品创建的目录；Root 前缀保证不会越界。
			if err := os.RemoveAll(d); err != nil {
				return res, fmt.Errorf("清理目录 %s 失败：%w", d, err)
			}
			res.Steps = append(res.Steps, Step{Name: "purge", Detail: "已清理 " + d})
		}
	} else {
		res.Warnings = append(res.Warnings, fmt.Sprintf("已保留 %s 与 %s（如需清理请加 --purge）", p.StateDir, p.EtcDir))
	}
	return res, nil
}

func writeFileAtomic(path string, data []byte, mode os.FileMode) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".netops-edge-*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(name) }
	if _, err := tmp.Write(data); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(name)
		return err
	}
	_ = os.Chmod(name, mode)
	if err := os.Rename(name, path); err != nil {
		_ = os.Remove(name)
		return err
	}
	return nil
}

func copyFileAtomic(src, dst string, mode os.FileMode) error {
	raw, err := os.ReadFile(src)
	if err != nil {
		return err
	}
	return writeFileAtomic(dst, raw, mode)
}

func samePath(a, b string) bool {
	aa, err1 := filepath.Abs(a)
	bb, err2 := filepath.Abs(b)
	if err1 != nil || err2 != nil {
		return a == b
	}
	return strings.EqualFold(filepath.Clean(aa), filepath.Clean(bb))
}

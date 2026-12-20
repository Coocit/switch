package main

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"os"
	"path/filepath"
	"time"

	"github.com/coocit/switch/edge/internal/config"
	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/upgrade"
)

func runUpgrade(args []string) int {
	fs := flag.NewFlagSet("upgrade", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	from := fs.String("from", "", "新版本二进制路径（也可作为位置参数给出）")
	service := fs.String("service", "netops-collector", "systemd 服务名：netops-collector | netops-agent")
	userMode := fs.Bool("user-mode", false, "用户级服务（systemctl --user）")
	current := fs.String("current", "/opt/netops/bin/netops-edge", "当前二进制路径")
	prevDir := fs.String("prev-dir", "/opt/netops/prev", "上一版本备份目录")
	sums := fs.String("sums", "", "SHA256SUMS 路径（默认取升级包同目录）")
	sig := fs.String("sig", "", "签名文件路径（默认 <升级包>.sig）")
	publicKey := fs.String("public-key", "", "发布公钥 Base64（默认使用内置公钥）")
	healthURL := fs.String("health-url", "", "本机健康端点（可选，如 https://127.0.0.1:8443/internal/v1/ping）")
	healthTokenRef := fs.String("health-token-ref", "", "健康端点站点令牌引用（可选，如 secret://sites/SH-BROKER-01/collector-token）")
	stateDir := fs.String("state-dir", "/var/lib/netops-edge", "状态目录（读取本地策略副本判断交易时段）")
	timeout := fs.Duration("timeout", upgrade.DefaultHealthTimeout, "健康检查最长等待时间")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	pkg := *from
	if pkg == "" && fs.NArg() > 0 {
		pkg = fs.Arg(0)
	}
	if pkg == "" {
		fmt.Fprintln(os.Stderr, "用法：netops-edge upgrade --from <新版本二进制> [--service netops-collector]")
		return 2
	}

	store, err := policy.OpenStore(filepath.Join(*stateDir, "policy.json"), policy.DefaultLocalPolicy(), time.Now)
	if err != nil {
		fmt.Fprintf(os.Stderr, "读取本地策略副本失败：%v\n", err)
		return 1
	}
	healthToken := ""
	if *healthTokenRef != "" {
		// 只使用环境变量 / 文件类引用解析站点令牌，避免把令牌明文写在命令行上。
		resolver := config.NewSecretResolver(nil)
		if v, rerr := resolver.Resolve(*healthTokenRef); rerr == nil {
			healthToken = v
		}
	}
	applier := upgrade.NewApplier(upgrade.Options{
		PackagePath:   pkg,
		CurrentPath:   *current,
		PrevDir:       *prevDir,
		Service:       *service,
		UserMode:      *userMode,
		SumsPath:      *sums,
		SigPath:       *sig,
		PublicKeyB64:  *publicKey,
		HealthURL:     *healthURL,
		HealthToken:   healthToken,
		HealthTimeout: *timeout,
		Slot:          store.Effective,
		Logf: func(format string, args ...any) {
			fmt.Printf("[升级] "+format+"\n", args...)
		},
	})
	res, err := applier.Apply(context.Background())
	if res != nil && res.SHA256 != "" {
		fmt.Printf("[升级] 校验通过：sha256=%s，已备份=%v，已替换=%v，已回滚=%v\n", res.SHA256, res.BackedUp, res.Replaced, res.RolledBack)
	}
	if err != nil {
		if errors.Is(err, upgrade.ErrTradingProtected) {
			fmt.Fprintf(os.Stderr, "拒绝升级：%v\n", err)
			return 3
		}
		fmt.Fprintf(os.Stderr, "升级失败：%v\n", err)
		return 1
	}
	fmt.Println("升级成功。")
	return 0
}

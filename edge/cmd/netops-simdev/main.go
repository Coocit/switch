// netops-simdev：本机模拟网络设备（SNMP v1 / v2c），仅用于联调与冒烟测试，不随生产安装包分发。
//
// 示例：
//
//	netops-simdev -profiles ../platform/platform-core/src/main/resources/profiles \
//	    -count 50 -base-ip 127.0.1.1 -port 16161 -community public \
//	    -control 127.0.0.1:16180 -inventory /tmp/simdev-inventory.json
//
// 控制接口：GET /devices；POST /devices/{名称或地址}/down|up；POST /devices/all/down|up。
package main

import (
	"context"
	"encoding/json"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/signal"
	"strings"
	"syscall"
	"time"

	"github.com/coocit/switch/edge/internal/simdev"
)

func main() {
	os.Exit(run(os.Args[1:]))
}

func run(args []string) int {
	fs := flag.NewFlagSet("netops-simdev", flag.ContinueOnError)
	profilesDir := fs.String("profiles", "", "中心 Profile 目录（platform-core/src/main/resources/profiles）")
	count := fs.Int("count", 50, "模拟设备数量（1–1000）")
	baseIP := fs.String("base-ip", "127.0.1.1", "起始管理地址（逐台加 1）")
	port := fs.Int("port", 16161, "每台设备的 SNMP 监听端口")
	ports := fs.Int("ports", 8, "每台设备的接口数")
	mix := fs.String("mix", strings.Join(simdev.DefaultMix, ","), "Profile 编码轮换顺序（逗号分隔）")
	community := fs.String("community", "public", "SNMP v1/v2c community（仅测试用）")
	control := fs.String("control", "127.0.0.1:16180", "控制接口监听地址；留空不启用")
	inventory := fs.String("inventory", "", "把设备台账导入条目写入该 JSON 文件")
	credentialRef := fs.String("credential-ref", "cred://simdev", "导入条目中的 credentialRef（边缘本地凭据映射键）")
	verbose := fs.Bool("v", false, "输出调试日志")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	level := slog.LevelInfo
	if *verbose {
		level = slog.LevelDebug
	}
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: level}))
	if strings.TrimSpace(*profilesDir) == "" {
		fmt.Fprintln(os.Stderr, "必须通过 -profiles 指定 Profile 目录")
		return 2
	}
	profiles, err := simdev.LoadProfiles(*profilesDir)
	if err != nil {
		fmt.Fprintln(os.Stderr, "加载 Profile 失败：", err)
		return 1
	}
	var mixList []string
	for _, m := range strings.Split(*mix, ",") {
		if m = strings.TrimSpace(m); m != "" {
			mixList = append(mixList, m)
		}
	}
	devices, err := simdev.BuildDevices(profiles, simdev.PlanOptions{
		Count: *count, BaseIP: *baseIP, Port: *port, Ports: *ports, Mix: mixList,
	}, time.Now())
	if err != nil {
		fmt.Fprintln(os.Stderr, "生成模拟设备失败：", err)
		return 1
	}
	sim := simdev.NewSimulator(*community, devices, logger)
	if err := sim.Start(); err != nil {
		fmt.Fprintln(os.Stderr, err)
		return 1
	}
	defer sim.Close()
	if *inventory != "" {
		data, _ := json.MarshalIndent(sim.Inventory(*credentialRef), "", "  ")
		if err := os.WriteFile(*inventory, data, 0o644); err != nil {
			fmt.Fprintln(os.Stderr, "写入设备台账失败：", err)
			return 1
		}
	}
	logger.Info("模拟设备已启动", "count", len(devices), "baseIP", *baseIP, "port", *port, "control", *control)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	if *control != "" {
		if err := sim.ServeControl(ctx, *control); err != nil {
			fmt.Fprintln(os.Stderr, "控制接口启动失败：", err)
			return 1
		}
	} else {
		<-ctx.Done()
	}
	logger.Info("模拟设备已停止")
	return 0
}

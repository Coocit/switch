package main

import (
	"context"
	"flag"
	"fmt"
	"os"

	"github.com/coocit/switch/edge/internal/installer"
)

func runInstall(args []string) int {
	fs := flag.NewFlagSet("install", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	role := fs.String("role", installer.RoleCollector, "安装角色：collector | agent")
	userMode := fs.Bool("user-mode", false, "用户级安装（无需 root，systemd --user）")
	siteCode := fs.String("site-code", "", "站点编码")
	configPath := fs.String("config", "", "配置文件路径（仅用于提示与展示，不修改用户配置）")
	openAgentPort := fs.Bool("open-agent-port", false, "采集器：firewalld 放行 8444/tcp（给本机房 Agent）")
	userName := fs.String("user", "", "专用系统用户名（默认 msrm）")
	root := fs.String("root", "/", "根目录前缀（仅测试/打包用）")
	source := fs.String("binary", "", "待安装的二进制路径（默认取当前可执行文件）")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	src := *source
	if src == "" {
		if exe, err := os.Executable(); err == nil {
			src = exe
		}
	}
	res, err := installer.Install(context.Background(), installer.Options{
		Root:          *root,
		Role:          *role,
		UserMode:      *userMode,
		SiteCode:      *siteCode,
		UserName:      *userName,
		SourceBinary:  src,
		OpenAgentPort: *openAgentPort,
	})
	if res != nil {
		for _, s := range res.Steps {
			fmt.Printf("[步骤] %s：%s\n", s.Name, s.Detail)
		}
		for _, w := range res.Warnings {
			fmt.Printf("[警告] %s\n", w)
		}
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "安装失败：%v\n", err)
		return 1
	}
	if *configPath != "" {
		if _, serr := os.Stat(*configPath); serr != nil {
			fmt.Printf("[提示] 未找到配置文件 %s，请按 13 号部署手册 §4.4 创建后重启服务\n", *configPath)
		}
	}
	fmt.Println("安装完成。")
	return 0
}

func runUninstall(args []string) int {
	fs := flag.NewFlagSet("uninstall", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	role := fs.String("role", installer.RoleCollector, "卸载角色：collector | agent")
	userMode := fs.Bool("user-mode", false, "用户级卸载（systemctl --user）")
	purge := fs.Bool("purge", false, "同时清理 /var/lib/netops-edge 与 /etc/netops-edge")
	userName := fs.String("user", "", "专用系统用户名（默认 msrm）")
	root := fs.String("root", "/", "根目录前缀（仅测试/打包用）")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	res, err := installer.Uninstall(context.Background(), installer.Options{
		Root: *root, Role: *role, UserMode: *userMode, Purge: *purge, UserName: *userName,
	})
	if res != nil {
		for _, s := range res.Steps {
			fmt.Printf("[步骤] %s：%s\n", s.Name, s.Detail)
		}
		for _, w := range res.Warnings {
			fmt.Printf("[提示] %s\n", w)
		}
	}
	if err != nil {
		fmt.Fprintf(os.Stderr, "卸载失败：%v\n", err)
		return 1
	}
	fmt.Println("卸载完成。")
	return 0
}

// netops-edge 是 NetOps 边缘端单文件二进制，包含以下子命令（见 05 LLD §1.2）：
//
//	collector  站点采集器：作业执行（SNMP get/walk/table）、本地队列、心跳与结果上报
//	agent      主机 Agent：主机指标与进程 TopN，只出站连接本机房采集器 8444
//	install    系统级 / 用户级安装（systemd 单元、用户、ICMP 能力、SELinux、firewalld）
//	uninstall  卸载（停止并移除 systemd 单元，默认保留数据目录）
//	upgrade    人工离线升级（SHA-256 + Ed25519 验签、原子替换、健康检查、失败回滚）
//	version    打印版本信息
package main

import (
	"fmt"
	"os"
)

func main() {
	os.Exit(run(os.Args[1:]))
}

func run(args []string) int {
	if len(args) == 0 {
		usage(os.Stderr)
		return 2
	}
	switch args[0] {
	case "collector":
		return runCollector(args[1:])
	case "agent":
		return runAgent(args[1:])
	case "install":
		return runInstall(args[1:])
	case "uninstall":
		return runUninstall(args[1:])
	case "upgrade":
		return runUpgrade(args[1:])
	case "version", "--version", "-v":
		return runVersion(args[1:])
	case "help", "--help", "-h":
		usage(os.Stdout)
		return 0
	default:
		fmt.Fprintf(os.Stderr, "未知子命令：%s\n\n", args[0])
		usage(os.Stderr)
		return 2
	}
}

func usage(w *os.File) {
	fmt.Fprintln(w, "用法：netops-edge <子命令> [参数]")
	fmt.Fprintln(w, "")
	fmt.Fprintln(w, "子命令：")
	fmt.Fprintln(w, "  collector   运行站点采集器（--config /etc/netops-edge/config.yaml）")
	fmt.Fprintln(w, "  agent       运行主机 Agent（--config /etc/netops-edge/agent.yaml）")
	fmt.Fprintln(w, "  install     安装 systemd 服务（--role collector|agent [--user-mode] [--site-code CODE]）")
	fmt.Fprintln(w, "  uninstall   卸载 systemd 服务（--role collector|agent [--user-mode] [--purge]）")
	fmt.Fprintln(w, "  upgrade     人工离线升级（--from <新版本二进制> [--service netops-collector]）")
	fmt.Fprintln(w, "  version     打印版本信息")
}

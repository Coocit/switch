// Package buildinfo 提供边缘二进制的版本与构建信息。
// 发布构建可通过 -ldflags "-X github.com/coocit/switch/edge/internal/buildinfo.Version=..." 覆盖版本号。
package buildinfo

import (
	"fmt"
	"runtime"
)

// Version 为边缘端版本号，默认与仓库根目录 VERSION 文件保持一致。
var Version = "0.1.0-m0.5"

// Commit 为构建时的提交号，由发布流水线通过 ldflags 注入，未注入时为空。
var Commit = ""

// String 返回一行版本描述，例如 "netops-edge 0.1.0-m0.5 (linux/amd64)"。
func String() string {
	s := fmt.Sprintf("netops-edge %s (%s/%s)", Version, runtime.GOOS, runtime.GOARCH)
	if Commit != "" {
		s += " commit=" + Commit
	}
	return s
}

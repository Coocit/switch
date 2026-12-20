package installer

import "runtime"

// runtimeGOOS 抽出为函数便于测试时理解平台差异判断的位置。
func runtimeGOOS() string { return runtime.GOOS }

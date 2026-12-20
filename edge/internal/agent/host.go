// Package agent 实现主机 Agent：基于 gopsutil 的主机指标采集、进程 TopN、采样策略与向采集器 8444 端口的上报
// （见 05 LLD §1.2、13 号部署手册 §5）。交易时段采样周期自动放宽到 120–300 秒并暂停进程 TopN。
package agent

import (
	"context"
	"os"
	"sort"
	"time"

	pscpu "github.com/shirou/gopsutil/v3/cpu"
	"github.com/shirou/gopsutil/v3/disk"
	"github.com/shirou/gopsutil/v3/host"
	"github.com/shirou/gopsutil/v3/load"
	"github.com/shirou/gopsutil/v3/mem"
	psnet "github.com/shirou/gopsutil/v3/net"
	"github.com/shirou/gopsutil/v3/process"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

// Limits 为 Agent 自身资源约束（host.resourceLimit）。
type Limits struct {
	CPUPercent float64
	MemoryMB   int
}

// Usage 为 Agent 进程自身资源占用。
type Usage struct {
	CPUPercent float64
	MemoryMB   float64
}

// Strategy 为一次采样的实际参数。
type Strategy struct {
	IntervalSec   int
	ProcessesTopN int
	Throttled     bool
}

// NextStrategy 计算下一次采样参数：
//   - 先按档位策略：交易时段周期放宽到 [120,300] 秒、进程 TopN 暂停；
//   - 若 Agent 自身资源占用超过上限，则周期翻倍并暂停进程 TopN（Throttled=true）。
func NextStrategy(eff policy.Effective, baseIntervalSec, topN int, usage Usage, limits Limits) Strategy {
	s := Strategy{
		IntervalSec:   eff.AgentIntervalSec(baseIntervalSec),
		ProcessesTopN: eff.ProcessTopN(topN),
	}
	overCPU := limits.CPUPercent > 0 && usage.CPUPercent > limits.CPUPercent
	overMem := limits.MemoryMB > 0 && usage.MemoryMB > float64(limits.MemoryMB)
	if overCPU || overMem {
		s.IntervalSec *= 2
		s.ProcessesTopN = 0
		s.Throttled = true
	}
	return s
}

// Sampler 为主机指标采集器。采集函数可注入，便于单元测试；任一子项失败时该项取零值，不中断整体采样。
type Sampler struct {
	CPUPercent  func(ctx context.Context) (float64, error)
	VirtualMem  func(ctx context.Context) (*mem.VirtualMemoryStat, error)
	LoadAvg     func(ctx context.Context) (*load.AvgStat, error)
	Uptime      func(ctx context.Context) (uint64, error)
	DiskUsage   func(ctx context.Context, path string) (*disk.UsageStat, error)
	NetIO       func(ctx context.Context) (rx, tx uint64, err error)
	Processes   func(ctx context.Context) ([]protocol.ProcessInfo, error)
	DiskPath    string
	SelfUsageFn func() Usage
}

// DefaultSampler 返回基于 gopsutil 的默认实现。
func DefaultSampler() *Sampler {
	return &Sampler{
		CPUPercent: func(ctx context.Context) (float64, error) {
			// 采样 200ms 内的平均 CPU 使用率；Agent 周期为分钟级，开销可忽略。
			vals, err := pscpu.PercentWithContext(ctx, 200*time.Millisecond, false)
			if err != nil || len(vals) == 0 {
				return 0, err
			}
			return vals[0], nil
		},
		VirtualMem: func(ctx context.Context) (*mem.VirtualMemoryStat, error) {
			return mem.VirtualMemoryWithContext(ctx)
		},
		LoadAvg: func(ctx context.Context) (*load.AvgStat, error) {
			return load.AvgWithContext(ctx)
		},
		Uptime: func(ctx context.Context) (uint64, error) {
			return host.UptimeWithContext(ctx)
		},
		DiskUsage: func(ctx context.Context, path string) (*disk.UsageStat, error) {
			return disk.UsageWithContext(ctx, path)
		},
		NetIO: func(ctx context.Context) (uint64, uint64, error) {
			counters, err := psnet.IOCountersWithContext(ctx, false)
			if err != nil {
				return 0, 0, err
			}
			var rx, tx uint64
			for _, c := range counters {
				rx += c.BytesRecv
				tx += c.BytesSent
			}
			return rx, tx, nil
		},
		Processes:   listProcesses,
		DiskPath:    "/",
		SelfUsageFn: SelfUsage,
	}
}

// Collect 采集一次主机指标；topN > 0 时同时返回按 CPU 降序（CPU 相同按内存降序）的前 topN 个进程。
func (s *Sampler) Collect(ctx context.Context, topN int) (protocol.HostMetrics, []protocol.ProcessInfo, error) {
	var hm protocol.HostMetrics
	var firstErr error
	record := func(err error) {
		if err != nil && firstErr == nil {
			firstErr = err
		}
	}
	if s.CPUPercent != nil {
		v, err := s.CPUPercent(ctx)
		record(err)
		hm.CPUPct = round2(v)
	}
	if s.VirtualMem != nil {
		vm, err := s.VirtualMem(ctx)
		record(err)
		if err == nil && vm != nil {
			hm.MemTotalBytes = vm.Total
			hm.MemUsedBytes = vm.Used
			hm.MemPct = round2(vm.UsedPercent)
		}
	}
	if s.LoadAvg != nil {
		la, err := s.LoadAvg(ctx)
		record(err)
		if err == nil && la != nil {
			hm.Load1, hm.Load5, hm.Load15 = round2(la.Load1), round2(la.Load5), round2(la.Load15)
		}
	}
	if s.Uptime != nil {
		up, err := s.Uptime(ctx)
		record(err)
		hm.UptimeSec = up
	}
	if s.DiskUsage != nil {
		path := s.DiskPath
		if path == "" {
			path = "/"
		}
		du, err := s.DiskUsage(ctx, path)
		record(err)
		if err == nil && du != nil {
			hm.DiskTotalBytes = du.Total
			hm.DiskUsedBytes = du.Used
			hm.DiskPct = round2(du.UsedPercent)
		}
	}
	if s.NetIO != nil {
		rx, tx, err := s.NetIO(ctx)
		record(err)
		hm.NetRxBytes, hm.NetTxBytes = rx, tx
	}
	var procs []protocol.ProcessInfo
	if topN > 0 && s.Processes != nil {
		list, err := s.Processes(ctx)
		record(err)
		procs = TopN(list, topN)
	}
	if firstErr != nil && hm == (protocol.HostMetrics{}) && len(procs) == 0 {
		return hm, nil, firstErr
	}
	return hm, procs, nil
}

// TopN 返回按 CPU 使用率降序、内存占用降序排列的前 n 个进程；n <= 0 返回 nil。
func TopN(list []protocol.ProcessInfo, n int) []protocol.ProcessInfo {
	if n <= 0 || len(list) == 0 {
		return nil
	}
	sorted := make([]protocol.ProcessInfo, len(list))
	copy(sorted, list)
	sort.SliceStable(sorted, func(i, j int) bool {
		if sorted[i].CPUPct != sorted[j].CPUPct {
			return sorted[i].CPUPct > sorted[j].CPUPct
		}
		if sorted[i].RSSByte != sorted[j].RSSByte {
			return sorted[i].RSSByte > sorted[j].RSSByte
		}
		return sorted[i].PID < sorted[j].PID
	})
	if n < len(sorted) {
		sorted = sorted[:n]
	}
	return sorted
}

const maxScannedProcesses = 4000

func listProcesses(ctx context.Context) ([]protocol.ProcessInfo, error) {
	procs, err := process.ProcessesWithContext(ctx)
	if err != nil {
		return nil, err
	}
	if len(procs) > maxScannedProcesses {
		procs = procs[:maxScannedProcesses]
	}
	out := make([]protocol.ProcessInfo, 0, len(procs))
	for _, p := range procs {
		if ctx.Err() != nil {
			break
		}
		name, _ := p.NameWithContext(ctx)
		cpuPct, _ := p.CPUPercentWithContext(ctx)
		memPct, _ := p.MemoryPercentWithContext(ctx)
		var rss uint64
		if mi, merr := p.MemoryInfoWithContext(ctx); merr == nil && mi != nil {
			rss = mi.RSS
		}
		out = append(out, protocol.ProcessInfo{
			PID:     p.Pid,
			Name:    name,
			CPUPct:  round2(cpuPct),
			MemPct:  round2(float64(memPct)),
			RSSByte: rss,
		})
	}
	return out, nil
}

// SelfUsage 返回 Agent 进程自身 CPU 与内存占用；采集失败时返回零值（不触发限流）。
func SelfUsage() Usage {
	p, err := process.NewProcess(int32(os.Getpid()))
	if err != nil {
		return Usage{}
	}
	var u Usage
	if v, err := p.CPUPercent(); err == nil {
		u.CPUPercent = v
	}
	if mi, err := p.MemoryInfo(); err == nil && mi != nil {
		u.MemoryMB = float64(mi.RSS) / (1024 * 1024)
	}
	return u
}

func round2(v float64) float64 {
	return float64(int64(v*100+0.5)) / 100
}

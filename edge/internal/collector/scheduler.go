package collector

import (
	"strings"
	"sync"
	"time"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

// SlotProvider 提供某一时刻生效的档位与限额（中心快照或本地策略副本）。
type SlotProvider interface {
	Effective(now time.Time) policy.Effective
}

// SlotProviderFunc 把函数适配为 SlotProvider。
type SlotProviderFunc func(now time.Time) policy.Effective

// Effective 实现 SlotProvider。
func (f SlotProviderFunc) Effective(now time.Time) policy.Effective { return f(now) }

// Plan 为一次调度计划：到期作业及当前档位的并发、间隔约束。
type Plan struct {
	Jobs               []protocol.Job
	MaxConcurrent      int
	MinRequestInterval time.Duration
	Slot               string
}

// Scheduler 按作业周期与本地档位策略决定哪些作业到期。
//
//   - 作业周期受档位策略约束（见 policy.Effective.CollectorInterval）；
//   - 档位切换时清空各作业最近执行时间，使新档位立即生效；
//   - 交易时段（或不允整表的档位）自动剔除 walk / table 操作；剔除后无操作的作业跳过；
//   - 同一设备同一时刻只调度一个作业；正在执行的作业不重复调度。
//
// Scheduler 本身不产生并发：调用方用 Plan → Begin → Complete 驱动执行。
type Scheduler struct {
	mu       sync.Mutex
	policy   SlotProvider
	jobs     []protocol.Job
	lastRun  map[string]time.Time
	running  map[string]bool
	lastSlot string
}

// NewScheduler 创建调度器。
func NewScheduler(provider SlotProvider) *Scheduler {
	return &Scheduler{
		policy:  provider,
		lastRun: make(map[string]time.Time),
		running: make(map[string]bool),
	}
}

// Update 用中心最新下发的作业集合替换本地作业表。同一 jobId 的最近执行时间保留。
func (s *Scheduler) Update(jobs []protocol.Job, now time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	seen := make(map[string]struct{}, len(jobs))
	next := make([]protocol.Job, 0, len(jobs))
	for _, job := range jobs {
		if strings.TrimSpace(job.JobID) == "" || strings.TrimSpace(job.DeviceID) == "" {
			continue
		}
		if _, dup := seen[job.JobID]; dup {
			continue
		}
		seen[job.JobID] = struct{}{}
		next = append(next, job)
	}
	s.jobs = next
	s.syncSlotLocked(now)
}

// JobCount 返回当前作业数。
func (s *Scheduler) JobCount() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	return len(s.jobs)
}

// Plan 返回 now 时刻到期的作业（已按本地档位过滤操作）。
func (s *Scheduler) Plan(now time.Time) Plan {
	eff := s.policy.Effective(now)
	s.mu.Lock()
	defer s.mu.Unlock()
	s.syncSlotLocked(now)
	plan := Plan{
		MaxConcurrent:      eff.MaxConcurrentDevices(),
		MinRequestInterval: eff.MinRequestInterval(),
		Slot:               eff.Slot,
	}
	devices := make(map[string]struct{}, len(s.jobs))
	for _, job := range s.jobs {
		if s.running[job.JobID] {
			continue
		}
		if _, busy := devices[job.DeviceID]; busy {
			continue
		}
		prepared, ok := PrepareJob(job, eff)
		if !ok {
			continue
		}
		interval := time.Duration(eff.CollectorInterval(job.IntervalSec)) * time.Second
		if last, seen := s.lastRun[job.JobID]; seen && now.Sub(last) < interval {
			continue
		}
		plan.Jobs = append(plan.Jobs, prepared)
		devices[job.DeviceID] = struct{}{}
	}
	return plan
}

// Begin 标记作业开始执行；作业已在执行中时返回 false。
func (s *Scheduler) Begin(jobID string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.running[jobID] {
		return false
	}
	s.running[jobID] = true
	return true
}

// Complete 标记作业执行结束，并记录本次执行时刻。
func (s *Scheduler) Complete(jobID string, now time.Time) {
	s.mu.Lock()
	defer s.mu.Unlock()
	delete(s.running, jobID)
	s.lastRun[jobID] = now
}

// LastRun 返回作业最近一次执行时刻。
func (s *Scheduler) LastRun(jobID string) (time.Time, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.lastRun[jobID]
	return t, ok
}

// syncSlotLocked 检测档位切换：切换后清空最近执行时间，让新档位（如进入交易时段降频、
// 离开交易时段恢复全量）在下一个调度周期立即生效。
func (s *Scheduler) syncSlotLocked(now time.Time) {
	slot := s.policy.Effective(now).Slot
	if slot != s.lastSlot {
		s.lastSlot = slot
		s.lastRun = make(map[string]time.Time)
	}
}

// PrepareJob 按当前档位策略准备作业：
// 不允许整表采集时剔除 walk / table 操作；协议不匹配或没有可执行操作时返回 ok=false。
func PrepareJob(job protocol.Job, eff policy.Effective) (protocol.Job, bool) {
	if job.Protocol != "" && job.Protocol != protocol.JobProtocol {
		return protocol.Job{}, false
	}
	allowFullWalk := eff.AllowFullWalk()
	ops := make([]protocol.JobOp, 0, len(job.Ops))
	for _, op := range job.Ops {
		switch strings.ToLower(strings.TrimSpace(op.Op)) {
		case "get":
			ops = append(ops, op)
		case "walk", "table":
			if allowFullWalk {
				ops = append(ops, op)
			}
		default:
			// 未知操作交由执行器产出 PARSE 失败结果，这里原样保留。
			ops = append(ops, op)
		}
	}
	if len(ops) == 0 {
		return protocol.Job{}, false
	}
	out := job
	out.Ops = ops
	if out.Protocol == "" {
		out.Protocol = protocol.JobProtocol
	}
	return out, true
}

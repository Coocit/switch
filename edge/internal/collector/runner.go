package collector

import (
	"context"
	"encoding/json"
	"strconv"
	"sync"
	"sync/atomic"
	"time"

	"github.com/coocit/switch/edge/internal/protocol"
	"github.com/coocit/switch/edge/internal/queue"
)

// Sink 为结果投递目标（运行时为本地磁盘队列 *queue.Queue）。
type Sink interface {
	Push(id string, result []byte) (bool, error)
}

// Runner 把调度器、执行器与本地队列串起来：取到期作业 → 并发执行（受档位并发上限约束）
// → 结果以 result/v0 入本地队列，由上报循环负责送达中心。
type Runner struct {
	Scheduler *Scheduler
	Executor  *Executor
	Sink      Sink
	// DefaultConcurrency 为非交易档位的并发设备数上限；<=0 时取 8。
	DefaultConcurrency int
	// OnResult 在结果入队后回调（用于记录最近采集时间等）。
	OnResult func(at time.Time, res protocol.Result)
	// Logf 为日志输出函数；为 nil 时丢弃。
	Logf func(format string, args ...any)
	// Sleep 为交易时段请求间隔等待的可注入实现（测试用）；为 nil 时使用 time.Sleep。
	Sleep func(ctx context.Context, d time.Duration)
}

// ResultID 生成结果在本地队列中的幂等 ID：同一作业同一采集时刻只保留一条。
func ResultID(res protocol.Result) string {
	return queue.DedupID("result", res.JobID, strconv.FormatInt(res.CollectedAt, 10))
}

// RunOnce 在 now 时刻取一次调度计划，执行全部到期作业并等待完成，返回执行的作业数。
func (r *Runner) RunOnce(ctx context.Context, now time.Time) int {
	if r.Scheduler == nil || r.Executor == nil || r.Sink == nil {
		return 0
	}
	plan := r.Scheduler.Plan(now)
	if len(plan.Jobs) == 0 {
		return 0
	}
	limit := plan.MaxConcurrent
	if limit <= 0 {
		limit = r.DefaultConcurrency
		if limit <= 0 {
			limit = 8
		}
	}
	if limit > len(plan.Jobs) {
		limit = len(plan.Jobs)
	}
	sem := make(chan struct{}, limit)
	var wg sync.WaitGroup
	var gate sync.Mutex
	var lastDispatch time.Time
	var executed int64
	for _, job := range plan.Jobs {
		if !r.Scheduler.Begin(job.JobID) {
			continue
		}
		// 交易时段每请求最小间隔：串行控制作业发起节奏，执行本身仍可并发。
		if plan.MinRequestInterval > 0 {
			gate.Lock()
			if !lastDispatch.IsZero() {
				if wait := plan.MinRequestInterval - now.Sub(lastDispatch); wait > 0 {
					r.sleep(ctx, wait)
				}
			}
			lastDispatch = now
			gate.Unlock()
		}
		wg.Add(1)
		go func(job protocol.Job) {
			defer wg.Done()
			sem <- struct{}{}
			defer func() { <-sem }()
			res := r.Executor.Execute(ctx, job)
			r.deliver(ctx, job, res)
			r.Scheduler.Complete(job.JobID, now)
			atomic.AddInt64(&executed, 1)
		}(job)
	}
	wg.Wait()
	return int(atomic.LoadInt64(&executed))
}

func (r *Runner) deliver(ctx context.Context, job protocol.Job, res protocol.Result) {
	raw, err := json.Marshal(res)
	if err != nil {
		r.logf("结果序列化失败：jobId=%s，原因=%v", job.JobID, err)
		return
	}
	if _, err := r.Sink.Push(ResultID(res), raw); err != nil {
		r.logf("结果入本地队列失败：jobId=%s，原因=%v", job.JobID, err)
		return
	}
	if r.OnResult != nil {
		r.OnResult(time.Now(), res)
	}
	_ = ctx
}

func (r *Runner) sleep(ctx context.Context, d time.Duration) {
	if r.Sleep != nil {
		r.Sleep(ctx, d)
		return
	}
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
	case <-t.C:
	}
}

func (r *Runner) logf(format string, args ...any) {
	if r.Logf != nil {
		r.Logf(format, args...)
	}
}

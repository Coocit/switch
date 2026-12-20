package agent

import (
	"context"
	"errors"
	"runtime"
	"time"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

// SlotProvider 提供当前生效档位（中心快照或本地策略副本）。
type SlotProvider interface {
	Effective(now time.Time) policy.Effective
}

// Runtime 驱动 Agent 的一次采样与上报（注册、按档位调整采样参数、mTLS 上报、401 时用注册令牌重新注册）。
type Runtime struct {
	Reporter        *Reporter
	Sampler         *Sampler
	Policy          SlotProvider
	EnrollToken     string
	SiteCode        string
	Hostname        string
	Version         string
	BaseIntervalSec int
	TopN            int
	Limits          Limits
	Now             func() time.Time
	Logf            func(format string, args ...any)
	// OnRegistered 在（重新）注册成功后回调，用于持久化身份。
	OnRegistered func(resp protocol.AgentRegisterResponse)
}

// Tick 执行一次采样并上报，返回下一次采样间隔（秒）。上报失败时返回错误，由调用方按间隔重试。
func (r *Runtime) Tick(ctx context.Context) (int, error) {
	if r.Reporter == nil || r.Sampler == nil {
		return 60, errors.New("Agent 运行时未配置")
	}
	now := r.now()
	eff := policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
	if r.Policy != nil {
		eff = r.Policy.Effective(now)
	}
	usage := Usage{}
	if r.Sampler.SelfUsageFn != nil {
		usage = r.Sampler.SelfUsageFn()
	}
	strat := NextStrategy(eff, r.BaseIntervalSec, r.TopN, usage, r.Limits)

	hm, procs, err := r.Sampler.Collect(ctx, strat.ProcessesTopN)
	if err != nil {
		return strat.IntervalSec, err
	}
	agentID, _ := r.Reporter.Identity()
	report := protocol.MetricsReport{
		Protocol:    "metrics/v0",
		AgentID:     agentID,
		SiteCode:    r.SiteCode,
		Hostname:    r.Hostname,
		Version:     r.Version,
		Slot:        eff.Slot,
		CollectedAt: now.UnixMilli(),
		Host:        &hm,
		Processes:   procs,
	}
	_, err = r.Reporter.PostMetrics(ctx, []protocol.MetricsReport{report})
	if err != nil && IsUnauthorized(err) && r.EnrollToken != "" {
		if rerr := r.register(ctx); rerr != nil {
			return strat.IntervalSec, rerr
		}
		agentID, _ = r.Reporter.Identity()
		report.AgentID = agentID
		_, err = r.Reporter.PostMetrics(ctx, []protocol.MetricsReport{report})
	}
	return strat.IntervalSec, err
}

// register 使用一次性注册令牌向采集器 8444 端口注册（role=agent）。
func (r *Runtime) register(ctx context.Context) error {
	resp, err := r.Reporter.Register(ctx, protocol.RegisterRequest{
		SiteCode:     r.SiteCode,
		EnrollToken:  r.EnrollToken,
		Role:         protocol.RoleAgent,
		Name:         r.Hostname,
		Version:      r.Version,
		Arch:         runtime.GOARCH,
		Capabilities: protocol.Capabilities{ICMP: "none"},
	})
	if err != nil {
		return err
	}
	if resp.AgentID == "" || resp.AgentToken == "" {
		return errors.New("采集器注册响应缺少 agentId 或 agentToken")
	}
	r.Reporter.SetIdentity(resp.AgentID, resp.AgentToken)
	if r.OnRegistered != nil {
		r.OnRegistered(resp)
	}
	return nil
}

// Register 使用一次性注册令牌首次注册并向采集器换取 Agent 长期令牌。
func (r *Runtime) Register(ctx context.Context) error {
	return r.register(ctx)
}

// IsUnauthorized 判断错误是否为认证失败（HTTP 401）。
func IsUnauthorized(err error) bool {
	var ae *APIError
	return errors.As(err, &ae) && ae.StatusCode == 401
}

func (r *Runtime) now() time.Time {
	if r.Now != nil {
		return r.Now()
	}
	return time.Now()
}

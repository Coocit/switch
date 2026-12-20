package main

import (
	"context"
	"errors"
	"flag"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"syscall"
	"time"

	"github.com/coocit/switch/edge/internal/agent"
	"github.com/coocit/switch/edge/internal/buildinfo"
	"github.com/coocit/switch/edge/internal/config"
	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
)

const (
	identityFile = "agent-identity.json"
	agentRetry   = 10 * time.Second
)

func runAgent(args []string) int {
	fs := flag.NewFlagSet("agent", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	configPath := fs.String("config", "/etc/netops-edge/agent.yaml", "配置文件路径")
	stateDir := fs.String("state-dir", "", "状态目录（默认取配置 stateDir）")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	logger := log.New(os.Stderr, "", log.LstdFlags)
	logf := func(format string, a ...any) { logger.Printf(format, a...) }

	cfg, err := config.LoadAgent(*configPath)
	if err != nil {
		logf("加载配置失败：%v", err)
		return 1
	}
	sd := *stateDir
	if sd == "" {
		sd = cfg.StateDir
	}
	resolver := config.NewSecretResolver(cfg.Secrets)
	store, err := policy.OpenStore(filepath.Join(sd, "policy.json"), cfg.Policy, time.Now)
	if err != nil {
		logf("打开策略副本失败：%v", err)
		return 1
	}
	identPath := filepath.Join(sd, identityFile)
	ident, found, ierr := agent.LoadIdentity(identPath)
	if ierr != nil {
		logf("读取 Agent 身份失败（将重新注册）：%v", ierr)
	}
	reporter, err := agent.NewReporter(agent.ReporterOptions{
		URL:        cfg.Collector.URL,
		CAFile:     cfg.Collector.TLS.CAFile,
		CertFile:   cfg.Collector.TLS.CertFile,
		KeyFile:    cfg.Collector.TLS.KeyFile,
		AgentID:    ident.AgentID,
		AgentToken: ident.AgentToken,
	})
	if err != nil {
		logf("初始化上报客户端失败：%v", err)
		return 1
	}
	hostname, _ := os.Hostname()
	enrollToken := ""
	if ref := cfg.Collector.EnrollRef(); ref != "" {
		if v, rerr := resolver.Resolve(ref); rerr == nil {
			enrollToken = v
		} else {
			logf("Agent 注册令牌引用无法解析（%s）：%v", ref, rerr)
		}
	}
	rt := &agent.Runtime{
		Reporter:        reporter,
		Sampler:         agent.DefaultSampler(),
		Policy:          store,
		EnrollToken:     enrollToken,
		SiteCode:        cfg.Site.Code,
		Hostname:        hostname,
		Version:         buildinfo.Version,
		BaseIntervalSec: cfg.AgentIntervalOr(),
		TopN:            cfg.Host.ProcessesTopN,
		Limits:          agent.Limits{CPUPercent: cfg.Host.ResourceLimit.CPUPercent, MemoryMB: cfg.Host.ResourceLimit.MemoryMB},
		OnRegistered: func(resp protocol.AgentRegisterResponse) {
			id := agent.Identity{AgentID: resp.AgentID, AgentToken: resp.AgentToken, SiteCode: cfg.Site.Code, CollectorURL: cfg.Collector.URL}
			if err := agent.SaveIdentity(identPath, id); err != nil {
				logf("保存 Agent 身份失败：%v", err)
			}
		},
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	logf("Agent 启动：site=%s，collector=%s，version=%s，hostname=%s", cfg.Site.Code, cfg.Collector.URL, buildinfo.Version, hostname)

	// 未注册：先注册（Agent 无监听端口，只出站连接采集器 8444）。
	for !found {
		if ctx.Err() != nil {
			return 0
		}
		if err := rt.Register(ctx); err != nil {
			logf("向采集器注册失败：%v；%s 后重试", err, agentRetry)
			if !sleepCtx(ctx, agentRetry) {
				return 0
			}
			continue
		}
		found = true
		logf("Agent 注册成功（agentId=%s）", ident.AgentID)
	}
	for {
		interval, err := rt.Tick(ctx)
		if err != nil {
			if ctx.Err() != nil || errors.Is(err, context.Canceled) {
				return 0
			}
			logf("主机指标采样上报失败：%v", err)
		}
		if interval <= 0 {
			interval = 60
		}
		if !sleepCtx(ctx, time.Duration(interval)*time.Second) {
			logf("Agent 已停止")
			return 0
		}
	}
}

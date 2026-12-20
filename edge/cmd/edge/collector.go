package main

import (
	"context"
	"crypto/tls"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	edgeagent "github.com/coocit/switch/edge/internal/agent"
	"github.com/coocit/switch/edge/internal/buildinfo"
	"github.com/coocit/switch/edge/internal/client"
	"github.com/coocit/switch/edge/internal/collector"
	"github.com/coocit/switch/edge/internal/config"
	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
	"github.com/coocit/switch/edge/internal/queue"
)

const (
	// maxBatchBytes 为单批结果上报的体积上限（gzip 前），避免单次请求过大。
	maxBatchBytes   = 4 << 20
	runnerTick      = time.Second
	registerRetry   = 10 * time.Second
	heartbeatRetry  = 5 * time.Second
	queueFileName   = "queue"
	policyFileName  = "policy.json"
	credentialsFile = "credentials.json"
	agentsStateFile = "agents.json"
)

// snmpFactory 为 SNMP 会话工厂（包级变量便于测试注入假实现；生产使用 gosnmp）。
var snmpFactory = func() collector.SNMPFactory { return collector.GoSNMPFactory{} }

// collectorCredentials 为采集器注册后保存的长期身份（文件权限 0600；令牌不写日志）。
type collectorCredentials struct {
	SiteID         string `json:"siteId"`
	CollectorID    string `json:"collectorId"`
	CollectorToken string `json:"collectorToken"`
	CenterURL      string `json:"centerUrl,omitempty"`
}

type collectorRuntime struct {
	cfg       *config.Config
	stateDir  string
	version   string
	store     *policy.Store
	queue     *queue.Queue
	scheduler *collector.Scheduler
	runner    *collector.Runner
	logf      func(format string, args ...any)
	client    *client.Client

	heartbeatSec  atomic.Int64
	lastCollected atomic.Int64
	uploadNow     chan struct{}

	credsMu sync.RWMutex
	creds   collectorCredentials
}

func runCollector(args []string) int {
	fs := flag.NewFlagSet("collector", flag.ContinueOnError)
	fs.SetOutput(os.Stderr)
	configPath := fs.String("config", "/etc/netops-edge/config.yaml", "配置文件路径")
	stateDir := fs.String("state-dir", "", "状态目录（默认取配置 collector.stateDir）")
	if err := fs.Parse(args); err != nil {
		return 2
	}
	logger := log.New(os.Stderr, "", log.LstdFlags)
	logf := func(format string, a ...any) { logger.Printf(format, a...) }

	cfg, err := config.Load(*configPath)
	if err != nil {
		logf("加载配置失败：%v", err)
		return 1
	}
	sd := *stateDir
	if sd == "" {
		sd = cfg.Collector.StateDir
	}
	icmpCap := collector.DetectICMP()
	if icmpCap.Mode == collector.ICMPModeNone {
		logf("警告：ICMP 不可用（无 ping_group_range 且无 CAP_NET_RAW），已降级为 TCP 探测，并在能力中上报 icmp=none")
	}
	rt, err := newCollectorRuntime(cfg, sd, icmpCap, logf)
	if err != nil {
		logf("初始化采集器失败：%v", err)
		return 1
	}
	defer rt.close()

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()
	logf("采集器启动：site=%s，accessMode=%s，version=%s，icmp=%s，stateDir=%s", cfg.Site.Code, cfg.Site.AccessMode, rt.version, icmpCap.Mode, sd)

	switch cfg.Site.AccessMode {
	case config.AccessModeSSHTunnel:
		err = rt.runTunnel(ctx)
	default:
		err = rt.runDirect(ctx)
	}
	if err != nil && !errors.Is(err, context.Canceled) {
		logf("采集器异常退出：%v", err)
		return 1
	}
	logf("采集器已停止")
	return 0
}

func newCollectorRuntime(cfg *config.Config, stateDir string, icmpCap collector.ICMPCapability, logf func(string, ...any)) (*collectorRuntime, error) {
	now := time.Now
	store, err := policy.OpenStore(filepath.Join(stateDir, policyFileName), cfg.Policy, now)
	if err != nil {
		return nil, err
	}
	q, err := queue.Open(queue.Options{
		Dir:      filepath.Join(stateDir, queueFileName),
		MaxBytes: cfg.Collector.Queue.MaxBytes,
		MaxAge:   time.Duration(cfg.Collector.Queue.MaxAgeHours) * time.Hour,
		Now:      now,
	})
	if err != nil {
		return nil, err
	}
	resolver := config.NewSecretResolver(cfg.Secrets)
	creds, err := cfg.SNMPCredentials(resolver)
	if err != nil {
		_ = q.Close()
		return nil, err
	}
	_ = icmpCap // ICMP 能力已用于注册上报与启动日志；探测实现见 collector.Prober
	rt := &collectorRuntime{
		cfg:       cfg,
		stateDir:  stateDir,
		version:   buildinfo.Version,
		store:     store,
		queue:     q,
		logf:      logf,
		uploadNow: make(chan struct{}, 1),
	}
	rt.heartbeatSec.Store(int64(cfg.Collector.HeartbeatSec))
	rt.scheduler = collector.NewScheduler(store)
	exec := &collector.Executor{Factory: snmpFactory(), Creds: creds, Now: now}
	rt.runner = &collector.Runner{
		Scheduler:          rt.scheduler,
		Executor:           exec,
		Sink:               q,
		DefaultConcurrency: 8,
		OnResult: func(at time.Time, res protocol.Result) {
			rt.lastCollected.Store(res.CollectedAt)
		},
		Logf: logf,
	}
	return rt, nil
}

func (rt *collectorRuntime) close() {
	if rt.queue != nil {
		_ = rt.queue.Close()
	}
}

func (rt *collectorRuntime) credentialsPath() string {
	return filepath.Join(rt.stateDir, credentialsFile)
}

func (rt *collectorRuntime) setCreds(c collectorCredentials) {
	rt.credsMu.Lock()
	defer rt.credsMu.Unlock()
	rt.creds = c
}

func (rt *collectorRuntime) getCreds() collectorCredentials {
	rt.credsMu.RLock()
	defer rt.credsMu.RUnlock()
	return rt.creds
}

func (rt *collectorRuntime) queueInfo() protocol.QueueInfo {
	st := rt.queue.Stats()
	return protocol.QueueInfo{Count: st.Count, Bytes: st.Bytes}
}

// runRunnerLoop 每秒驱动一次调度器：到期作业按档位约束执行并写入本地队列。
func (rt *collectorRuntime) runRunnerLoop(ctx context.Context) {
	t := time.NewTicker(runnerTick)
	defer t.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case now := <-t.C:
			rt.runner.RunOnce(ctx, now)
		}
	}
}

// ---- direct 站点：出站 HTTPS 注册、心跳与结果上报 ----

func (rt *collectorRuntime) runDirect(ctx context.Context) error {
	cfg := rt.cfg
	resolver := config.NewSecretResolver(cfg.Secrets)
	creds, found, lerr := loadCollectorCredentials(rt.credentialsPath())
	if lerr != nil {
		rt.logf("读取采集器身份文件失败（将尝试重新注册）：%v", lerr)
	}
	if found {
		rt.setCreds(creds)
	}
	c, err := client.New(client.Options{
		BaseURL:        cfg.Center.URL,
		CAFile:         cfg.Center.TLS.CAFile,
		CertFile:       cfg.Center.TLS.CertFile,
		KeyFile:        cfg.Center.TLS.KeyFile,
		CollectorID:    creds.CollectorID,
		CollectorToken: creds.CollectorToken,
		UserAgent:      "netops-edge/" + rt.version,
	})
	if err != nil {
		return err
	}
	rt.client = c
	if !found {
		if err := rt.registerWithRetry(ctx, resolver, c); err != nil {
			return err
		}
	}
	if rt.getCreds().CollectorID == "" {
		// 身份文件存在但内容不完整：按未注册处理。
		if err := rt.registerWithRetry(ctx, resolver, c); err != nil {
			return err
		}
	}
	go rt.runRunnerLoop(ctx)
	go rt.runUploadLoop(ctx)

	interval := time.Duration(rt.heartbeatSec.Load()) * time.Second
	if interval <= 0 {
		interval = time.Duration(config.DefaultHeartbeatDirectSec) * time.Second
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		rt.heartbeatOnce(ctx, c)
		select {
		case <-ctx.Done():
			return nil
		case <-ticker.C:
		}
	}
}

// registerWithRetry 使用一次性注册令牌向中心注册，直到成功或 ctx 取消。
func (rt *collectorRuntime) registerWithRetry(ctx context.Context, resolver config.SecretResolver, c *client.Client) error {
	cfg := rt.cfg
	ref := cfg.Center.EnrollRef()
	for {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		token, err := resolver.Resolve(ref)
		if err != nil {
			rt.logf("注册令牌引用无法解析（%s）：%v；%s 后重试", ref, err, registerRetry)
			if !sleepCtx(ctx, registerRetry) {
				return ctx.Err()
			}
			continue
		}
		resp, err := c.Register(ctx, protocol.RegisterRequest{
			SiteCode:     cfg.Site.Code,
			EnrollToken:  token,
			Role:         protocol.RoleCollector,
			Name:         cfg.Collector.Name,
			Version:      rt.version,
			Arch:         runtime.GOARCH,
			Capabilities: protocol.Capabilities{ICMP: collector.DetectICMP().Mode, Syslog: false, Trap: false},
		})
		if err != nil {
			rt.logf("向中心注册失败：%v；%s 后重试", err, registerRetry)
			if !sleepCtx(ctx, registerRetry) {
				return ctx.Err()
			}
			continue
		}
		if resp.CollectorID == "" || resp.CollectorToken == "" {
			rt.logf("中心注册响应缺少 collectorId 或 collectorToken；%s 后重试", registerRetry)
			if !sleepCtx(ctx, registerRetry) {
				return ctx.Err()
			}
			continue
		}
		creds := collectorCredentials{SiteID: resp.SiteID, CollectorID: resp.CollectorID, CollectorToken: resp.CollectorToken, CenterURL: cfg.Center.URL}
		if err := saveCollectorCredentials(rt.credentialsPath(), creds); err != nil {
			rt.logf("保存采集器身份文件失败：%v", err)
		}
		rt.setCreds(creds)
		c.SetCredentials(resp.CollectorID, resp.CollectorToken)
		if resp.HeartbeatIntervalSec > 0 {
			rt.heartbeatSec.Store(int64(resp.HeartbeatIntervalSec))
		}
		rt.logf("采集器注册成功：siteId=%s，collectorId=%s", resp.SiteID, resp.CollectorID)
		return nil
	}
}

func (rt *collectorRuntime) heartbeatOnce(ctx context.Context, c *client.Client) {
	now := time.Now()
	creds := rt.getCreds()
	req := protocol.HeartbeatRequest{
		CollectorID:     creds.CollectorID,
		SiteID:          creds.SiteID,
		Version:         rt.version,
		Slot:            rt.store.Effective(now).Slot,
		Queue:           rt.queueInfo(),
		LastCollectedAt: rt.lastCollected.Load(),
		ClientTimeMs:    now.UnixMilli(),
	}
	resp, err := c.Heartbeat(ctx, req)
	if err != nil {
		if client.IsUnauthorized(err) {
			rt.logf("心跳被拒绝：采集器令牌无效或已吊销（%v）", err)
		} else {
			rt.logf("心跳失败（继续按本地策略副本采集并排队）：%v", err)
		}
		return
	}
	if err := rt.store.Snapshot(resp.PolicyVersion, resp.Policy, now); err != nil {
		rt.logf("保存策略副本失败：%v", err)
	}
	rt.scheduler.Update(resp.Jobs, now)
	select {
	case rt.uploadNow <- struct{}{}:
	default:
	}
}

func (rt *collectorRuntime) runUploadLoop(ctx context.Context) {
	interval := time.Duration(rt.cfg.Collector.UploadSec) * time.Second
	if interval <= 0 {
		interval = time.Duration(config.DefaultUploadSec) * time.Second
	}
	ticker := time.NewTicker(interval)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-rt.uploadNow:
		case <-ticker.C:
			// 定期执行一次淘汰，保证长时间无新结果时过期数据也会被清理。
			if err := rt.queue.Enforce(); err != nil {
				rt.logf("本地队列淘汰失败：%v", err)
			}
		}
		if ctx.Err() != nil {
			return
		}
		rt.uploadOnce(ctx)
	}
}

// uploadOnce 从本地队列取一批结果上报中心；成功后出队，失败则保留待续传。
func (rt *collectorRuntime) uploadOnce(ctx context.Context) {
	if rt.client == nil {
		return
	}
	items := rt.queue.Pending(rt.cfg.Collector.BatchMaxResults, maxBatchBytes)
	if len(items) == 0 {
		return
	}
	results, sentIDs, corruptIDs := decodeQueueItems(items)
	if len(corruptIDs) > 0 {
		rt.logf("本地队列中有 %d 条无法解析的记录，已丢弃", len(corruptIDs))
		_ = rt.queue.Ack(corruptIDs)
	}
	if len(results) == 0 {
		return
	}
	resp, err := rt.client.Results(ctx, results)
	if err != nil {
		rt.logf("结果上报失败（已保留在本地队列，当前积压 %d 条）：%v", rt.queue.Stats().Count, err)
		return
	}
	if err := rt.queue.Ack(sentIDs); err != nil {
		rt.logf("确认本地队列失败：%v", err)
	}
	if resp.Rejected > 0 {
		rt.logf("中心拒绝了 %d 条结果（accepted=%d，duplicate=%d）", resp.Rejected, resp.Accepted, resp.Duplicate)
	}
}

// ---- ssh_tunnel 站点：只监听回环，中心经 SSH -L 拨入 ----

func (rt *collectorRuntime) runTunnel(ctx context.Context) error {
	cfg := rt.cfg
	resolver := config.NewSecretResolver(cfg.Secrets)
	siteToken, err := resolver.Resolve(cfg.Collector.SiteTokenRef)
	if err != nil {
		return fmt.Errorf("站点令牌解析失败：%w", err)
	}
	tlsCfg, err := tunnelTLSConfig(cfg.Center.TLS)
	if err != nil {
		return err
	}
	if creds, found, lerr := loadCollectorCredentials(rt.credentialsPath()); lerr == nil && found {
		rt.setCreds(creds)
	}
	srv := &client.TunnelServer{
		SiteToken: siteToken,
		Handler:   &tunnelHandler{rt: rt},
		Version:   rt.version,
	}
	go rt.runRunnerLoop(ctx)
	rt.startAgentIngest(ctx, resolver)

	rt.logf("隧道模式采集器已启动：回环端点 %s（TLS + 站点令牌），等待中心经隧道拨入", cfg.Collector.Loopback)
	errCh := make(chan error, 1)
	go func() { errCh <- srv.ListenAndServe(ctx, cfg.Collector.Loopback, tlsCfg) }()
	select {
	case <-ctx.Done():
		if e := <-errCh; e != nil {
			return e
		}
		return nil
	case err := <-errCh:
		return err
	}
}

// tunnelHandler 处理中心经隧道下发的心跳 / 同步请求。
type tunnelHandler struct{ rt *collectorRuntime }

func (h *tunnelHandler) Ping(now time.Time) protocol.PingResponse {
	return protocol.PingResponse{ServerTime: now.UnixMilli(), Version: h.rt.version}
}

func (h *tunnelHandler) Sync(req protocol.TunnelSyncRequest, now time.Time) protocol.TunnelSyncResponse {
	rt := h.rt
	if req.Policy != nil {
		if err := rt.store.Snapshot(req.PolicyVersion, *req.Policy, now); err != nil {
			rt.logf("保存策略副本失败：%v", err)
		}
	}
	rt.scheduler.Update(req.Jobs, now)
	// 结果随应答带回中心：按 collectedAt 幂等，送达即出队；重复送达由中心去重。
	items := rt.queue.Pending(rt.cfg.Collector.BatchMaxResults, maxBatchBytes)
	results, sentIDs, corruptIDs := decodeQueueItems(items)
	if len(corruptIDs) > 0 {
		_ = rt.queue.Ack(corruptIDs)
	}
	if len(sentIDs) > 0 {
		if err := rt.queue.Ack(sentIDs); err != nil {
			rt.logf("确认本地队列失败：%v", err)
		}
	}
	for _, res := range results {
		if res.CollectedAt > rt.lastCollected.Load() {
			rt.lastCollected.Store(res.CollectedAt)
		}
	}
	eff := rt.store.Effective(now)
	creds := rt.getCreds()
	st := rt.queue.Stats()
	return protocol.TunnelSyncResponse{
		ServerTime:      now.UnixMilli(),
		CollectorID:     creds.CollectorID,
		SiteID:          creds.SiteID,
		Version:         rt.version,
		Slot:            eff.Slot,
		Queue:           protocol.QueueInfo{Count: st.Count, Bytes: st.Bytes},
		LastCollectedAt: rt.lastCollected.Load(),
		Results:         results,
		HasMore:         st.Count > 0,
	}
}

// startAgentIngest 在 collector.agentListen（8444）上启动 Agent 接入服务（mTLS + 注册令牌）。
// 未配置 Agent 令牌或证书时跳过并记录日志，不影响采集器主体。
func (rt *collectorRuntime) startAgentIngest(ctx context.Context, resolver config.SecretResolver) {
	cfg := rt.cfg
	if cfg.Collector.AgentListen == "" || cfg.Collector.AgentTokenRef == "" {
		return
	}
	token, err := resolver.Resolve(cfg.Collector.AgentTokenRef)
	if err != nil {
		rt.logf("Agent 接入未启动：注册令牌引用无法解析（%s）：%v", cfg.Collector.AgentTokenRef, err)
		return
	}
	tlsCfg, err := edgeagent.IngestTLSConfig(cfg.Center.TLS.CAFile, cfg.Center.TLS.CertFile, cfg.Center.TLS.KeyFile)
	if err != nil {
		rt.logf("Agent 接入未启动：%v", err)
		return
	}
	ing, err := edgeagent.NewIngest(edgeagent.IngestOptions{
		SiteCode:    cfg.Site.Code,
		EnrollToken: token,
		Version:     rt.version,
		Logf:        rt.logf,
		StatePath:   filepath.Join(rt.stateDir, agentsStateFile),
	})
	if err != nil {
		rt.logf("Agent 接入未启动：%v", err)
		return
	}
	srv := &http.Server{
		Addr:              cfg.Collector.AgentListen,
		Handler:           ing.Handler(),
		TLSConfig:         tlsCfg,
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		WriteTimeout:      30 * time.Second,
	}
	go func() {
		<-ctx.Done()
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
	}()
	go func() {
		if err := srv.ListenAndServeTLS("", ""); err != nil && !errors.Is(err, http.ErrServerClosed) {
			rt.logf("Agent 接入服务异常退出：%v", err)
		}
	}()
	rt.logf("Agent 接入服务已启动：%s（mTLS + 注册令牌）", cfg.Collector.AgentListen)
}

func tunnelTLSConfig(t config.TLSConfig) (*tls.Config, error) {
	if t.CertFile == "" || t.KeyFile == "" {
		return nil, errors.New("ssh_tunnel 模式需配置 center.tls.certFile 与 center.tls.keyFile 作为回环服务端证书")
	}
	cert, err := tls.LoadX509KeyPair(t.CertFile, t.KeyFile)
	if err != nil {
		return nil, fmt.Errorf("加载回环服务端证书失败：%w", err)
	}
	return &tls.Config{MinVersion: tls.VersionTLS12, Certificates: []tls.Certificate{cert}}, nil
}

// decodeQueueItems 把队列条目解码为 result/v0；无法解析的记录归入 corruptIDs，其余归入 sentIDs。
func decodeQueueItems(items []queue.Item) (results []protocol.Result, sentIDs, corruptIDs []string) {
	for _, it := range items {
		var res protocol.Result
		if err := json.Unmarshal(it.Result, &res); err != nil || res.JobID == "" {
			corruptIDs = append(corruptIDs, it.ID)
			continue
		}
		results = append(results, res)
		sentIDs = append(sentIDs, it.ID)
	}
	return results, sentIDs, corruptIDs
}

func sleepCtx(ctx context.Context, d time.Duration) bool {
	t := time.NewTimer(d)
	defer t.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-t.C:
		return true
	}
}

func loadCollectorCredentials(path string) (collectorCredentials, bool, error) {
	raw, err := os.ReadFile(path)
	if errors.Is(err, os.ErrNotExist) {
		return collectorCredentials{}, false, nil
	}
	if err != nil {
		return collectorCredentials{}, false, err
	}
	var c collectorCredentials
	if err := json.Unmarshal(raw, &c); err != nil {
		return collectorCredentials{}, false, err
	}
	if c.CollectorID == "" || c.CollectorToken == "" {
		return collectorCredentials{}, false, nil
	}
	return c, true, nil
}

func saveCollectorCredentials(path string, c collectorCredentials) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return err
	}
	data, err := json.MarshalIndent(c, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, ".credentials-*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	cleanup := func() { _ = tmp.Close(); _ = os.Remove(name) }
	_ = tmp.Chmod(0o600)
	if _, err := tmp.Write(append(data, '\n')); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Sync(); err != nil {
		cleanup()
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(name)
		return err
	}
	if err := os.Rename(name, path); err != nil {
		_ = os.Remove(name)
		return err
	}
	return nil
}

// Package protocol 定义边缘与中心之间的内部协议类型
// （internal/v1 信封、job/v0、result/v0，见 06 接口设计说明书第 4 节）。
// 类型与中心 platform-api 的 InternalController / Job / ResultPayload 字段一一对应，
// 边缘对未知字段保持忽略（encoding/json 默认行为），以保证前后兼容。
package protocol

import (
	"encoding/json"

	"github.com/coocit/switch/edge/internal/policy"
)

const (
	// InternalVersion 为内部接口路径版本。
	InternalVersion = "internal/v1"
	// JobProtocol 为采集作业协议标识。
	JobProtocol = "job/v0"
	// ResultProtocol 为采集结果协议标识。
	ResultProtocol = "result/v0"

	// CodeOK 为统一响应信封的成功码。
	CodeOK = "OK"
	// CodeValidation 为参数校验失败码（与中心 ErrorCodes.VALIDATION_FAILED 一致）。
	CodeValidation = "NOP-1001"
	// CodeUnauthenticated 为认证失败码（与中心 ErrorCodes.UNAUTHENTICATED 一致）。
	CodeUnauthenticated = "NOP-2001"
	// CodeTokenInvalid 为令牌无效或已吊销码（与中心 ErrorCodes.TOKEN_INVALID 一致）。
	CodeTokenInvalid = "NOP-2002"
	// CodeNotFound 为资源不存在码（与中心 ErrorCodes.NOT_FOUND 一致）。
	CodeNotFound = "NOP-3001"

	// RoleCollector 为采集器角色。
	RoleCollector = "collector"
	// RoleAgent 为主机 Agent 角色。
	RoleAgent = "agent"

	// 采集失败结果的错误码枚举（06 §4.3）。
	ErrTimeout     = "TIMEOUT"
	ErrAuth        = "AUTH"
	ErrUnreachable = "UNREACHABLE"
	ErrParse       = "PARSE"

	// 内部请求头。
	HeaderTraceID        = "X-Trace-Id"
	HeaderCollectorID    = "X-Collector-Id"
	HeaderCollectorToken = "X-Collector-Token"
	HeaderSiteToken      = "X-Site-Token"
	HeaderAgentToken     = "X-Agent-Token"
)

// Envelope 是中心与边缘回环服务共用的统一响应信封：{code, message, data, traceId}。
type Envelope struct {
	Code    string          `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data,omitempty"`
	TraceID string          `json:"traceId,omitempty"`
}

// Capabilities 为边缘在注册时上报的能力。
type Capabilities struct {
	ICMP   string `json:"icmp"` // socket | setcap | none
	Syslog bool   `json:"syslog"`
	Trap   bool   `json:"trap"`
}

// RegisterRequest 为 POST /internal/v1/register 请求体。
type RegisterRequest struct {
	SiteCode     string       `json:"siteCode"`
	EnrollToken  string       `json:"enrollToken"`
	Role         string       `json:"role"`
	Name         string       `json:"name,omitempty"`
	Version      string       `json:"version"`
	Arch         string       `json:"arch"`
	Capabilities Capabilities `json:"capabilities"`
}

// RegisterResponse 为中心注册接口 data 部分。
// 中心当前实现返回长期令牌 collectorToken 与心跳间隔，不签发客户端证书（TLS 由部署层提供）。
type RegisterResponse struct {
	SiteID               string `json:"siteId"`
	CollectorID          string `json:"collectorId"`
	CollectorToken       string `json:"collectorToken"`
	HeartbeatIntervalSec int    `json:"heartbeatIntervalSec"`
}

// QueueInfo 为本地队列积压信息。
type QueueInfo struct {
	Count int   `json:"count"`
	Bytes int64 `json:"bytes"`
}

// HeartbeatRequest 为 POST /internal/v1/heartbeat 请求体。
type HeartbeatRequest struct {
	CollectorID     string    `json:"collectorId,omitempty"`
	SiteID          string    `json:"siteId,omitempty"`
	Version         string    `json:"version,omitempty"`
	Slot            string    `json:"slot,omitempty"`
	Queue           QueueInfo `json:"queue"`
	LastCollectedAt int64     `json:"lastCollectedAt,omitempty"`
	ClockSkewHint   int64     `json:"clockSkewHint,omitempty"`
	ClientTimeMs    int64     `json:"clientTimeMs,omitempty"`
}

// HeartbeatResponse 为中心心跳接口 data 部分。
type HeartbeatResponse struct {
	OK            bool            `json:"ok"`
	ServerTime    int64           `json:"serverTime"`
	PendingJobs   int             `json:"pendingJobs"`
	PolicyVersion string          `json:"policyVersion"`
	Policy        policy.Snapshot `json:"policy"`
	Jobs          []Job           `json:"jobs"`
}

// Job 为采集作业描述（job/v0）。
type Job struct {
	Protocol      string  `json:"protocol"`
	JobID         string  `json:"jobId"`
	SiteID        string  `json:"siteId"`
	DeviceID      string  `json:"deviceId"`
	Target        string  `json:"target"`
	CredentialRef string  `json:"credentialRef"`
	Ops           []JobOp `json:"ops"`
	IntervalSec   int     `json:"intervalSec"`
	TimeoutMs     int     `json:"timeoutMs"`
	Retries       int     `json:"retries"`
	Slot          string  `json:"slot"`
}

// JobOp 为作业中的单个操作：get{oids}、walk{oid,maxRows}、table{oids,maxRows}。
type JobOp struct {
	Op      string   `json:"op"`
	OIDs    []string `json:"oids,omitempty"`
	OID     string   `json:"oid,omitempty"`
	MaxRows int      `json:"maxRows,omitempty"`
}

// ResultValue 为单个返回值。
// oid 为带索引后缀的数值化 OID；index 仅表列返回；type ∈ integer/gauge/counter/counter64/string/oid/timeticks。
type ResultValue struct {
	OID   string `json:"oid"`
	Index string `json:"index,omitempty"`
	Type  string `json:"type"`
	Value any    `json:"value"`
}

// ResultError 为采集失败信息。
type ResultError struct {
	Code    string `json:"code"`
	Message string `json:"message"`
}

// Result 为采集结果（result/v0）。
type Result struct {
	Protocol    string        `json:"protocol"`
	JobID       string        `json:"jobId"`
	SiteID      string        `json:"siteId"`
	DeviceID    string        `json:"deviceId"`
	CollectedAt int64         `json:"collectedAt"`
	Values      []ResultValue `json:"values"`
	Truncated   bool          `json:"truncated"`
	Error       *ResultError  `json:"error"`
}

// NewSuccessResult 构造一条成功的 result/v0（values 非 nil，序列化为 [] 而非 null）。
func NewSuccessResult(job Job, collectedAt int64) Result {
	return Result{
		Protocol:    ResultProtocol,
		JobID:       job.JobID,
		SiteID:      job.SiteID,
		DeviceID:    job.DeviceID,
		CollectedAt: collectedAt,
		Values:      []ResultValue{},
	}
}

// NewFailureResult 构造一条失败的 result/v0（values 为空，error 非空）。
func NewFailureResult(job Job, collectedAt int64, code, message string) Result {
	r := NewSuccessResult(job, collectedAt)
	r.Error = &ResultError{Code: code, Message: message}
	return r
}

// ResultsRequest 为 POST /internal/v1/results 请求体（单批不超过 1000 条）。
type ResultsRequest struct {
	Results []Result `json:"results"`
}

// IngestOutcome 为中心对单条结果的入库结论。
type IngestOutcome struct {
	JobID    string `json:"jobId"`
	DeviceID string `json:"deviceId"`
	Status   string `json:"status"`
	Message  string `json:"message"`
}

// ResultsResponse 为结果上报接口 data 部分。
type ResultsResponse struct {
	Accepted  int             `json:"accepted"`
	Duplicate int             `json:"duplicate"`
	Rejected  int             `json:"rejected"`
	Results   []IngestOutcome `json:"results"`
}

// SyncRequest 为 POST /internal/v1/sync 请求体（直连模式：心跳 + 结果一次提交）。
type SyncRequest struct {
	Heartbeat HeartbeatRequest `json:"heartbeat"`
	Results   []Result         `json:"results,omitempty"`
}

// SyncResponse 为 sync 接口 data 部分。
type SyncResponse struct {
	OK        bool              `json:"ok"`
	Heartbeat HeartbeatResponse `json:"heartbeat"`
	Results   *ResultsResponse  `json:"results"`
}

// PingResponse 为 /internal/v1/ping 的 data 部分。
type PingResponse struct {
	OK         bool   `json:"ok"`
	Protocol   string `json:"protocol"`
	ServerTime int64  `json:"serverTime"`
	Version    string `json:"version,omitempty"`
}

// TunnelSyncRequest 为隧道模式下中心经 SSH -L 拨入采集器回环端口
// POST /internal/v1/heartbeat（或 /sync）的请求体：下发策略快照与作业快照。
type TunnelSyncRequest struct {
	PolicyVersion string           `json:"policyVersion,omitempty"`
	Policy        *policy.Snapshot `json:"policy,omitempty"`
	Jobs          []Job            `json:"jobs"`
	ServerTime    int64            `json:"serverTime,omitempty"`
}

// TunnelSyncResponse 为隧道模式下采集器的应答 data 部分：
// 上报自身状态并携带一批待入库结果（按 collectedAt 幂等，重复送达由中心去重）。
type TunnelSyncResponse struct {
	OK              bool      `json:"ok"`
	ServerTime      int64     `json:"serverTime"`
	CollectorID     string    `json:"collectorId,omitempty"`
	SiteID          string    `json:"siteId,omitempty"`
	Version         string    `json:"version"`
	Slot            string    `json:"slot"`
	Queue           QueueInfo `json:"queue"`
	LastCollectedAt int64     `json:"lastCollectedAt,omitempty"`
	ClockSkewHint   int64     `json:"clockSkewHint,omitempty"`
	Results         []Result  `json:"results"`
	HasMore         bool      `json:"hasMore"`
}

// MetricsReport 为 Agent 向采集器 8444 端口上报的主机指标批次（M0 最小实现）。
type MetricsReport struct {
	Protocol    string        `json:"protocol"`
	AgentID     string        `json:"agentId,omitempty"`
	SiteCode    string        `json:"siteCode,omitempty"`
	Hostname    string        `json:"hostname"`
	Version     string        `json:"version"`
	Slot        string        `json:"slot,omitempty"`
	CollectedAt int64         `json:"collectedAt"`
	Host        *HostMetrics  `json:"host,omitempty"`
	Processes   []ProcessInfo `json:"processes,omitempty"`
}

// HostMetrics 为主机级指标快照。
type HostMetrics struct {
	CPUPct         float64 `json:"cpuPct"`
	MemTotalBytes  uint64  `json:"memTotalBytes"`
	MemUsedBytes   uint64  `json:"memUsedBytes"`
	MemPct         float64 `json:"memPct"`
	Load1          float64 `json:"load1"`
	Load5          float64 `json:"load5"`
	Load15         float64 `json:"load15"`
	UptimeSec      uint64  `json:"uptimeSec"`
	DiskTotalBytes uint64  `json:"diskTotalBytes,omitempty"`
	DiskUsedBytes  uint64  `json:"diskUsedBytes,omitempty"`
	DiskPct        float64 `json:"diskPct,omitempty"`
	NetRxBytes     uint64  `json:"netRxBytes,omitempty"`
	NetTxBytes     uint64  `json:"netTxBytes,omitempty"`
}

// ProcessInfo 为进程指标（进程 TopN 条目）。
type ProcessInfo struct {
	PID     int32   `json:"pid"`
	Name    string  `json:"name"`
	CPUPct  float64 `json:"cpuPct"`
	MemPct  float64 `json:"memPct"`
	RSSByte uint64  `json:"rssBytes"`
}

// AgentRegisterResponse 为采集器 8444 端口对 Agent 注册请求的 data 部分。
type AgentRegisterResponse struct {
	AgentID     string `json:"agentId"`
	AgentToken  string `json:"agentToken"`
	SiteCode    string `json:"siteCode"`
	IntervalSec int    `json:"intervalSec"`
}

// MetricsRequest 为 Agent 批量上报指标的请求体（POST /internal/v1/metrics，gzip 压缩）。
type MetricsRequest struct {
	Reports []MetricsReport `json:"reports"`
}

// MetricsResponse 为 Agent 指标上报的 data 部分。
type MetricsResponse struct {
	Accepted int `json:"accepted"`
	Rejected int `json:"rejected"`
}

// HeaderAgentID 为 Agent 上报指标时的身份头（令牌头沿用 HeaderAgentToken）。
const HeaderAgentID = "X-Agent-Id"

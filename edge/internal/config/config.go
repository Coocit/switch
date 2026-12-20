// Package config 负责解析边缘端 YAML 配置（collector.yaml / agent.yaml，见 13 号部署手册 §4.4、§5.1）
// 与密钥引用（secret://、env://、file://）。配置中的令牌与口令一律以引用形式书写，日志不得输出其值。
package config

import (
	"errors"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"strconv"
	"strings"

	"gopkg.in/yaml.v3"

	"github.com/coocit/switch/edge/internal/collector"
	"github.com/coocit/switch/edge/internal/policy"
)

// 站点接入模式。
const (
	AccessModeDirect    = "direct"
	AccessModeSSHTunnel = "ssh_tunnel"
)

// 默认值（与 13 号部署手册 §4.4 示例一致）。
const (
	DefaultHeartbeatDirectSec   = 30
	DefaultHeartbeatTunnelSec   = 15
	DefaultUploadSec            = 5
	DefaultBatchMaxResults      = 500
	DefaultQueueMaxBytes        = int64(500 << 20) // 500 MB
	DefaultQueueMaxAgeHours     = 72
	DefaultStateDir             = "/var/lib/netops-edge"
	DefaultLoopback             = "127.0.0.1:8443"
	DefaultAgentListen          = "0.0.0.0:8444"
	MaxResultsPerBatch          = 1000
	maxSecretFileBytes          = 64 << 10
)

// SiteConfig 为站点信息。
type SiteConfig struct {
	Code       string `yaml:"code"`
	Name       string `yaml:"name,omitempty"`
	AccessMode string `yaml:"accessMode"`
}

// TLSConfig 为 TLS 证书文件路径。
type TLSConfig struct {
	CAFile   string `yaml:"caFile"`
	CertFile string `yaml:"certFile"`
	KeyFile  string `yaml:"keyFile"`
}

// CenterConfig 为中心接入配置（direct 站点使用）。
type CenterConfig struct {
	URL            string    `yaml:"url"`
	EnrollTokenRef string    `yaml:"enrollTokenRef"`
	EnrollToken    string    `yaml:"enrollToken"` // 文档示例键名：enrollToken: "secret://enroll/SH-IDC-01"
	TLS            TLSConfig `yaml:"tls"`
	TimeoutSec     int       `yaml:"timeoutSec"`
}

// EnrollRef 返回注册令牌引用（兼容 enrollTokenRef 与 enrollToken 两种键名）。
func (c CenterConfig) EnrollRef() string {
	if strings.TrimSpace(c.EnrollTokenRef) != "" {
		return c.EnrollTokenRef
	}
	return c.EnrollToken
}

// QueueConfig 为本地队列上限。
type QueueConfig struct {
	MaxBytes    int64 `yaml:"maxBytes"`
	MaxAgeHours int   `yaml:"maxAgeHours"`
}

// CollectorSettings 为采集器自身配置（collector 子命令）。
type CollectorSettings struct {
	Name            string      `yaml:"name"`
	Loopback        string      `yaml:"loopback"`
	SiteTokenRef    string      `yaml:"siteTokenRef"`
	AgentListen     string      `yaml:"agentListen"`
	AgentTokenRef   string      `yaml:"agentTokenRef"`
	HeartbeatSec    int         `yaml:"heartbeatSec"`
	UploadSec       int         `yaml:"uploadSec"`
	BatchMaxResults int         `yaml:"batchMaxResults"`
	StateDir        string      `yaml:"stateDir"`
	Queue           QueueConfig `yaml:"queue"`
}

// TunnelConfig 仅用于本地展示与排障；SSH 隧道由中心发起（center_dials）。
type TunnelConfig struct {
	SSHHost string `yaml:"sshHost"`
	SSHPort int    `yaml:"sshPort"`
}

// SNMPEntry 为一条本地映射的 SNMP 凭据。
type SNMPEntry struct {
	Version      string `yaml:"version"`
	CommunityRef string `yaml:"communityRef"`
	Community    string `yaml:"community"`
	Username     string `yaml:"username"`
	AuthProto    string `yaml:"authProto"`
	AuthPassRef  string `yaml:"authPassRef"`
	AuthPass     string `yaml:"authPass"`
	PrivProto    string `yaml:"privProto"`
	PrivPassRef  string `yaml:"privPassRef"`
	PrivPass     string `yaml:"privPass"`
	ContextName  string `yaml:"contextName"`
	// Port 为 SNMP UDP 端口，留空或 0 表示标准端口 161。
	Port int `yaml:"port"`
}

// SNMPConfig 为本地凭据映射：credentialRef → 凭据；Default 为未命中映射时的兜底。
type SNMPConfig struct {
	Default     *SNMPEntry          `yaml:"default"`
	Credentials map[string]SNMPEntry `yaml:"credentials"`
}

// Config 为 collector.yaml 的完整结构。
type Config struct {
	Site      SiteConfig              `yaml:"site"`
	Center    CenterConfig            `yaml:"center"`
	Collector CollectorSettings       `yaml:"collector"`
	Tunnel    TunnelConfig            `yaml:"tunnel"`
	SNMP      SNMPConfig              `yaml:"snmp"`
	Secrets   map[string]string       `yaml:"secrets"`
	Policy    policy.LocalPolicy      `yaml:"policy"`
}

// AgentCollectorConfig 为 Agent 连接的采集器地址（8444）。
type AgentCollectorConfig struct {
	URL            string    `yaml:"url"`
	EnrollTokenRef string    `yaml:"enrollTokenRef"`
	EnrollToken    string    `yaml:"enrollToken"`
	TLS            TLSConfig `yaml:"tls"`
	TimeoutSec     int       `yaml:"timeoutSec"`
}

// EnrollRef 返回注册令牌引用。
func (c AgentCollectorConfig) EnrollRef() string {
	if strings.TrimSpace(c.EnrollTokenRef) != "" {
		return c.EnrollTokenRef
	}
	return c.EnrollToken
}

// ResourceLimit 为 Agent 自身资源约束（超过时降低采样频率）。
type ResourceLimit struct {
	CPUPercent float64 `yaml:"cpuPercent"`
	MemoryMB   int     `yaml:"memoryMB"`
}

// HostConfig 为主机指标采样配置。
type HostConfig struct {
	IntervalSec   int           `yaml:"intervalSec"`
	ProcessesTopN int           `yaml:"processesTopN"`
	ResourceLimit ResourceLimit `yaml:"resourceLimit"`
}

// AgentConfig 为 agent.yaml 的完整结构。
type AgentConfig struct {
	Site      SiteConfig            `yaml:"site"`
	Collector AgentCollectorConfig  `yaml:"collector"`
	Host      HostConfig            `yaml:"host"`
	Secrets   map[string]string     `yaml:"secrets"`
	Policy    policy.LocalPolicy    `yaml:"policy"`
	StateDir  string                `yaml:"stateDir"`
}

// DefaultCollector 返回带默认值的采集器配置。
func DefaultCollector() *Config {
	return &Config{
		Collector: CollectorSettings{
			Loopback:        DefaultLoopback,
			AgentListen:     DefaultAgentListen,
			UploadSec:       DefaultUploadSec,
			BatchMaxResults: DefaultBatchMaxResults,
			StateDir:        DefaultStateDir,
			Queue:           QueueConfig{MaxBytes: DefaultQueueMaxBytes, MaxAgeHours: DefaultQueueMaxAgeHours},
		},
		Policy: policy.DefaultLocalPolicy(),
	}
}

// DefaultAgent 返回带默认值的 Agent 配置。
func DefaultAgent() *AgentConfig {
	return &AgentConfig{
		Host:     HostConfig{IntervalSec: 60, ProcessesTopN: 5, ResourceLimit: ResourceLimit{CPUPercent: 1, MemoryMB: 64}},
		Policy:   policy.DefaultLocalPolicy(),
		StateDir: DefaultStateDir,
	}
}

// Load 读取并校验 collector.yaml。
func Load(path string) (*Config, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("读取配置文件失败：%w", err)
	}
	cfg := DefaultCollector()
	if err := yaml.Unmarshal(raw, cfg); err != nil {
		return nil, fmt.Errorf("解析配置文件失败：%w", err)
	}
	cfg.normalize()
	if err := cfg.Validate(); err != nil {
		return nil, err
	}
	return cfg, nil
}

func (c *Config) normalize() {
	c.Site.Code = strings.TrimSpace(c.Site.Code)
	mode := strings.ToLower(strings.TrimSpace(c.Site.AccessMode))
	if mode == "" {
		mode = AccessModeDirect
	}
	c.Site.AccessMode = mode
	if c.Collector.HeartbeatSec <= 0 {
		if mode == AccessModeSSHTunnel {
			c.Collector.HeartbeatSec = DefaultHeartbeatTunnelSec
		} else {
			c.Collector.HeartbeatSec = DefaultHeartbeatDirectSec
		}
	}
	if c.Collector.UploadSec <= 0 {
		c.Collector.UploadSec = DefaultUploadSec
	}
	if c.Collector.BatchMaxResults <= 0 {
		c.Collector.BatchMaxResults = DefaultBatchMaxResults
	}
	if c.Collector.BatchMaxResults > MaxResultsPerBatch {
		c.Collector.BatchMaxResults = MaxResultsPerBatch
	}
	if strings.TrimSpace(c.Collector.StateDir) == "" {
		c.Collector.StateDir = DefaultStateDir
	}
	if c.Collector.Queue.MaxAgeHours < 0 {
		c.Collector.Queue.MaxAgeHours = DefaultQueueMaxAgeHours
	}
	c.Policy = c.Policy.Normalize()
}

// Validate 校验 collector.yaml 的必填项与安全约束。
func (c *Config) Validate() error {
	if c.Site.Code == "" {
		return errors.New("配置无效：site.code 不能为空")
	}
	switch c.Site.AccessMode {
	case AccessModeDirect:
		if strings.TrimSpace(c.Center.URL) == "" {
			return errors.New("配置无效：direct 站点必须配置 center.url")
		}
		if !strings.HasPrefix(c.Center.URL, "https://") && !strings.HasPrefix(c.Center.URL, "http://") {
			return errors.New("配置无效：center.url 必须以 https:// 或 http:// 开头")
		}
	case AccessModeSSHTunnel:
		if strings.TrimSpace(c.Collector.SiteTokenRef) == "" {
			return errors.New("配置无效：ssh_tunnel 站点必须配置 collector.siteTokenRef")
		}
		if err := ValidateLoopbackAddr(c.Collector.Loopback); err != nil {
			return err
		}
	default:
		return fmt.Errorf("配置无效：site.accessMode 只能是 %s 或 %s，实际为 %q", AccessModeDirect, AccessModeSSHTunnel, c.Site.AccessMode)
	}
	if strings.TrimSpace(c.Collector.Loopback) != "" && c.Site.AccessMode == AccessModeSSHTunnel {
		if err := ValidateLoopbackAddr(c.Collector.Loopback); err != nil {
			return err
		}
	}
	if c.Collector.Queue.MaxBytes < 0 {
		return errors.New("配置无效：collector.queue.maxBytes 不能为负")
	}
	return nil
}

// ValidateLoopbackAddr 校验地址只监听回环（127.0.0.1 / ::1 / localhost），
// 保证隧道站点的 8443 端口外部不可达（TC-EDGE-004）。
func ValidateLoopbackAddr(addr string) error {
	host, port, err := net.SplitHostPort(strings.TrimSpace(addr))
	if err != nil {
		return fmt.Errorf("配置无效：collector.loopback 地址格式错误（应为 host:port）：%q", addr)
	}
	p, err := strconv.Atoi(port)
	if err != nil || p < 1 || p > 65535 {
		return fmt.Errorf("配置无效：collector.loopback 端口无效（应为 1–65535）：%q", addr)
	}
	if strings.EqualFold(host, "localhost") {
		return nil
	}
	ip := net.ParseIP(host)
	if ip == nil || !ip.IsLoopback() {
		return fmt.Errorf("配置无效：collector.loopback 必须为回环地址（127.0.0.1 或 ::1），实际为 %q", host)
	}
	return nil
}

// AgentIntervalOr 返回 Agent 采样间隔；<=0 时取默认 60 秒。
func (c *AgentConfig) AgentIntervalOr() int {
	if c.Host.IntervalSec <= 0 {
		return 60
	}
	return c.Host.IntervalSec
}

// LoadAgent 读取并校验 agent.yaml。
func LoadAgent(path string) (*AgentConfig, error) {
	raw, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("读取配置文件失败：%w", err)
	}
	cfg := DefaultAgent()
	if err := yaml.Unmarshal(raw, cfg); err != nil {
		return nil, fmt.Errorf("解析配置文件失败：%w", err)
	}
	cfg.Site.Code = strings.TrimSpace(cfg.Site.Code)
	if cfg.Host.IntervalSec <= 0 {
		cfg.Host.IntervalSec = 60
	}
	if cfg.Host.ProcessesTopN < 0 {
		cfg.Host.ProcessesTopN = 0
	}
	if strings.TrimSpace(cfg.StateDir) == "" {
		cfg.StateDir = DefaultStateDir
	}
	cfg.Policy = cfg.Policy.Normalize()
	if cfg.Site.Code == "" {
		return nil, errors.New("配置无效：site.code 不能为空")
	}
	if strings.TrimSpace(cfg.Collector.URL) == "" {
		return nil, errors.New("配置无效：collector.url 不能为空")
	}
	if !strings.HasPrefix(cfg.Collector.URL, "https://") && !strings.HasPrefix(cfg.Collector.URL, "http://") {
		return nil, errors.New("配置无效：collector.url 必须以 https:// 或 http:// 开头")
	}
	return cfg, nil
}

// SecretResolver 解析密钥引用。引用形式：
//   - secret://<key>：先查 secrets 映射（值可为字面量或 env:// / file://），再查环境变量 NETOPS_SECRET_<KEY>；
//   - env://<VAR>：读取环境变量；
//   - file://<path>：读取文件内容（去除首尾空白）；
//   - 其它：按字面量返回（兼容直接书写，不推荐）。
type SecretResolver struct {
	Secrets map[string]string
	// LookupEnv 默认 os.LookupEnv（测试可注入）。
	LookupEnv func(string) (string, bool)
	// ReadFile 默认 os.ReadFile（测试可注入）。
	ReadFile func(string) ([]byte, error)
}

// NewSecretResolver 用配置中的 secrets 映射创建解析器。
func NewSecretResolver(secrets map[string]string) SecretResolver {
	return SecretResolver{Secrets: secrets}
}

var nonEnvChars = regexp.MustCompile(`[^A-Z0-9]+`)

// SecretEnvName 返回 secret://<key> 对应的环境变量名：NETOPS_SECRET_ + 大写且非字母数字折叠为下划线。
func SecretEnvName(key string) string {
	return "NETOPS_SECRET_" + strings.Trim(nonEnvChars.ReplaceAllString(strings.ToUpper(key), "_"), "_")
}

// Resolve 解析引用；错误信息不包含密钥值。
func (r SecretResolver) Resolve(ref string) (string, error) {
	ref = strings.TrimSpace(ref)
	if ref == "" {
		return "", errors.New("密钥引用为空")
	}
	switch {
	case strings.HasPrefix(ref, "env://"):
		name := strings.TrimPrefix(ref, "env://")
		v, ok := r.lookupEnv(name)
		if !ok || v == "" {
			return "", fmt.Errorf("环境变量 %s 未设置或为空", name)
		}
		return v, nil
	case strings.HasPrefix(ref, "file://"):
		path := filepath.FromSlash(strings.TrimPrefix(ref, "file://"))
		v, err := r.readSecretFile(path)
		if err != nil {
			return "", fmt.Errorf("读取密钥文件失败：%w", err)
		}
		return v, nil
	case strings.HasPrefix(ref, "secret://"):
		key := strings.TrimPrefix(ref, "secret://")
		if raw, ok := r.Secrets[key]; ok {
			raw = strings.TrimSpace(raw)
			if strings.HasPrefix(raw, "env://") || strings.HasPrefix(raw, "file://") {
				return r.Resolve(raw)
			}
			if raw == "" {
				return "", fmt.Errorf("secrets 中 %q 的值为空", key)
			}
			return raw, nil
		}
		envName := SecretEnvName(key)
		if v, ok := r.lookupEnv(envName); ok && v != "" {
			return v, nil
		}
		return "", fmt.Errorf("密钥引用无法解析：%s（secrets 未配置且环境变量 %s 未设置）", ref, envName)
	default:
		return ref, nil
	}
}

func (r SecretResolver) lookupEnv(name string) (string, bool) {
	if r.LookupEnv != nil {
		return r.LookupEnv(name)
	}
	return os.LookupEnv(name)
}

func (r SecretResolver) readSecretFile(path string) (string, error) {
	var raw []byte
	var err error
	if r.ReadFile != nil {
		raw, err = r.ReadFile(path)
	} else {
		raw, err = os.ReadFile(path)
	}
	if err != nil {
		return "", err
	}
	if len(raw) > maxSecretFileBytes {
		return "", errors.New("密钥文件过大")
	}
	v := strings.TrimSpace(string(raw))
	if v == "" {
		return "", errors.New("密钥文件为空")
	}
	return v, nil
}

// SNMPCredentials 预解析 SNMP 本地凭据映射，返回按 credentialRef 查询的凭据提供器。
// 映射中未命中的引用回退到 default；均未配置时返回错误（不记录任何社区串或口令）。
func (c *Config) SNMPCredentials(resolver SecretResolver) (collector.CredentialProvider, error) {
	entries := make(map[string]collector.Credential, len(c.SNMP.Credentials))
	for ref, e := range c.SNMP.Credentials {
		cred, err := resolveEntry(e, resolver)
		if err != nil {
			return nil, fmt.Errorf("SNMP 凭据映射 %q 配置无效：%w", ref, err)
		}
		entries[ref] = cred
	}
	var def *collector.Credential
	if c.SNMP.Default != nil {
		cred, err := resolveEntry(*c.SNMP.Default, resolver)
		if err != nil {
			return nil, fmt.Errorf("SNMP 默认凭据配置无效：%w", err)
		}
		def = &cred
	}
	return collector.CredentialProviderFunc(func(ref string) (collector.Credential, error) {
		if cred, ok := entries[ref]; ok {
			return cred, nil
		}
		if def != nil {
			return *def, nil
		}
		return collector.Credential{}, fmt.Errorf("未找到凭据引用 %q 的本地映射", ref)
	}), nil
}

func resolveEntry(e SNMPEntry, resolver SecretResolver) (collector.Credential, error) {
	cred := collector.Credential{
		Version:     e.Version,
		Username:    e.Username,
		AuthProto:   e.AuthProto,
		PrivProto:   e.PrivProto,
		ContextName: e.ContextName,
		Port:        e.Port,
	}
	if e.Port < 0 || e.Port > 65535 {
		return cred, fmt.Errorf("port 必须在 1–65535 之间（留空或 0 表示标准端口 161），当前为 %d", e.Port)
	}
	var err error
	if cred.Community, err = pick(e.CommunityRef, e.Community, resolver); err != nil {
		return cred, fmt.Errorf("community 解析失败：%w", err)
	}
	if cred.AuthPass, err = pick(e.AuthPassRef, e.AuthPass, resolver); err != nil {
		return cred, fmt.Errorf("authPass 解析失败：%w", err)
	}
	if cred.PrivPass, err = pick(e.PrivPassRef, e.PrivPass, resolver); err != nil {
		return cred, fmt.Errorf("privPass 解析失败：%w", err)
	}
	return cred, nil
}

func pick(ref, literal string, resolver SecretResolver) (string, error) {
	if strings.TrimSpace(ref) != "" {
		return resolver.Resolve(ref)
	}
	return literal, nil
}

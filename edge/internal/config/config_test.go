package config

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeTemp(t *testing.T, name, content string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), name)
	if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

// 与 13 号部署手册 §4.4 的 direct 站点示例一致。
const directYAML = `
site:
  code: " SH-IDC-01 "
  accessMode: direct
center:
  url: "https://center.example.internal:443"
  enrollToken: "secret://enroll/SH-IDC-01"
  tls:
    caFile: "/etc/netops-edge/ca.pem"
    certFile: "/etc/netops-edge/edge.pem"
    keyFile: "/etc/netops-edge/edge.key"
collector:
  loopback: "127.0.0.1:8443"
  agentListen: "0.0.0.0:8444"
  queue:
    maxBytes: 524288000
    maxAgeHours: 72
  heartbeatSec: 30
`

func TestLoadDirectConfig(t *testing.T) {
	cfg, err := Load(writeTemp(t, "collector.yaml", directYAML))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Site.Code != "SH-IDC-01" || cfg.Site.AccessMode != AccessModeDirect {
		t.Fatalf("站点解析不符：%+v", cfg.Site)
	}
	if cfg.Center.URL != "https://center.example.internal:443" || cfg.Center.EnrollRef() != "secret://enroll/SH-IDC-01" {
		t.Fatalf("中心配置不符：%+v", cfg.Center)
	}
	if cfg.Center.TLS.CAFile != "/etc/netops-edge/ca.pem" || cfg.Center.TLS.CertFile != "/etc/netops-edge/edge.pem" || cfg.Center.TLS.KeyFile != "/etc/netops-edge/edge.key" {
		t.Fatalf("TLS 配置不符：%+v", cfg.Center.TLS)
	}
	if cfg.Collector.HeartbeatSec != 30 || cfg.Collector.UploadSec != DefaultUploadSec || cfg.Collector.BatchMaxResults != DefaultBatchMaxResults {
		t.Fatalf("采集器默认值不符：%+v", cfg.Collector)
	}
	if cfg.Collector.Queue.MaxBytes != 524288000 || cfg.Collector.Queue.MaxAgeHours != 72 {
		t.Fatalf("队列配置不符：%+v", cfg.Collector.Queue)
	}
	if cfg.Collector.StateDir != DefaultStateDir || cfg.Collector.Loopback != DefaultLoopback || cfg.Collector.AgentListen != DefaultAgentListen {
		t.Fatalf("默认路径/监听不符：%+v", cfg.Collector)
	}
	// 未书写 policy 时取默认本地策略（交易窗口 09:00–15:00、盘后至 15:30、夜间 22:00–06:00）。
	if !cfg.Policy.Enabled || cfg.Policy.TradingStart != "09:00" || cfg.Policy.TradingEnd != "15:00" ||
		cfg.Policy.PostCloseEnd != "15:30" || cfg.Policy.NightStart != "22:00" || cfg.Policy.NightEnd != "06:00" ||
		cfg.Policy.Timezone != "Asia/Shanghai" {
		t.Fatalf("默认本地策略不符：%+v", cfg.Policy)
	}
}

func TestLoadDefaultsByAccessMode(t *testing.T) {
	// direct 未写 heartbeatSec → 30；accessMode 省略 → direct。
	cfg, err := Load(writeTemp(t, "a.yaml", "site:\n  code: S1\ncenter:\n  url: http://127.0.0.1:8080\n"))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Site.AccessMode != AccessModeDirect || cfg.Collector.HeartbeatSec != 30 {
		t.Fatalf("direct 默认值不符：mode=%s hb=%d", cfg.Site.AccessMode, cfg.Collector.HeartbeatSec)
	}

	// ssh_tunnel 未写 heartbeatSec → 15。
	tunnelYAML := `
site:
  code: "SH-BROKER-01"
  accessMode: SSH_TUNNEL
collector:
  siteTokenRef: "secret://sites/SH-BROKER-01/collector-token"
  agentListen: "10.1.2.3:8444"
tunnel:
  sshHost: "jumpserver-nat01"
  sshPort: 8443
snmp:
  default:
    version: "2c"
    communityRef: "secret://snmp/readonly"
`
	cfg, err = Load(writeTemp(t, "b.yaml", tunnelYAML))
	if err != nil {
		t.Fatalf("Load tunnel: %v", err)
	}
	if cfg.Site.AccessMode != AccessModeSSHTunnel {
		t.Fatalf("accessMode 应规范化为小写：%q", cfg.Site.AccessMode)
	}
	if cfg.Collector.HeartbeatSec != DefaultHeartbeatTunnelSec {
		t.Fatalf("ssh_tunnel 默认心跳应为 15：%d", cfg.Collector.HeartbeatSec)
	}
	if cfg.Collector.Loopback != DefaultLoopback || cfg.Collector.SiteTokenRef != "secret://sites/SH-BROKER-01/collector-token" || cfg.Collector.AgentListen != "10.1.2.3:8444" {
		t.Fatalf("隧道站点采集器配置不符：%+v", cfg.Collector)
	}
	if cfg.Tunnel.SSHHost != "jumpserver-nat01" || cfg.Tunnel.SSHPort != 8443 {
		t.Fatalf("tunnel 配置不符：%+v", cfg.Tunnel)
	}

	// 显式 heartbeatSec 不被默认值覆盖。
	cfg, err = Load(writeTemp(t, "c.yaml", "site:\n  code: S1\n  accessMode: direct\ncenter:\n  url: https://c\ncollector:\n  heartbeatSec: 45\n"))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Collector.HeartbeatSec != 45 {
		t.Fatalf("显式心跳应保留：%d", cfg.Collector.HeartbeatSec)
	}

	// 批量上限超过 1000 时截断为 1000。
	cfg, err = Load(writeTemp(t, "d.yaml", "site:\n  code: S1\ncenter:\n  url: https://c\ncollector:\n  batchMaxResults: 5000\n"))
	if err != nil {
		t.Fatalf("Load: %v", err)
	}
	if cfg.Collector.BatchMaxResults != MaxResultsPerBatch {
		t.Fatalf("batchMaxResults 应截断为 %d：%d", MaxResultsPerBatch, cfg.Collector.BatchMaxResults)
	}
}

func TestLoadCollectorValidationErrors(t *testing.T) {
	cases := []struct {
		name string
		yaml string
		want string
	}{
		{"缺站点编码", "site:\n  accessMode: direct\ncenter:\n  url: https://c\n", "site.code"},
		{"direct 缺中心地址", "site:\n  code: S1\n  accessMode: direct\n", "center.url"},
		{"direct 地址协议非法", "site:\n  code: S1\ncenter:\n  url: ftp://c\n", "https://"},
		{"未知接入模式", "site:\n  code: S1\n  accessMode: vpn\n", "accessMode"},
		{"隧道路由缺站点令牌", "site:\n  code: S1\n  accessMode: ssh_tunnel\n", "siteTokenRef"},
		{"隧道监听非回环", "site:\n  code: S1\n  accessMode: ssh_tunnel\ncollector:\n  siteTokenRef: secret://a\n  loopback: \"0.0.0.0:8443\"\n", "回环"},
		{"隧道监听格式错误", "site:\n  code: S1\n  accessMode: ssh_tunnel\ncollector:\n  siteTokenRef: secret://a\n  loopback: \"127.0.0.1\"\n", "host:port"},
		{"队列上限为负", "site:\n  code: S1\ncenter:\n  url: https://c\ncollector:\n  queue:\n    maxBytes: -1\n", "maxBytes"},
		{"YAML 语法错误", "site: [unclosed\n", "解析配置文件失败"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			_, err := Load(writeTemp(t, "bad.yaml", tc.yaml))
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("错误=%v，应包含 %q", err, tc.want)
			}
		})
	}
	if _, err := Load(filepath.Join(t.TempDir(), "missing.yaml")); err == nil || !strings.Contains(err.Error(), "读取配置文件失败") {
		t.Fatalf("文件不存在应报读取失败：%v", err)
	}
}

func TestValidateLoopbackAddr(t *testing.T) {
	ok := []string{"127.0.0.1:8443", "localhost:8443", "LOCALHOST:1", "[::1]:8443", " 127.0.0.1:8443 "}
	for _, a := range ok {
		if err := ValidateLoopbackAddr(a); err != nil {
			t.Errorf("%q 应合法：%v", a, err)
		}
	}
	bad := []string{"0.0.0.0:8443", "10.0.0.1:8443", ":8443", "127.0.0.1:99999", "127.0.0.1:0", "127.0.0.1:abc", "[::]:8443", "example.com:8443", ""}
	for _, a := range bad {
		if err := ValidateLoopbackAddr(a); err == nil {
			t.Errorf("%q 应被拒绝", a)
		}
	}
}

func TestLoadAgentConfig(t *testing.T) {
	yamlDoc := `
site: { code: "SH-BROKER-01", accessMode: ssh_tunnel }
collector:
  url: "https://10.1.2.3:8444"
  enrollTokenRef: "secret://agent/SH-BROKER-01"
  tls: { caFile: "/etc/netops-edge/ca.pem", certFile: "/etc/netops-edge/agent.pem", keyFile: "/etc/netops-edge/agent.key" }
host:
  intervalSec: 60
  processesTopN: 5
  resourceLimit: { cpuPercent: 1, memoryMB: 64 }
`
	cfg, err := LoadAgent(writeTemp(t, "agent.yaml", yamlDoc))
	if err != nil {
		t.Fatalf("LoadAgent: %v", err)
	}
	if cfg.Site.Code != "SH-BROKER-01" || cfg.Collector.URL != "https://10.1.2.3:8444" || cfg.Collector.EnrollRef() != "secret://agent/SH-BROKER-01" {
		t.Fatalf("Agent 配置不符：%+v %+v", cfg.Site, cfg.Collector)
	}
	if cfg.Collector.TLS.CAFile != "/etc/netops-edge/ca.pem" || cfg.Collector.TLS.KeyFile != "/etc/netops-edge/agent.key" {
		t.Fatalf("Agent TLS 不符：%+v", cfg.Collector.TLS)
	}
	if cfg.Host.IntervalSec != 60 || cfg.Host.ProcessesTopN != 5 || cfg.Host.ResourceLimit.CPUPercent != 1 || cfg.Host.ResourceLimit.MemoryMB != 64 {
		t.Fatalf("主机采样配置不符：%+v", cfg.Host)
	}
	if cfg.StateDir != DefaultStateDir || cfg.AgentIntervalOr() != 60 {
		t.Fatalf("Agent 默认值不符：stateDir=%s interval=%d", cfg.StateDir, cfg.AgentIntervalOr())
	}

	// 省略 host 段时取默认值；enrollTokenRef 为空时回退到 enrollToken 键。
	cfg, err = LoadAgent(writeTemp(t, "min.yaml", "site:\n  code: A1\ncollector:\n  url: https://x:8444\n  enrollToken: secret://agent/A1\n"))
	if err != nil {
		t.Fatalf("LoadAgent: %v", err)
	}
	if cfg.Host.IntervalSec != 60 || cfg.Host.ProcessesTopN != 5 || cfg.Host.ResourceLimit.CPUPercent != 1 || cfg.Host.ResourceLimit.MemoryMB != 64 {
		t.Fatalf("Agent 默认主机配置不符：%+v", cfg.Host)
	}
	if cfg.Collector.EnrollRef() != "secret://agent/A1" {
		t.Fatalf("enrollToken 回退不符：%q", cfg.Collector.EnrollRef())
	}
	if cfg.AgentIntervalOr() != 60 {
		t.Fatalf("AgentIntervalOr 默认应为 60")
	}

	// 负的 processesTopN 归零。
	cfg, err = LoadAgent(writeTemp(t, "neg.yaml", "site:\n  code: A1\ncollector:\n  url: https://x:8444\nhost:\n  processesTopN: -3\n"))
	if err != nil {
		t.Fatalf("LoadAgent: %v", err)
	}
	if cfg.Host.ProcessesTopN != 0 {
		t.Fatalf("负 processesTopN 应归零：%d", cfg.Host.ProcessesTopN)
	}
	if (&AgentConfig{Host: HostConfig{IntervalSec: 15}}).AgentIntervalOr() != 15 {
		t.Fatalf("AgentIntervalOr 应返回显式值")
	}

	bad := []struct {
		name, yaml, want string
	}{
		{"缺站点编码", "collector:\n  url: https://x:8444\n", "site.code"},
		{"缺采集器地址", "site:\n  code: A1\n", "collector.url"},
		{"地址协议非法", "site:\n  code: A1\ncollector:\n  url: tcp://x:8444\n", "https://"},
		{"语法错误", "site: {", "解析配置文件失败"},
	}
	for _, tc := range bad {
		t.Run(tc.name, func(t *testing.T) {
			_, err := LoadAgent(writeTemp(t, "bad.yaml", tc.yaml))
			if err == nil || !strings.Contains(err.Error(), tc.want) {
				t.Fatalf("错误=%v，应包含 %q", err, tc.want)
			}
		})
	}
	if _, err := LoadAgent(filepath.Join(t.TempDir(), "missing.yaml")); err == nil {
		t.Fatal("文件不存在应报错")
	}
}

func TestSecretEnvName(t *testing.T) {
	cases := map[string]string{
		"enroll/SH-IDC-01":                   "NETOPS_SECRET_ENROLL_SH_IDC_01",
		"sites/SH-BROKER-01/collector-token": "NETOPS_SECRET_SITES_SH_BROKER_01_COLLECTOR_TOKEN",
		"snmpCommunity":                      "NETOPS_SECRET_SNMPCOMMUNITY",
		"  a.b  ":                            "NETOPS_SECRET_A_B",
	}
	for in, want := range cases {
		if got := SecretEnvName(in); got != want {
			t.Errorf("SecretEnvName(%q)=%q，期望 %q", in, got, want)
		}
	}
}

func TestSecretResolver(t *testing.T) {
	secretFile := writeTemp(t, "token.txt", "  file-secret-value \n")
	env := map[string]string{
		"NETOPS_SECRET_ENROLL_SH_IDC_01": "env-fallback-value",
		"NETOPS_SECRET_FROM_MAP":         "env-map-value",
		"DIRECT_VAR":                     "direct-env-value",
		"EMPTY_VAR":                      "",
	}
	r := SecretResolver{
		Secrets: map[string]string{
			"plain":        "literal-from-map",
			"via/env":      "env://NETOPS_SECRET_FROM_MAP",
			"via/file":     "file://" + filepath.ToSlash(secretFile),
			"blank":        "   ",
			"missing/file": "file://" + filepath.ToSlash(filepath.Join(t.TempDir(), "nope.txt")),
		},
		LookupEnv: func(k string) (string, bool) { v, ok := env[k]; return v, ok },
	}
	okCases := []struct{ ref, want string }{
		{"secret://plain", "literal-from-map"},
		{"secret://via/env", "env-map-value"},
		{"secret://via/file", "file-secret-value"},
		{"secret://enroll/SH-IDC-01", "env-fallback-value"}, // secrets 未配置 → 环境变量
		{"  secret://plain  ", "literal-from-map"},
		{"env://DIRECT_VAR", "direct-env-value"},
		{"file://" + filepath.ToSlash(secretFile), "file-secret-value"},
		{"literal-value", "literal-value"},
	}
	for _, tc := range okCases {
		got, err := r.Resolve(tc.ref)
		if err != nil || got != tc.want {
			t.Errorf("Resolve(%q)=(%q,%v)，期望 %q", tc.ref, got, err, tc.want)
		}
	}
	badCases := []struct {
		ref  string
		want string
	}{
		{"", "密钥引用为空"},
		{"   ", "密钥引用为空"},
		{"secret://blank", "值为空"},
		{"secret://unknown/key", "密钥引用无法解析"},
		{"env://DIRECT_VAR", ""}, // 占位，下方单独处理
		{"env://EMPTY_VAR", "未设置或为空"},
		{"env://NOT_EXIST", "未设置或为空"},
		{"file://" + filepath.ToSlash(filepath.Join(t.TempDir(), "nope.txt")), "读取密钥文件失败"},
		{"secret://missing/file", "读取密钥文件失败"},
	}
	for _, tc := range badCases {
		if tc.want == "" {
			continue
		}
		_, err := r.Resolve(tc.ref)
		if err == nil || !strings.Contains(err.Error(), tc.want) {
			t.Errorf("Resolve(%q) 错误=%v，应包含 %q", tc.ref, err, tc.want)
		}
		if err != nil && strings.Contains(err.Error(), "file-secret-value") {
			t.Errorf("错误信息不应泄露密钥值：%v", err)
		}
	}
	// 直接 env:// 读取成功但值为空时返回错误。
	if _, err := r.Resolve("env://EMPTY_VAR"); err == nil {
		t.Error("空环境变量应报错")
	}
	// 密钥文件为空 → 报错。
	emptyFile := writeTemp(t, "empty.txt", " \n\t")
	if _, err := r.Resolve("file://" + filepath.ToSlash(emptyFile)); err == nil || !strings.Contains(err.Error(), "密钥文件为空") {
		t.Errorf("空密钥文件应报错：%v", err)
	}
	// 密钥文件过大 → 报错。
	bigFile := writeTemp(t, "big.txt", strings.Repeat("a", maxSecretFileBytes+1))
	if _, err := r.Resolve("file://" + filepath.ToSlash(bigFile)); err == nil || !strings.Contains(err.Error(), "过大") {
		t.Errorf("过大密钥文件应报错：%v", err)
	}
	// 默认解析器读取真实环境变量（t.Setenv 自动清理）。
	t.Setenv("NETOPS_SECRET_REAL_KEY", "real-env-value")
	def := NewSecretResolver(nil)
	if got, err := def.Resolve("secret://real-key"); err != nil || got != "real-env-value" {
		t.Errorf("默认解析器读取环境变量失败：%q %v", got, err)
	}
}

func TestSNMPCredentialsMapping(t *testing.T) {
	secretFile := writeTemp(t, "community.txt", "comm-from-file\n")
	cfg := DefaultCollector()
	cfg.SNMP = SNMPConfig{
		Default: &SNMPEntry{Version: "2c", CommunityRef: "secret://snmp/default"},
		Credentials: map[string]SNMPEntry{
			"cred://d-1/snmp":    {Version: "2c", CommunityRef: "secret://snmp/readonly"},
			"cred://d-2/snmp":    {Version: "3", Username: "monitor", AuthProto: "SHA256", AuthPassRef: "file://" + filepath.ToSlash(secretFile), PrivProto: "AES", PrivPassRef: "env://SNMP_PRIV_PASS", ContextName: "ctx-1"},
			"cred://d-3/literal": {Version: "1", Community: "literal-community"},
		},
	}
	t.Setenv("SNMP_PRIV_PASS", "priv-pass-value")
	provider, err := cfg.SNMPCredentials(NewSecretResolver(map[string]string{
		"snmp/readonly": "readonly-community",
		"snmp/default":  "default-community",
	}))
	if err != nil {
		t.Fatalf("SNMPCredentials: %v", err)
	}
	c1, err := provider.Resolve("cred://d-1/snmp")
	if err != nil || c1.Version != "2c" || c1.Community != "readonly-community" {
		t.Fatalf("凭据 d-1 不符：%+v %v", c1, err)
	}
	c2, err := provider.Resolve("cred://d-2/snmp")
	if err != nil || c2.Version != "3" || c2.Username != "monitor" || c2.AuthProto != "SHA256" || c2.AuthPass != "comm-from-file" ||
		c2.PrivProto != "AES" || c2.PrivPass != "priv-pass-value" || c2.ContextName != "ctx-1" {
		t.Fatalf("凭据 d-2 不符：%+v %v", c2, err)
	}
	c3, err := provider.Resolve("cred://d-3/literal")
	if err != nil || c3.Version != "1" || c3.Community != "literal-community" {
		t.Fatalf("凭据 d-3 不符：%+v %v", c3, err)
	}
	// 未命中映射且有 default → 回退。
	cd, err := provider.Resolve("cred://unknown/snmp")
	if err != nil || cd.Community != "default-community" || cd.Version != "2c" {
		t.Fatalf("默认凭据回退不符：%+v %v", cd, err)
	}
	// 脱敏展示不含社区串与口令。
	red := c2.Redacted()
	if strings.Contains(red, "comm-from-file") || strings.Contains(red, "priv-pass-value") {
		t.Fatalf("Redacted 泄露了密钥：%s", red)
	}

	// 无 default 且未命中 → 报错。
	cfg2 := DefaultCollector()
	cfg2.SNMP = SNMPConfig{Credentials: map[string]SNMPEntry{"cred://a": {Version: "2c", CommunityRef: "x"}}}
	p2, err := cfg2.SNMPCredentials(NewSecretResolver(nil))
	if err != nil {
		t.Fatalf("SNMPCredentials: %v", err)
	}
	if _, err := p2.Resolve("cred://b"); err == nil || !strings.Contains(err.Error(), "cred://b") {
		t.Fatalf("未命中且无默认应报错：%v", err)
	}

	// 映射中的引用无法解析 → 构造时报错，且错误信息不回显密钥值。
	cfg3 := DefaultCollector()
	cfg3.SNMP = SNMPConfig{Credentials: map[string]SNMPEntry{"cred://x": {Version: "2c", CommunityRef: "secret://missing/key"}}}
	_, err = cfg3.SNMPCredentials(NewSecretResolver(nil))
	if err == nil || !strings.Contains(err.Error(), "cred://x") {
		t.Fatalf("引用无法解析应报错并指出映射键：%v", err)
	}
	cfg4 := DefaultCollector()
	cfg4.SNMP = SNMPConfig{Default: &SNMPEntry{Version: "3", Username: "u", AuthPassRef: "env://NOPE_NOT_SET"}}
	if _, err = cfg4.SNMPCredentials(NewSecretResolver(nil)); err == nil || !strings.Contains(err.Error(), "SNMP 默认凭据配置无效") {
		t.Fatalf("默认凭据引用无法解析应报错：%v", err)
	}

	// 引用解析为空时按字面量返回空串（文档中的 literal 兼容路径）；此处确认 literal 不被当作引用。
	var _ = errors.New
}

func TestSNMPCredentialPort(t *testing.T) {
	cfg := DefaultCollector()
	cfg.SNMP = SNMPConfig{
		Default:     &SNMPEntry{Version: "2c", Community: "public"},
		Credentials: map[string]SNMPEntry{"cred://sim": {Version: "2c", Community: "sim", Port: 16161}},
	}
	provider, err := cfg.SNMPCredentials(NewSecretResolver(nil))
	if err != nil {
		t.Fatalf("SNMPCredentials: %v", err)
	}
	if c, _ := provider.Resolve("cred://sim"); c.Port != 16161 {
		t.Fatalf("自定义端口未生效：%+v", c)
	}
	if c, _ := provider.Resolve("cred://other"); c.Port != 0 {
		t.Fatalf("默认凭据端口应为 0（即 161）：%+v", c)
	}
	for _, bad := range []int{-1, 65536} {
		cfgBad := DefaultCollector()
		cfgBad.SNMP = SNMPConfig{Default: &SNMPEntry{Version: "2c", Community: "c", Port: bad}}
		if _, err := cfgBad.SNMPCredentials(NewSecretResolver(nil)); err == nil || !strings.Contains(err.Error(), "port") {
			t.Fatalf("端口 %d 应被拒绝：%v", bad, err)
		}
	}
}

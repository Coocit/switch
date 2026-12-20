// Package collector 实现采集器运行时：SNMP get / walk / table 作业执行、ICMP / TCP 探测、
// 按档位策略的调度与本地队列投递（见 05 LLD §1.2、§2 与 06 接口设计 §4）。
package collector

import (
	"encoding/hex"
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/gosnmp/gosnmp"

	"github.com/coocit/switch/edge/internal/protocol"
)

// errStopWalk 用于在达到 maxRows 时提前终止 gosnmp 遍历。
var errStopWalk = errors.New("达到 maxRows 上限，停止遍历")

// SNMPValue 为一次 SNMP 读写得到的单个值（OID 不含索引后缀；Index 仅表列返回）。
type SNMPValue struct {
	OID   string
	Index string
	Type  string
	Value any
}

// Credential 为访问设备的 SNMP 凭据（由本地映射解析，禁止写入日志）。
type Credential struct {
	Version     string // "2c"（默认）| "1" | "3"
	Community   string
	Username    string
	AuthProto   string // MD5 | SHA | SHA224 | SHA256 | SHA384 | SHA512
	AuthPass    string
	PrivProto   string // DES | AES | AES192 | AES256 | AES192C | AES256C
	PrivPass    string
	ContextName string
	// Port 为 SNMP 目标 UDP 端口；0 表示标准端口 161（用于非标准端口设备与本机模拟设备）。
	Port int
}

// Redacted 返回可安全写入日志的凭据描述（不含社区串与口令）。
func (c Credential) Redacted() string {
	return fmt.Sprintf("snmp{version=%s,user=%q}", c.Version, c.Username)
}

// CredentialProvider 按 job.credentialRef 解析本地映射的 SNMP 凭据。
type CredentialProvider interface {
	Resolve(ref string) (Credential, error)
}

// CredentialProviderFunc 适配函数为 CredentialProvider。
type CredentialProviderFunc func(ref string) (Credential, error)

// Resolve 实现 CredentialProvider。
func (f CredentialProviderFunc) Resolve(ref string) (Credential, error) { return f(ref) }

// SNMPClient 为单台设备一次作业执行所用的会话（便于用假实现做单元测试）。
type SNMPClient interface {
	// Get 读取一组标量 OID。
	Get(oids []string) ([]SNMPValue, error)
	// Walk 从 rootOID 开始遍历子树，最多返回 maxRows 个值；超出时 truncated 为 true。
	Walk(rootOID string, maxRows int) (values []SNMPValue, truncated bool, err error)
	// Close 释放会话。
	Close() error
}

// SNMPFactory 按目标地址与凭据打开 SNMP 会话。
type SNMPFactory interface {
	Open(target string, cred Credential, timeout time.Duration) (SNMPClient, error)
}

// GoSNMPFactory 为基于 github.com/gosnmp/gosnmp 的真实实现。
type GoSNMPFactory struct{}

// Open 实现 SNMPFactory。
func (GoSNMPFactory) Open(target string, cred Credential, timeout time.Duration) (SNMPClient, error) {
	g, err := BuildGoSNMP(target, cred, timeout)
	if err != nil {
		return nil, err
	}
	if err := g.Connect(); err != nil {
		return nil, fmt.Errorf("连接 SNMP 目标失败：%w", err)
	}
	return &goSNMPClient{g: g, version: g.Version}, nil
}

// snmpPort 返回有效的 SNMP 端口：未配置或越界时使用标准端口 161。
func snmpPort(port int) uint16 {
	if port <= 0 || port > 65535 {
		return 161
	}
	return uint16(port)
}

// BuildGoSNMP 按凭据构造 gosnmp.GoSNMP（不发起网络连接）。
func BuildGoSNMP(target string, cred Credential, timeout time.Duration) (*gosnmp.GoSNMP, error) {
	if strings.TrimSpace(target) == "" {
		return nil, errors.New("SNMP 目标地址不能为空")
	}
	if timeout <= 0 {
		timeout = 3 * time.Second
	}
	g := &gosnmp.GoSNMP{
		Target:  target,
		Port:    snmpPort(cred.Port),
		Timeout: timeout,
		// 重试由作业级 Executor 统一处理，gosnmp 自身不做重试，便于区分每次尝试的结果。
		Retries:        0,
		MaxOids:        gosnmp.MaxOids,
		MaxRepetitions: 20,
	}
	switch strings.ToLower(strings.TrimSpace(cred.Version)) {
	case "", "2", "2c", "v2c":
		g.Version = gosnmp.Version2c
		g.Community = cred.Community
	case "1", "v1":
		g.Version = gosnmp.Version1
		g.Community = cred.Community
	case "3", "v3":
		g.Version = gosnmp.Version3
		g.SecurityModel = gosnmp.UserSecurityModel
		usm := &gosnmp.UsmSecurityParameters{
			UserName:                 cred.Username,
			AuthenticationProtocol:   authProtocol(cred.AuthProto),
			AuthenticationPassphrase: cred.AuthPass,
			PrivacyProtocol:          privProtocol(cred.PrivProto),
			PrivacyPassphrase:        cred.PrivPass,
		}
		g.SecurityParameters = usm
		switch {
		case cred.AuthPass != "" && cred.PrivPass != "":
			g.MsgFlags = gosnmp.AuthPriv
		case cred.AuthPass != "":
			g.MsgFlags = gosnmp.AuthNoPriv
		default:
			g.MsgFlags = gosnmp.NoAuthNoPriv
		}
		g.ContextName = cred.ContextName
	default:
		return nil, fmt.Errorf("不支持的 SNMP 版本：%q", cred.Version)
	}
	return g, nil
}

func authProtocol(name string) gosnmp.SnmpV3AuthProtocol {
	switch strings.ToUpper(strings.TrimSpace(name)) {
	case "MD5":
		return gosnmp.MD5
	case "SHA", "SHA1":
		return gosnmp.SHA
	case "SHA224":
		return gosnmp.SHA224
	case "SHA384":
		return gosnmp.SHA384
	case "SHA512":
		return gosnmp.SHA512
	default:
		return gosnmp.SHA256
	}
}

func privProtocol(name string) gosnmp.SnmpV3PrivProtocol {
	switch strings.ToUpper(strings.TrimSpace(name)) {
	case "DES":
		return gosnmp.DES
	case "AES192":
		return gosnmp.AES192
	case "AES256":
		return gosnmp.AES256
	case "AES192C":
		return gosnmp.AES192C
	case "AES256C":
		return gosnmp.AES256C
	default:
		return gosnmp.AES
	}
}

type goSNMPClient struct {
	g       *gosnmp.GoSNMP
	version gosnmp.SnmpVersion
}

func (c *goSNMPClient) Get(oids []string) ([]SNMPValue, error) {
	if len(oids) == 0 {
		return nil, nil
	}
	packet, err := c.g.Get(oids)
	if err != nil {
		return nil, err
	}
	out := make([]SNMPValue, 0, len(packet.Variables))
	for _, pdu := range packet.Variables {
		if v, ok := MapPDU(pdu, ""); ok {
			out = append(out, v)
		}
	}
	return out, nil
}

func (c *goSNMPClient) Walk(rootOID string, maxRows int) ([]SNMPValue, bool, error) {
	root := strings.TrimPrefix(strings.TrimSpace(rootOID), ".")
	if root == "" {
		return nil, false, errors.New("walk 缺少根 OID")
	}
	if maxRows <= 0 {
		maxRows = 1
	}
	values := make([]SNMPValue, 0, 16)
	truncated := false
	walkFn := func(pdu gosnmp.SnmpPDU) error {
		name := strings.TrimPrefix(pdu.Name, ".")
		if !oidHasPrefix(name, root) {
			return nil
		}
		if len(values) >= maxRows {
			truncated = true
			return errStopWalk
		}
		idx := oidSuffix(root, name)
		if v, ok := MapPDU(pdu, idx); ok {
			values = append(values, v)
		}
		return nil
	}
	var err error
	if c.version == gosnmp.Version1 {
		err = c.g.Walk(root, walkFn)
	} else {
		err = c.g.BulkWalk(root, walkFn)
	}
	if errors.Is(err, errStopWalk) {
		// 达到上限后停止：最后一个触发停止的 PDU 不计入，truncated 已置位。
		return values, truncated, nil
	}
	if err != nil {
		return nil, false, err
	}
	return values, truncated, nil
}

func (c *goSNMPClient) Close() error {
	if c.g == nil || c.g.Conn == nil {
		return nil
	}
	return c.g.Conn.Close()
}

// oidHasPrefix 判断 oid 是否位于 root 子树内（root 本身或其子节点）。
func oidHasPrefix(oid, root string) bool {
	return oid == root || strings.HasPrefix(oid, root+".")
}

// oidSuffix 返回 oid 相对 root 的索引后缀；oid 等于 root 时返回空串。
func oidSuffix(root, oid string) string {
	if oid == root {
		return ""
	}
	return strings.TrimPrefix(oid, root+".")
}

// MapPDU 把 gosnmp 的 PDU 映射为 result/v0 的返回值；无值类型（NoSuchObject 等）返回 ok=false。
// index 为表索引后缀（标量传空串）。
func MapPDU(pdu gosnmp.SnmpPDU, index string) (SNMPValue, bool) {
	v := SNMPValue{OID: strings.TrimPrefix(pdu.Name, "."), Index: index}
	switch pdu.Type {
	case gosnmp.Integer:
		v.Type = "integer"
		v.Value = toInt64(pdu.Value)
	case gosnmp.Counter32:
		v.Type = "counter"
		v.Value = toUint64(pdu.Value)
	case gosnmp.Gauge32:
		v.Type = "gauge"
		v.Value = toUint64(pdu.Value)
	case gosnmp.TimeTicks:
		v.Type = "timeticks"
		v.Value = toUint64(pdu.Value)
	case gosnmp.Counter64:
		v.Type = "counter64"
		v.Value = toUint64(pdu.Value)
	case gosnmp.OctetString:
		v.Type = "string"
		v.Value = renderOctets(pdu.Value)
	case gosnmp.ObjectIdentifier:
		v.Type = "oid"
		if s, ok := pdu.Value.(string); ok {
			v.Value = strings.TrimPrefix(s, ".")
		} else {
			v.Value = strings.TrimPrefix(fmt.Sprint(pdu.Value), ".")
		}
	case gosnmp.IPAddress:
		v.Type = "string"
		v.Value = fmt.Sprint(pdu.Value)
	case gosnmp.OpaqueFloat:
		v.Type = "string"
		v.Value = fmt.Sprint(pdu.Value)
	case gosnmp.OpaqueDouble:
		v.Type = "string"
		v.Value = fmt.Sprint(pdu.Value)
	case gosnmp.Null, gosnmp.NoSuchObject, gosnmp.NoSuchInstance, gosnmp.EndOfMibView:
		return SNMPValue{}, false
	default:
		v.Type = "string"
		v.Value = fmt.Sprint(pdu.Value)
	}
	return v, true
}

func toInt64(v any) int64 {
	switch n := v.(type) {
	case int:
		return int64(n)
	case int8:
		return int64(n)
	case int16:
		return int64(n)
	case int32:
		return int64(n)
	case int64:
		return n
	case uint:
		return int64(n)
	case uint32:
		return int64(n)
	case uint64:
		return int64(n)
	default:
		return 0
	}
}

func toUint64(v any) uint64 {
	switch n := v.(type) {
	case uint:
		return uint64(n)
	case uint8:
		return uint64(n)
	case uint16:
		return uint64(n)
	case uint32:
		return uint64(n)
	case uint64:
		return n
	case int:
		if n < 0 {
			return 0
		}
		return uint64(n)
	case int64:
		if n < 0 {
			return 0
		}
		return uint64(n)
	default:
		return 0
	}
}

// renderOctets 把 OctetString 渲染为字符串：可打印 ASCII 原样输出，否则输出 0x 十六进制。
func renderOctets(v any) string {
	var b []byte
	switch s := v.(type) {
	case []byte:
		b = s
	case string:
		b = []byte(s)
	default:
		return fmt.Sprint(v)
	}
	printable := true
	for _, c := range b {
		if c < 0x20 || c > 0x7e {
			printable = false
			break
		}
	}
	if printable {
		return string(b)
	}
	return "0x" + hex.EncodeToString(b)
}

func toProtocolValues(vals []SNMPValue) []protocol.ResultValue {
	out := make([]protocol.ResultValue, 0, len(vals))
	for _, v := range vals {
		out = append(out, protocol.ResultValue{OID: v.OID, Index: v.Index, Type: v.Type, Value: v.Value})
	}
	return out
}

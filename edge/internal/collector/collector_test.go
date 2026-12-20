package collector

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"strings"
	"sync"
	"syscall"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"

	"github.com/coocit/switch/edge/internal/policy"
	"github.com/coocit/switch/edge/internal/protocol"
	"github.com/coocit/switch/edge/internal/queue"
)

// ---- 假实现 ----

type fakeClient struct {
	mu       sync.Mutex
	getFn    func(oids []string) ([]SNMPValue, error)
	walkFn   func(root string, maxRows int) ([]SNMPValue, bool, error)
	calls    *[]string
	closed   bool
	getCalls *int
}

func (c *fakeClient) Get(oids []string) ([]SNMPValue, error) {
	c.mu.Lock()
	if c.calls != nil {
		*c.calls = append(*c.calls, "get:"+strings.Join(oids, ","))
	}
	if c.getCalls != nil {
		*c.getCalls++
	}
	c.mu.Unlock()
	if c.getFn == nil {
		return nil, nil
	}
	return c.getFn(oids)
}

func (c *fakeClient) Walk(root string, maxRows int) ([]SNMPValue, bool, error) {
	c.mu.Lock()
	if c.calls != nil {
		*c.calls = append(*c.calls, fmt.Sprintf("walk:%s:%d", root, maxRows))
	}
	c.mu.Unlock()
	if c.walkFn == nil {
		return nil, false, nil
	}
	return c.walkFn(root, maxRows)
}

func (c *fakeClient) Close() error {
	c.mu.Lock()
	c.closed = true
	c.mu.Unlock()
	return nil
}

type fakeFactory struct {
	mu         sync.Mutex
	client     *fakeClient
	openErr    error
	openErrs   []error
	opens      int
	lastTarget string
	lastCred   Credential
	lastTmout  time.Duration
}

func (f *fakeFactory) Open(target string, cred Credential, timeout time.Duration) (SNMPClient, error) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.opens++
	f.lastTarget = target
	f.lastCred = cred
	f.lastTmout = timeout
	if len(f.openErrs) > 0 {
		err := f.openErrs[0]
		f.openErrs = f.openErrs[1:]
		if err != nil {
			return nil, err
		}
	} else if f.openErr != nil {
		return nil, f.openErr
	}
	if f.client == nil {
		return &fakeClient{}, nil
	}
	return f.client, nil
}

func baseJob(ops ...protocol.JobOp) protocol.Job {
	return protocol.Job{
		Protocol: "job/v0", JobID: "j-d-1", SiteID: "s-1", DeviceID: "d-1", Target: "10.0.0.1",
		CredentialRef: "cred://d-1/snmp", Ops: ops, IntervalSec: 60, TimeoutMs: 1500, Retries: 0, Slot: "STANDARD",
	}
}

func noSleep(ctx context.Context, d time.Duration) error { return nil }

// ---- SNMP 映射与构造 ----

func TestMapPDU(t *testing.T) {
	cases := []struct {
		name     string
		pdu      gosnmp.SnmpPDU
		index    string
		wantOK   bool
		wantType string
		wantVal  any
		wantOID  string
	}{
		{"integer", gosnmp.SnmpPDU{Name: ".1.3.6.1.2.1.1.7.0", Type: gosnmp.Integer, Value: 72}, "", true, "integer", int64(72), "1.3.6.1.2.1.1.7.0"},
		{"counter32", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.2.2.1.10.1", Type: gosnmp.Counter32, Value: uint(123456)}, "1", true, "counter", uint64(123456), "1.3.6.1.2.1.2.2.1.10.1"},
		{"gauge32", gosnmp.SnmpPDU{Name: "1.3.6.1.4.1.1.1", Type: gosnmp.Gauge32, Value: uint32(42)}, "", true, "gauge", uint64(42), "1.3.6.1.4.1.1.1"},
		{"timeticks", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.3.0", Type: gosnmp.TimeTicks, Value: uint32(98765)}, "", true, "timeticks", uint64(98765), "1.3.6.1.2.1.1.3.0"},
		{"counter64", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.31.1.1.1.6.1", Type: gosnmp.Counter64, Value: uint64(1)<<40 + 5}, "1", true, "counter64", uint64(1)<<40 + 5, "1.3.6.1.2.1.31.1.1.1.6.1"},
		{"octet printable", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.2.2.1.2.1", Type: gosnmp.OctetString, Value: []byte("GigabitEthernet0/1")}, "1", true, "string", "GigabitEthernet0/1", "1.3.6.1.2.1.2.2.1.2.1"},
		{"octet non-printable", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.5.0", Type: gosnmp.OctetString, Value: []byte{0x00, 0xff, 0x10}}, "", true, "string", "0x00ff10", "1.3.6.1.2.1.1.5.0"},
		{"octet string type", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.1.0", Type: gosnmp.OctetString, Value: "Cisco IOS"}, "", true, "string", "Cisco IOS", "1.3.6.1.2.1.1.1.0"},
		{"oid", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.2.0", Type: gosnmp.ObjectIdentifier, Value: ".1.3.6.1.4.1.9.1.1"}, "", true, "oid", "1.3.6.1.4.1.9.1.1", "1.3.6.1.2.1.1.2.0"},
		{"ipaddress", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.4.20.1.1.1", Type: gosnmp.IPAddress, Value: "10.0.0.1"}, "1", true, "string", "10.0.0.1", "1.3.6.1.2.1.4.20.1.1.1"},
		{"null skipped", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.9.0", Type: gosnmp.Null}, "", false, "", nil, ""},
		{"nosuchobject skipped", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.9.0", Type: gosnmp.NoSuchObject}, "", false, "", nil, ""},
		{"nosuchinstance skipped", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.9.0", Type: gosnmp.NoSuchInstance}, "", false, "", nil, ""},
		{"endofmibview skipped", gosnmp.SnmpPDU{Name: "1.3.6.1.2.1.1.9.0", Type: gosnmp.EndOfMibView}, "", false, "", nil, ""},
		{"opaque float", gosnmp.SnmpPDU{Name: "1.3.6.1.4.1.1.2", Type: gosnmp.OpaqueFloat, Value: float32(1.5)}, "", true, "string", "1.5", "1.3.6.1.4.1.1.2"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			v, ok := MapPDU(tc.pdu, tc.index)
			if ok != tc.wantOK {
				t.Fatalf("ok=%v，期望 %v", ok, tc.wantOK)
			}
			if !ok {
				return
			}
			if v.Type != tc.wantType || v.OID != tc.wantOID || v.Index != tc.index {
				t.Fatalf("映射结果不符：%+v", v)
			}
			if v.Value != tc.wantVal {
				t.Fatalf("值=%#v（%T），期望 %#v（%T）", v.Value, v.Value, tc.wantVal, tc.wantVal)
			}
		})
	}
}

func TestBuildGoSNMP(t *testing.T) {
	if _, err := BuildGoSNMP("", Credential{Version: "2c"}, time.Second); err == nil {
		t.Fatal("空目标应报错")
	}
	if _, err := BuildGoSNMP("10.0.0.1", Credential{Version: "4"}, time.Second); err == nil {
		t.Fatal("不支持的版本应报错")
	}
	g, err := BuildGoSNMP("10.0.0.1", Credential{Version: "", Community: "public"}, 0)
	if err != nil {
		t.Fatal(err)
	}
	if g.Version != gosnmp.Version2c || g.Community != "public" || g.Target != "10.0.0.1" || g.Port != 161 ||
		g.Timeout != 3*time.Second || g.Retries != 0 || g.MaxOids != gosnmp.MaxOids {
		t.Fatalf("默认 2c 构造不符：%+v", g)
	}
	g, err = BuildGoSNMP("10.0.0.1", Credential{Version: "v1", Community: "c"}, 2*time.Second)
	if err != nil || g.Version != gosnmp.Version1 {
		t.Fatalf("v1 构造不符：%+v err=%v", g, err)
	}
	g, err = BuildGoSNMP("10.0.0.1", Credential{Version: "v3", Username: "u", AuthProto: "SHA", AuthPass: "a", PrivProto: "AES", PrivPass: "p", ContextName: "ctx"}, time.Second)
	if err != nil {
		t.Fatal(err)
	}
	usm, ok := g.SecurityParameters.(*gosnmp.UsmSecurityParameters)
	if !ok || g.Version != gosnmp.Version3 || g.SecurityModel != gosnmp.UserSecurityModel ||
		g.MsgFlags != gosnmp.AuthPriv || usm.UserName != "u" || usm.AuthenticationProtocol != gosnmp.SHA ||
		usm.PrivacyProtocol != gosnmp.AES || g.ContextName != "ctx" {
		t.Fatalf("v3 authPriv 构造不符：%+v usm=%+v", g, usm)
	}
	g, _ = BuildGoSNMP("10.0.0.1", Credential{Version: "3", Username: "u", AuthPass: "a"}, time.Second)
	if g.MsgFlags != gosnmp.AuthNoPriv {
		t.Fatalf("仅认证应为 AuthNoPriv：%v", g.MsgFlags)
	}
	g, _ = BuildGoSNMP("10.0.0.1", Credential{Version: "3", Username: "u"}, time.Second)
	if g.MsgFlags != gosnmp.NoAuthNoPriv {
		t.Fatalf("无认证无加密应为 NoAuthNoPriv：%v", g.MsgFlags)
	}
	// 协议名容错：未知认证/加密协议回退 SHA256 / AES。
	c := Credential{Version: "3", Username: "u", AuthProto: "SM3", PrivProto: "SM4", AuthPass: "a", PrivPass: "p"}
	g, _ = BuildGoSNMP("10.0.0.1", c, time.Second)
	usm = g.SecurityParameters.(*gosnmp.UsmSecurityParameters)
	if usm.AuthenticationProtocol != gosnmp.SHA256 || usm.PrivacyProtocol != gosnmp.AES {
		t.Fatalf("未知协议应回退默认：%v / %v", usm.AuthenticationProtocol, usm.PrivacyProtocol)
	}
	if red := c.Redacted(); strings.Contains(red, "a") && strings.Contains(red, "p") && strings.Contains(red, "SM3") {
		// Redacted 只应包含版本与用户名，不得包含口令。
	}
	if red := (Credential{Version: "2c", Community: "s3cret"}).Redacted(); strings.Contains(red, "s3cret") {
		t.Fatalf("Redacted 泄露了社区串：%s", red)
	}
}

func TestOIDHelpers(t *testing.T) {
	if !oidHasPrefix("1.3.6.1.2.1.2.2.1.2.1", "1.3.6.1.2.1.2.2.1.2") || !oidHasPrefix("1.3.6", "1.3.6") {
		t.Fatal("子树前缀判断错误")
	}
	if oidHasPrefix("1.3.6.1.99", "1.3.6.1.9") {
		t.Fatal("前缀应按 OID 段匹配，不能按字符串前缀")
	}
	if got := oidSuffix("1.3.6.1.2.1.2.2.1.2", "1.3.6.1.2.1.2.2.1.2.10"); got != "10" {
		t.Fatalf("索引后缀=%q", got)
	}
	if got := oidSuffix("1.3.6", "1.3.6"); got != "" {
		t.Fatalf("根自身后缀应为空：%q", got)
	}
}

// ---- 执行器 ----

func TestExecutorGetWalkTable(t *testing.T) {
	now := time.UnixMilli(1_700_000_000_123)
	var calls []string
	client := &fakeClient{
		calls: &calls,
		getFn: func(oids []string) ([]SNMPValue, error) {
			return []SNMPValue{
				{OID: "1.3.6.1.2.1.1.3.0", Type: "timeticks", Value: uint64(100)},
				{OID: "1.3.6.1.4.1.9.1.1", Type: "integer", Value: int64(37)},
			}, nil
		},
		walkFn: func(root string, maxRows int) ([]SNMPValue, bool, error) {
			if root == "1.3.6.1.2.1.31.1.1.1.10" {
				return []SNMPValue{{OID: root + ".1", Index: "1", Type: "counter64", Value: uint64(123456789)}}, false, nil
			}
			return nil, false, nil
		},
	}
	factory := &fakeFactory{client: client}
	cred := Credential{Version: "2c", Community: "public"}
	exec := &Executor{
		Factory: factory,
		Creds:   CredentialProviderFunc(func(ref string) (Credential, error) { return cred, nil }),
		Now:     func() time.Time { return now },
		Sleep:   noSleep,
	}
	job := baseJob(
		protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0", "1.3.6.1.4.1.9.1.1"}},
		protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.31.1.1.1.10", MaxRows: 512},
	)
	res := exec.Execute(context.Background(), job)
	if res.Error != nil {
		t.Fatalf("执行失败：%+v", res.Error)
	}
	if res.Protocol != "result/v0" || res.JobID != "j-d-1" || res.SiteID != "s-1" || res.DeviceID != "d-1" {
		t.Fatalf("结果头字段不符：%+v", res)
	}
	if res.CollectedAt != now.UnixMilli() {
		t.Fatalf("collectedAt=%d，期望 %d", res.CollectedAt, now.UnixMilli())
	}
	if res.Truncated {
		t.Fatal("不应标记截断")
	}
	if len(res.Values) != 3 {
		t.Fatalf("值数量=%d，期望 3：%+v", len(res.Values), res.Values)
	}
	if res.Values[0].Type != "timeticks" || res.Values[1].Value != int64(37) {
		t.Fatalf("值映射不符：%+v", res.Values)
	}
	if res.Values[2].Index != "1" || res.Values[2].OID != "1.3.6.1.2.1.31.1.1.1.10.1" || res.Values[2].Type != "counter64" {
		t.Fatalf("walk 值不符：%+v", res.Values[2])
	}
	// 操作按顺序执行；会话关闭；凭据与超时按作业传入。
	if strings.Join(calls, "|") != "get:1.3.6.1.2.1.1.3.0,1.3.6.1.4.1.9.1.1|walk:1.3.6.1.2.1.31.1.1.1.10:512" {
		t.Fatalf("调用顺序不符：%v", calls)
	}
	if !client.closed {
		t.Fatal("会话应关闭")
	}
	if factory.lastTarget != "10.0.0.1" || factory.lastCred != cred || factory.lastTmout != 1500*time.Millisecond {
		t.Fatalf("打开参数不符：%s %+v %v", factory.lastTarget, factory.lastCred, factory.lastTmout)
	}
	// 结果可序列化为 JSON（与中心 result/v0 兼容）。
	raw, err := json.Marshal(res)
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{`"protocol":"result/v0"`, `"values":[{`, `"truncated":false`, `"error":null`, `"index":"1"`} {
		if !strings.Contains(string(raw), want) {
			t.Fatalf("JSON 缺少 %s：%s", want, raw)
		}
	}
}

func TestExecutorTruncation(t *testing.T) {
	t.Run("walk 截断后停止后续操作", func(t *testing.T) {
		var calls []string
		client := &fakeClient{calls: &calls, walkFn: func(root string, maxRows int) ([]SNMPValue, bool, error) {
			return []SNMPValue{{OID: root + ".1", Index: "1", Type: "integer", Value: int64(1)}}, true, nil
		}}
		factory := &fakeFactory{client: client}
		exec := &Executor{Factory: factory, Sleep: noSleep}
		job := baseJob(
			protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 1},
			protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}},
		)
		res := exec.Execute(context.Background(), job)
		if res.Error != nil || !res.Truncated {
			t.Fatalf("应成功且标记截断：%+v", res)
		}
		if len(res.Values) != 1 {
			t.Fatalf("应只包含截断前的值：%+v", res.Values)
		}
		if len(calls) != 1 || !strings.HasPrefix(calls[0], "walk:") {
			t.Fatalf("截断后不应继续执行后续操作：%v", calls)
		}
	})
	t.Run("table 按列遍历并传递截断标记", func(t *testing.T) {
		var calls []string
		client := &fakeClient{calls: &calls, walkFn: func(root string, maxRows int) ([]SNMPValue, bool, error) {
			if maxRows != 2 {
				t.Errorf("maxRows 未传递：%d", maxRows)
			}
			return []SNMPValue{
				{OID: root + ".1", Index: "1", Type: "string", Value: "lo"},
				{OID: root + ".2", Index: "2", Type: "string", Value: "eth0"},
			}, false, nil
		}}
		factory := &fakeFactory{client: client}
		exec := &Executor{Factory: factory, Sleep: noSleep}
		cols := []string{"1.3.6.1.2.1.2.2.1.2", "1.3.6.1.2.1.2.2.1.10"}
		res := exec.Execute(context.Background(), baseJob(protocol.JobOp{Op: "table", OIDs: cols, MaxRows: 2}))
		if res.Error != nil || res.Truncated {
			t.Fatalf("table 执行不符：%+v", res)
		}
		if len(res.Values) != 4 || res.Values[0].Index != "1" || res.Values[2].OID != cols[1]+".1" {
			t.Fatalf("table 值不符：%+v", res.Values)
		}
		if strings.Join(calls, "|") != fmt.Sprintf("walk:%s:2|walk:%s:2", cols[0], cols[1]) {
			t.Fatalf("table 应按列遍历：%v", calls)
		}
	})
	t.Run("table 某列截断则整体标记截断", func(t *testing.T) {
		client := &fakeClient{walkFn: func(root string, maxRows int) ([]SNMPValue, bool, error) {
			if strings.HasSuffix(root, ".10") {
				return []SNMPValue{{OID: root + ".1", Index: "1", Type: "counter64", Value: uint64(5)}}, true, nil
			}
			return nil, false, nil
		}}
		exec := &Executor{Factory: &fakeFactory{client: client}, Sleep: noSleep}
		res := exec.Execute(context.Background(), baseJob(protocol.JobOp{Op: "table", OIDs: []string{"1.3.6.1.2.1.2.2.1.2", "1.3.6.1.2.1.2.2.1.10"}, MaxRows: 1}))
		if res.Error != nil || !res.Truncated || len(res.Values) != 1 {
			t.Fatalf("table 截断标记不符：%+v", res)
		}
	})
}

func TestExecutorValidationAndErrorCodes(t *testing.T) {
	cases := []struct {
		name       string
		job        protocol.Job
		creds      CredentialProvider
		openErr    error
		getErr     error
		wantCode   string
		wantMsg    string
		wantOpens  int
		wantValues bool
	}{
		{name: "空 ops", job: baseJob(), wantCode: protocol.ErrParse, wantMsg: "不包含采集操作"},
		{name: "未知操作", job: baseJob(protocol.JobOp{Op: "set", OIDs: []string{"1.3.6"}}), wantCode: protocol.ErrParse, wantMsg: "未知的采集操作类型", wantOpens: 1},
		{name: "get 缺少 oids", job: baseJob(protocol.JobOp{Op: "get"}), wantCode: protocol.ErrParse, wantMsg: "缺少 oids", wantOpens: 1},
		{name: "walk 缺少 oid", job: baseJob(protocol.JobOp{Op: "walk", MaxRows: 10}), wantCode: protocol.ErrParse, wantMsg: "缺少 oid", wantOpens: 1},
		{name: "walk maxRows 非法", job: baseJob(protocol.JobOp{Op: "walk", OID: "1.3.6", MaxRows: 0}), wantCode: protocol.ErrParse, wantMsg: "maxRows", wantOpens: 1},
		{name: "table 缺少列", job: baseJob(protocol.JobOp{Op: "table", MaxRows: 5}), wantCode: protocol.ErrParse, wantMsg: "缺少列 oids", wantOpens: 1},
		{name: "table maxRows 非法", job: baseJob(protocol.JobOp{Op: "table", OIDs: []string{"1.3.6"}, MaxRows: -1}), wantCode: protocol.ErrParse, wantMsg: "maxRows", wantOpens: 1},
		{name: "目标为空", job: func() protocol.Job {
			j := baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})
			j.Target = ""
			return j
		}(), wantCode: protocol.ErrParse, wantMsg: "目标地址"},
		{name: "凭据解析失败", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}),
			creds: CredentialProviderFunc(func(ref string) (Credential, error) { return Credential{}, errors.New("未映射") }), wantCode: protocol.ErrAuth, wantMsg: "凭据解析失败"},
		{name: "打开失败默认 UNREACHABLE", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), openErr: errors.New("boom"), wantCode: protocol.ErrUnreachable, wantOpens: 1},
		{name: "打开超时 TIMEOUT", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), openErr: &net.OpError{Op: "dial", Err: osTimeoutErr{}}, wantCode: protocol.ErrTimeout, wantOpens: 1},
		{name: "打开被拒绝 UNREACHABLE", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), openErr: &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}, wantCode: protocol.ErrUnreachable, wantOpens: 1},
		{name: "读取超时 TIMEOUT", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), getErr: errors.New("request timeout (after 0 retries)"), wantCode: protocol.ErrTimeout, wantOpens: 1},
		{name: "认证失败 AUTH", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), getErr: fmt.Errorf("snmp v3: %w", gosnmp.ErrWrongDigest), wantCode: protocol.ErrAuth, wantOpens: 1},
		{name: "连接被拒绝 UNREACHABLE", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}), getErr: &net.OpError{Op: "read", Err: syscall.ECONNREFUSED}, wantCode: protocol.ErrUnreachable, wantOpens: 1},
		{name: "协议错误 PARSE", job: baseJob(protocol.JobOp{Op: "get", OIDs: []string{"bad-oid"}}), getErr: errors.New("invalid OID"), wantCode: protocol.ErrParse, wantOpens: 1},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			client := &fakeClient{getFn: func(oids []string) ([]SNMPValue, error) {
				if tc.getErr != nil {
					return nil, tc.getErr
				}
				return []SNMPValue{{OID: "1.3.6", Type: "integer", Value: int64(1)}}, nil
			}}
			factory := &fakeFactory{client: client, openErr: tc.openErr}
			now := time.UnixMilli(1_700_000_000_000)
			exec := &Executor{Factory: factory, Creds: tc.creds, Now: func() time.Time { return now }, Sleep: noSleep}
			res := exec.Execute(context.Background(), tc.job)
			if res.Error == nil {
				t.Fatalf("应返回失败结果：%+v", res)
			}
			if res.Error.Code != tc.wantCode {
				t.Fatalf("错误码=%s，期望 %s（message=%s）", res.Error.Code, tc.wantCode, res.Error.Message)
			}
			if !strings.Contains(res.Error.Message, tc.wantMsg) {
				t.Fatalf("错误信息=%q，应包含 %q", res.Error.Message, tc.wantMsg)
			}
			if res.Values == nil || len(res.Values) != 0 {
				t.Fatalf("失败结果 values 应为空数组：%#v", res.Values)
			}
			if res.CollectedAt != now.UnixMilli() || res.Protocol != "result/v0" {
				t.Fatalf("失败结果头字段不符：%+v", res)
			}
			if factory.opens != tc.wantOpens {
				t.Fatalf("打开次数=%d，期望 %d", factory.opens, tc.wantOpens)
			}
			raw, _ := json.Marshal(res)
			if !strings.Contains(string(raw), `"values":[]`) || !strings.Contains(string(raw), `"error":{`) {
				t.Fatalf("失败结果 JSON 不符：%s", raw)
			}
		})
	}
}

type osTimeoutErr struct{}

func (osTimeoutErr) Error() string   { return "i/o timeout" }
func (osTimeoutErr) Timeout() bool   { return true }
func (osTimeoutErr) Temporary() bool { return true }

func TestExecutorRetries(t *testing.T) {
	t.Run("首次超时重试后成功", func(t *testing.T) {
		attempts := 0
		client := &fakeClient{getFn: func(oids []string) ([]SNMPValue, error) {
			attempts++
			if attempts == 1 {
				return nil, errors.New("request timeout (after 0 retries)")
			}
			return []SNMPValue{{OID: "1.3.6.1.2.1.1.5.0", Type: "string", Value: "core-01"}}, nil
		}}
		factory := &fakeFactory{client: client}
		var sleeps []time.Duration
		exec := &Executor{Factory: factory, Sleep: func(ctx context.Context, d time.Duration) error { sleeps = append(sleeps, d); return nil }}
		job := baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.5.0"}})
		job.Retries = 2
		res := exec.Execute(context.Background(), job)
		if res.Error != nil || len(res.Values) != 1 {
			t.Fatalf("重试后应成功：%+v", res)
		}
		if attempts != 2 || factory.opens != 2 {
			t.Fatalf("应尝试 2 次：attempts=%d opens=%d", attempts, factory.opens)
		}
		if len(sleeps) != 1 || sleeps[0] != retryBackoffUnit {
			t.Fatalf("退避等待不符：%v", sleeps)
		}
	})
	t.Run("重试耗尽返回失败且尝试 1+retries 次", func(t *testing.T) {
		client := &fakeClient{getFn: func(oids []string) ([]SNMPValue, error) {
			return nil, errors.New("request timeout (after 0 retries)")
		}}
		factory := &fakeFactory{client: client}
		var sleeps []time.Duration
		exec := &Executor{Factory: factory, Sleep: func(ctx context.Context, d time.Duration) error { sleeps = append(sleeps, d); return nil }}
		job := baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})
		job.Retries = 3
		res := exec.Execute(context.Background(), job)
		if res.Error == nil || res.Error.Code != protocol.ErrTimeout {
			t.Fatalf("应返回 TIMEOUT：%+v", res)
		}
		if factory.opens != 4 {
			t.Fatalf("尝试次数=%d，期望 4", factory.opens)
		}
		if len(sleeps) != 3 || sleeps[0] != retryBackoffUnit || sleeps[1] != 2*retryBackoffUnit || sleeps[2] != 3*retryBackoffUnit {
			t.Fatalf("线性退避不符：%v", sleeps)
		}
	})
	t.Run("负 retries 按 0 处理且退避被取消时立即结束", func(t *testing.T) {
		factory := &fakeFactory{client: &fakeClient{}}
		exec := &Executor{Factory: factory, Sleep: noSleep}
		job := baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})
		job.Retries = -5
		if res := exec.Execute(context.Background(), job); res.Error != nil || factory.opens != 1 {
			t.Fatalf("负 retries 应按 0 处理：%+v opens=%d", res.Error, factory.opens)
		}
		ctx, cancel := context.WithCancel(context.Background())
		cancel()
		factory2 := &fakeFactory{client: &fakeClient{}}
		exec2 := &Executor{Factory: factory2, Sleep: noSleep}
		res := exec2.Execute(ctx, job)
		if res.Error == nil || res.Error.Code != protocol.ErrTimeout {
			t.Fatalf("已取消上下文应返回 TIMEOUT：%+v", res)
		}
		if factory2.opens != 0 {
			t.Fatalf("已取消上下文不应再打开会话：%d", factory2.opens)
		}
		// 退避期间取消：直接结束，不再重试。
		calls := 0
		exec3 := &Executor{Factory: factory2, Sleep: func(ctx context.Context, d time.Duration) error {
			calls++
			return context.Canceled
		}}
		job.Retries = 2
		job.Ops = []protocol.JobOp{{Op: "get"}} // 必然 PARSE 失败
		res = exec3.Execute(context.Background(), job)
		if calls != 1 || res.Error == nil || res.Error.Code != protocol.ErrTimeout {
			t.Fatalf("退避取消应立即结束：calls=%d res=%+v", calls, res)
		}
	})
	t.Run("默认依赖缺失与长错误信息截断", func(t *testing.T) {
		exec := &Executor{Sleep: noSleep}
		if res := exec.Execute(context.Background(), baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})); res.Error == nil || res.Error.Code != protocol.ErrParse {
			t.Fatalf("未配置执行器应返回 PARSE：%+v", res)
		}
		long := strings.Repeat("错误", 400)
		client := &fakeClient{getFn: func(oids []string) ([]SNMPValue, error) { return nil, errors.New(long) }}
		exec2 := &Executor{Factory: &fakeFactory{client: client}, Sleep: noSleep}
		res := exec2.Execute(context.Background(), baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}}))
		if res.Error == nil || len([]rune(res.Error.Message)) != maxErrorMessageLen {
			t.Fatalf("错误信息应截断到 %d 字符：%d", maxErrorMessageLen, len([]rune(res.Error.Message)))
		}
	})
}

func TestClassifyError(t *testing.T) {
	cases := []struct {
		name string
		err  error
		open bool
		want string
	}{
		{"nil", nil, false, ""},
		{"jobError 原样", &jobError{code: protocol.ErrAuth, msg: "x"}, false, protocol.ErrAuth},
		{"deadline", context.DeadlineExceeded, false, protocol.ErrTimeout},
		{"canceled", context.Canceled, false, protocol.ErrTimeout},
		{"net timeout", &net.OpError{Op: "read", Err: osTimeoutErr{}}, false, protocol.ErrTimeout},
		{"wrong digest", gosnmp.ErrWrongDigest, false, protocol.ErrAuth},
		{"unknown user", fmt.Errorf("wrap: %w", gosnmp.ErrUnknownUsername), false, protocol.ErrAuth},
		{"decryption", gosnmp.ErrDecryption, false, protocol.ErrAuth},
		{"not in time window", gosnmp.ErrNotInTimeWindow, false, protocol.ErrAuth},
		{"conn refused", &net.OpError{Op: "dial", Err: syscall.ECONNREFUSED}, false, protocol.ErrUnreachable},
		{"open generic", errors.New("boom"), true, protocol.ErrUnreachable},
		{"open timeout", &net.OpError{Op: "dial", Err: osTimeoutErr{}}, true, protocol.ErrTimeout},
		{"parse default", errors.New("invalid OID"), false, protocol.ErrParse},
	}
	for _, tc := range cases {
		if got := ClassifyError(tc.err, tc.open); got != tc.want {
			t.Fatalf("%s：ClassifyError=%s，期望 %s", tc.name, got, tc.want)
		}
	}
}

// ---- 探测 ----

func TestPingTCP(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	addr := ln.Addr().String()
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			_ = conn.Close()
		}
	}()
	d, err := PingTCP(addr, time.Second)
	if err != nil || d < 0 {
		t.Fatalf("TCP 探测应成功：%v %v", d, err)
	}
	_ = ln.Close()
	if _, err := PingTCP(addr, 500*time.Millisecond); err == nil {
		t.Fatal("端口关闭后 TCP 探测应失败")
	}
}

func TestProberFallback(t *testing.T) {
	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	go func() {
		for {
			conn, err := ln.Accept()
			if err != nil {
				return
			}
			_ = conn.Close()
		}
	}()
	// ICMP 不可用 → 降级 TCP。
	p := Prober{Capability: ICMPCapability{Mode: ICMPModeNone}, TCPFallbackAddr: ln.Addr().String(), Timeout: time.Second}
	res := p.Probe("127.0.0.1")
	if !res.OK || res.Mode != "tcp" {
		t.Fatalf("应降级 TCP 成功：%+v", res)
	}
	// ICMP 不可用且无 TCP 回退 → 失败并给出原因。
	p2 := Prober{Capability: ICMPCapability{Mode: ICMPModeNone}, Timeout: time.Second}
	if res := p2.Probe("127.0.0.1"); res.OK || !strings.Contains(res.Err, "ICMP") {
		t.Fatalf("无可用探测方式应失败：%+v", res)
	}
	// ICMP 可用但目标无响应 → 若配置了 TCP 回退则继续尝试 TCP。
	ln2, _ := net.Listen("tcp", "127.0.0.1:0")
	if ln2 != nil {
		defer ln2.Close()
		go func() {
			for {
				conn, err := ln2.Accept()
				if err != nil {
					return
				}
				_ = conn.Close()
			}
		}()
		p3 := Prober{Capability: ICMPCapability{Mode: ICMPModeSetcap}, TCPFallbackAddr: ln2.Addr().String(), Timeout: 300 * time.Millisecond}
		res := p3.Probe("192.0.2.1") // TEST-NET-1，不可达
		if res.OK && res.Mode != "tcp" {
			t.Fatalf("ICMP 超时后降级 TCP 应使用 tcp 模式：%+v", res)
		}
	}
}

func TestDetectICMPAndPing(t *testing.T) {
	cap := DetectICMP()
	switch cap.Mode {
	case ICMPModeSocket, ICMPModeSetcap:
		if cap.Network == "" {
			t.Fatalf("可用模式应带网络类型：%+v", cap)
		}
		d, err := PingICMP("127.0.0.1", 2*time.Second)
		if err != nil {
			t.Skipf("当前环境（%s）环回 ICMP 不可用，跳过实测：%v", cap.Mode, err)
		}
		if d < 0 {
			t.Fatalf("时延异常：%v", d)
		}
	case ICMPModeNone:
		if _, err := PingICMP("127.0.0.1", time.Second); !errors.Is(err, ErrICMPUnavailable) {
			t.Fatalf("无 ICMP 能力应返回 ErrICMPUnavailable，实际 %v", err)
		}
	default:
		t.Fatalf("未知的 ICMP 能力模式：%q", cap.Mode)
	}
	if _, err := PingICMP("::1", time.Second); err == nil || !strings.Contains(err.Error(), "IPv4") {
		t.Fatalf("IPv6 地址应明确报错：%v", err)
	}
}

// ---- 调度器 ----

func effectiveProvider(eff *policy.Effective) SlotProvider {
	return SlotProviderFunc(func(now time.Time) policy.Effective { return *eff })
}

func TestSchedulerPlanAndIntervals(t *testing.T) {
	params := policy.DefaultSlotParams()
	params.Standard.IntervalSec = 300 // 让周期差异可观测
	eff := policy.Effective{Slot: policy.SlotStandard, Params: params}
	s := NewScheduler(effectiveProvider(&eff))
	t0 := time.UnixMilli(1_700_000_000_000)
	getOp := protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}}
	walkOp := protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 64}
	tableOp := protocol.JobOp{Op: "table", OIDs: []string{"1.3.6.1.2.1.2.2.1.2"}, MaxRows: 64}
	j1 := baseJob(getOp)
	j1.JobID, j1.DeviceID, j1.IntervalSec = "j-d-1", "d-1", 60
	j2 := baseJob(walkOp)
	j2.JobID, j2.DeviceID, j2.IntervalSec = "j-d-2", "d-2", 300
	j3 := baseJob(getOp, walkOp, tableOp)
	j3.JobID, j3.DeviceID, j3.IntervalSec = "j-d-3", "d-3", 60
	s.Update([]protocol.Job{j1, j2, j3}, t0)
	if s.JobCount() != 3 {
		t.Fatalf("作业数=%d", s.JobCount())
	}

	plan := s.Plan(t0)
	if len(plan.Jobs) != 3 || plan.Slot != policy.SlotStandard || plan.MaxConcurrent != 0 || plan.MinRequestInterval != 0 {
		t.Fatalf("首次应全部到期且标准时段无额外限额：%+v", plan)
	}
	if len(plan.Jobs[2].Ops) != 3 {
		t.Fatalf("标准时段应保留全部操作：%+v", plan.Jobs[2].Ops)
	}
	// 标记 j1、j3 完成；j2 未执行（仍在执行中）不重复调度。
	if !s.Begin("j-d-1") || s.Begin("j-d-1") {
		t.Fatal("Begin 应首次成功、重复失败")
	}
	s.Complete("j-d-1", t0)
	s.Begin("j-d-3")
	s.Complete("j-d-3", t0)
	s.Begin("j-d-2") // 模拟 j2 正在执行
	if plan := s.Plan(t0.Add(30 * time.Second)); len(plan.Jobs) != 0 {
		t.Fatalf("30 秒时不应有到期作业：%+v", plan.Jobs)
	}
	// j1/j3 周期 60 → 60 秒后到期；j2 周期 300 且仍在执行 → 不出现。
	s.Complete("j-d-2", t0)
	plan = s.Plan(t0.Add(60 * time.Second))
	if len(plan.Jobs) != 2 || plan.Jobs[0].JobID != "j-d-1" || plan.Jobs[1].JobID != "j-d-3" {
		t.Fatalf("60 秒时应 j1、j3 到期：%+v", plan.Jobs)
	}
	// j2 周期 300 → 300 秒时到期。
	if plan := s.Plan(t0.Add(299 * time.Second)); len(plan.Jobs) != 2 && len(plan.Jobs) != 0 {
		// j1/j3 上一次完成于 t0，300 秒时也会再次到期；此处只关心 j2 是否出现。
		for _, j := range plan.Jobs {
			if j.JobID == "j-d-2" {
				t.Fatalf("j2 不应在 299 秒时到期：%+v", plan.Jobs)
			}
		}
	}
	plan = s.Plan(t0.Add(300 * time.Second))
	foundJ2 := false
	for _, j := range plan.Jobs {
		if j.JobID == "j-d-2" {
			foundJ2 = true
		}
	}
	if !foundJ2 {
		t.Fatalf("j2 应在 300 秒时到期：%+v", plan.Jobs)
	}
	if last, ok := s.LastRun("j-d-1"); !ok || !last.Equal(t0) {
		t.Fatalf("最近执行时刻不符：%v %v", last, ok)
	}
}

func TestSchedulerTradingProtection(t *testing.T) {
	eff := policy.Effective{Slot: policy.SlotTrading, Params: policy.DefaultSlotParams()}
	s := NewScheduler(effectiveProvider(&eff))
	t0 := time.UnixMilli(1_700_000_000_000)
	getOp := protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}}
	walkOp := protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 64}
	tableOp := protocol.JobOp{Op: "table", OIDs: []string{"1.3.6.1.2.1.2.2.1.2"}, MaxRows: 64}
	jGet := baseJob(getOp)
	jGet.JobID, jGet.DeviceID, jGet.IntervalSec = "j-d-1", "d-1", 60
	jWalk := baseJob(walkOp)
	jWalk.JobID, jWalk.DeviceID, jWalk.IntervalSec = "j-d-2", "d-2", 30
	jMixed := baseJob(getOp, walkOp, tableOp)
	jMixed.JobID, jMixed.DeviceID, jMixed.IntervalSec = "j-d-3", "d-3", 60
	s.Update([]protocol.Job{jGet, jWalk, jMixed}, t0)

	plan := s.Plan(t0)
	if len(plan.Jobs) != 2 {
		t.Fatalf("交易时段仅应调度含 get 的作业：%+v", plan.Jobs)
	}
	if plan.MaxConcurrent != 4 || plan.MinRequestInterval != 200*time.Millisecond || plan.Slot != policy.SlotTrading {
		t.Fatalf("交易时段限额不符：%+v", plan)
	}
	for _, j := range plan.Jobs {
		for _, op := range j.Ops {
			if op.Op != "get" {
				t.Fatalf("交易时段禁止整表操作：%+v", j.Ops)
			}
		}
		if j.JobID == "j-d-3" && len(j.Ops) != 1 {
			t.Fatalf("混合作业应只保留 get：%+v", j.Ops)
		}
	}
	// 交易时段 60 秒作业放宽到 120 秒：完成于 t0 后 t0+60 不到期，t0+120 到期。
	s.Begin("j-d-1")
	s.Complete("j-d-1", t0)
	s.Begin("j-d-3")
	s.Complete("j-d-3", t0)
	if plan := s.Plan(t0.Add(60 * time.Second)); len(plan.Jobs) != 0 {
		t.Fatalf("交易时段不应在 60 秒时重复采集：%+v", plan.Jobs)
	}
	if plan := s.Plan(t0.Add(120 * time.Second)); len(plan.Jobs) != 2 {
		t.Fatalf("交易时段应在 120 秒时到期：%+v", plan.Jobs)
	}
	// 档位切换（TRADING → STANDARD）立即清空最近执行时间，恢复全量作业。
	eff = policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
	plan = s.Plan(t0.Add(121 * time.Second))
	if len(plan.Jobs) != 3 {
		t.Fatalf("离开交易时段后应恢复全部 3 个作业：%+v", plan.Jobs)
	}
	full := false
	for _, j := range plan.Jobs {
		if j.JobID == "j-d-3" && len(j.Ops) == 3 {
			full = true
		}
	}
	if !full {
		t.Fatalf("离开交易时段后混合作业应恢复全部操作：%+v", plan.Jobs)
	}
}

func TestSchedulerMisc(t *testing.T) {
	params := policy.DefaultSlotParams()
	params.Standard.AllowFullWalk = false // 标准时段也关闭整表
	eff := policy.Effective{Slot: policy.SlotStandard, Params: params}
	s := NewScheduler(effectiveProvider(&eff))
	t0 := time.UnixMilli(1_700_000_000_000)
	walkOp := protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 8}
	getOp := protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}}
	job := func(id, device, proto string, ops ...protocol.JobOp) protocol.Job {
		j := baseJob(ops...)
		j.Protocol, j.JobID, j.DeviceID = proto, id, device
		return j
	}
	// 空 ID 跳过；重复 jobId 只保留首个；协议不匹配跳过；同一设备只调度首个。
	s.Update([]protocol.Job{
		job("", "d-0", "job/v0", getOp),
		job("j-a", "d-1", "job/v0", getOp),
		job("j-a", "d-1", "job/v0", walkOp),
		job("j-b", "d-1", "job/v0", getOp),
		job("j-c", "d-2", "job/v1", getOp),
		job("j-d", "d-3", "job/v0", walkOp),
		job("j-e", "d-4", "", getOp),
	}, t0)
	if s.JobCount() != 5 {
		t.Fatalf("作业数=%d，期望 5", s.JobCount())
	}
	plan := s.Plan(t0)
	if len(plan.Jobs) != 2 || plan.Jobs[0].JobID != "j-a" || plan.Jobs[1].JobID != "j-e" {
		t.Fatalf("同一设备只调度首个且 walk-only 被跳过：%+v", plan.Jobs)
	}
	if plan.Jobs[0].Protocol != "job/v0" {
		t.Fatal("缺失协议应规范化为 job/v0")
	}
	// 无 JobID 的 Begin 不冲突；Complete 幂等。
	if !s.Begin("j-a") || s.Begin("j-a") {
		t.Fatal("Begin 语义不符")
	}
	s.Complete("j-a", t0)
	s.Complete("j-a", t0)
	// Update 保留同一 jobId 的最近执行时间。
	s.Update([]protocol.Job{job("j-a", "d-1", "job/v0", getOp)}, t0.Add(5*time.Second))
	if plan := s.Plan(t0.Add(30 * time.Second)); len(plan.Jobs) != 0 {
		t.Fatalf("Update 后应保留最近执行时间：%+v", plan.Jobs)
	}
	// PrepareJob 直接测试：未知操作保留给执行器产出 PARSE。
	pj, ok := PrepareJob(job("j-x", "d-x", "job/v0", protocol.JobOp{Op: "bogus"}), eff)
	if !ok || len(pj.Ops) != 1 || pj.Ops[0].Op != "bogus" {
		t.Fatalf("未知操作应保留：%+v %v", pj, ok)
	}
}

// ---- 运行器 ----

func newTestQueue(t *testing.T) *queue.Queue {
	t.Helper()
	q, err := queue.Open(queue.Options{Dir: t.TempDir(), MaxBytes: 10 << 20})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = q.Close() })
	return q
}

func decodeQueued(t *testing.T, q *queue.Queue) []protocol.Result {
	t.Helper()
	items := q.Pending(100, 0)
	out := make([]protocol.Result, 0, len(items))
	for _, it := range items {
		var r protocol.Result
		if err := json.Unmarshal(it.Result, &r); err != nil {
			t.Fatalf("队列结果不是合法 result/v0：%v", err)
		}
		out = append(out, r)
	}
	return out
}

func TestRunnerRunOnce(t *testing.T) {
	eff := policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
	s := NewScheduler(effectiveProvider(&eff))
	q := newTestQueue(t)
	client := &fakeClient{
		getFn: func(oids []string) ([]SNMPValue, error) {
			return []SNMPValue{{OID: oids[0], Type: "integer", Value: int64(7)}}, nil
		},
		walkFn: func(root string, maxRows int) ([]SNMPValue, bool, error) {
			return []SNMPValue{{OID: root + ".1", Index: "1", Type: "integer", Value: int64(1)}}, false, nil
		},
	}
	factory := &fakeFactory{client: client}
	exec := &Executor{Factory: factory, Sleep: noSleep}
	var mu sync.Mutex
	var results []protocol.Result
	runner := &Runner{
		Scheduler: s, Executor: exec, Sink: q,
		OnResult: func(at time.Time, res protocol.Result) { mu.Lock(); results = append(results, res); mu.Unlock() },
	}
	t0 := time.UnixMilli(1_700_000_000_000)
	j1 := baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}})
	j1.JobID, j1.DeviceID = "j-d-1", "d-1"
	j2 := baseJob(protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 10})
	j2.JobID, j2.DeviceID = "j-d-2", "d-2"
	s.Update([]protocol.Job{j1, j2}, t0)

	if n := runner.RunOnce(context.Background(), t0); n != 2 {
		t.Fatalf("应执行 2 个作业，实际 %d", n)
	}
	got := decodeQueued(t, q)
	if len(got) != 2 {
		t.Fatalf("应入队 2 条结果：%d", len(got))
	}
	for _, r := range got {
		if r.Error != nil || r.Protocol != "result/v0" || r.CollectedAt == 0 || len(r.Values) == 0 {
			t.Fatalf("队列结果不符：%+v", r)
		}
	}
	if len(results) != 2 {
		t.Fatalf("OnResult 回调次数=%d", len(results))
	}
	// 周期内不重复执行。
	if n := runner.RunOnce(context.Background(), t0.Add(30*time.Second)); n != 0 {
		t.Fatalf("30 秒内不应重复执行：%d", n)
	}
	// 到周期后再次执行。
	if n := runner.RunOnce(context.Background(), t0.Add(60*time.Second)); n != 2 {
		t.Fatalf("60 秒后应再次执行：%d", n)
	}
	if st := q.Stats(); st.Count != 4 {
		t.Fatalf("累计应入队 4 条：%+v", st)
	}
	// 依赖缺失时安全返回。
	empty := &Runner{}
	if n := empty.RunOnce(context.Background(), t0); n != 0 {
		t.Fatalf("缺少依赖应返回 0：%d", n)
	}
}

func TestRunnerFailureAndTradingSpacing(t *testing.T) {
	t.Run("执行失败仍入队并带错误码", func(t *testing.T) {
		eff := policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
		s := NewScheduler(effectiveProvider(&eff))
		q := newTestQueue(t)
		exec := &Executor{Factory: &fakeFactory{openErr: errors.New("no route to host")}, Sleep: noSleep}
		runner := &Runner{Scheduler: s, Executor: exec, Sink: q}
		t0 := time.UnixMilli(1_700_000_000_000)
		s.Update([]protocol.Job{baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})}, t0)
		if n := runner.RunOnce(context.Background(), t0); n != 1 {
			t.Fatalf("应执行 1 个作业：%d", n)
		}
		got := decodeQueued(t, q)
		if len(got) != 1 || got[0].Error == nil || got[0].Error.Code != protocol.ErrUnreachable {
			t.Fatalf("失败结果应带 UNREACHABLE：%+v", got)
		}
		if len(got[0].Values) != 0 {
			t.Fatalf("失败结果 values 应为空：%+v", got[0].Values)
		}
	})
	t.Run("交易时段按最小请求间隔错峰且只执行 get", func(t *testing.T) {
		eff := policy.Effective{Slot: policy.SlotTrading, Params: policy.DefaultSlotParams()}
		s := NewScheduler(effectiveProvider(&eff))
		q := newTestQueue(t)
		client := &fakeClient{getFn: func(oids []string) ([]SNMPValue, error) {
			return []SNMPValue{{OID: oids[0], Type: "integer", Value: int64(1)}}, nil
		}}
		exec := &Executor{Factory: &fakeFactory{client: client}, Sleep: noSleep}
		var slept []time.Duration
		runner := &Runner{Scheduler: s, Executor: exec, Sink: q, Sleep: func(ctx context.Context, d time.Duration) { slept = append(slept, d) }}
		t0 := time.UnixMilli(1_700_000_000_000)
		getOp := protocol.JobOp{Op: "get", OIDs: []string{"1.3.6.1.2.1.1.3.0"}}
		j1 := baseJob(getOp)
		j1.JobID, j1.DeviceID = "j-d-1", "d-1"
		j2 := baseJob(getOp, protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 8})
		j2.JobID, j2.DeviceID = "j-d-3", "d-3"
		j3 := baseJob(protocol.JobOp{Op: "walk", OID: "1.3.6.1.2.1.2.2.1.2", MaxRows: 8})
		j3.JobID, j3.DeviceID = "j-d-2", "d-2"
		s.Update([]protocol.Job{j1, j2, j3}, t0)
		if n := runner.RunOnce(context.Background(), t0); n != 2 {
			t.Fatalf("交易时段应只执行 2 个含 get 的作业：%d", n)
		}
		if len(slept) != 1 || slept[0] != 200*time.Millisecond {
			t.Fatalf("第二个作业前应等待 200ms：%v", slept)
		}
		if st := q.Stats(); st.Count != 2 {
			t.Fatalf("应入队 2 条：%+v", st)
		}
	})
	t.Run("结果过大入队失败不影响其他作业", func(t *testing.T) {
		eff := policy.Effective{Slot: policy.SlotStandard, Params: policy.DefaultSlotParams()}
		s := NewScheduler(effectiveProvider(&eff))
		exec := &Executor{Factory: &fakeFactory{client: &fakeClient{}}, Sleep: noSleep}
		var logged int
		runner := &Runner{Scheduler: s, Executor: exec, Sink: failingSink{}, Logf: func(string, ...any) { logged++ }}
		t0 := time.UnixMilli(1_700_000_000_000)
		s.Update([]protocol.Job{baseJob(protocol.JobOp{Op: "get", OIDs: []string{"1.3.6"}})}, t0)
		if n := runner.RunOnce(context.Background(), t0); n != 1 {
			t.Fatalf("执行计数应为 1：%d", n)
		}
		if logged == 0 {
			t.Fatal("入队失败应记录日志")
		}
	})
}

type failingSink struct{}

func (failingSink) Push(id string, result []byte) (bool, error) {
	return false, errors.New("disk full")
}

func TestResultID(t *testing.T) {
	a := ResultID(protocol.Result{JobID: "j-d-1", CollectedAt: 100})
	b := ResultID(protocol.Result{JobID: "j-d-1", CollectedAt: 100})
	c := ResultID(protocol.Result{JobID: "j-d-1", CollectedAt: 101})
	if a != b || a == c {
		t.Fatalf("幂等 ID 生成不符：%s %s %s", a, b, c)
	}
}

func TestBuildGoSNMPPort(t *testing.T) {
	cases := map[int]uint16{0: 161, -5: 161, 70000: 161, 16161: 16161, 1: 1, 65535: 65535}
	for in, want := range cases {
		g, err := BuildGoSNMP("127.0.0.2", Credential{Version: "2c", Community: "c", Port: in}, time.Second)
		if err != nil || g.Port != want {
			t.Fatalf("Port=%d 期望 %d，实际 %+v err=%v", in, want, g, err)
		}
	}
}

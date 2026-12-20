package simdev

import (
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
	"time"

	"github.com/gosnmp/gosnmp"
)

// 仓库内中心 Profile 目录（相对于本包）。
const repoProfiles = "../../../platform/platform-core/src/main/resources/profiles"

func writeProfile(t *testing.T, dir, name, body string) {
	t.Helper()
	if err := os.WriteFile(filepath.Join(dir, name), []byte(body), 0o644); err != nil {
		t.Fatal(err)
	}
}

func TestLoadProfilesMerge(t *testing.T) {
	dir := t.TempDir()
	writeProfile(t, dir, "base.yml", `code: base
vendor: generic
extends: null
interfaceTable:
  name: ifTable
  columns:
    ifIndex: "1.3.6.1.2.1.2.2.1.1"
metrics:
  - {name: sys_uptime, oid: "1.3.6.1.2.1.1.3.0", op: get, type: timeticks}
  - {name: cpu_usage, oid: "1.3.6.1.4.1.1.1", op: walk, type: integer, unit: percent}
`)
	writeProfile(t, dir, "child.yml", `code: child
vendor: acme
extends: base
match:
  oidPrefixes: ["1.3.6.1.4.1.99"]
interfaceTable:
  columns:
    ifName: "1.3.6.1.2.1.31.1.1.1.1"
metrics:
  - {name: cpu_usage, oid: "1.3.6.1.4.1.99.1.0", op: get, type: integer, unit: percent}
  - {name: sessions, oid: "1.3.6.1.4.1.99.2.0", op: get, type: integer, unit: count}
`)
	writeProfile(t, dir, "grand.yaml", `code: grand
extends: child
match:
  modelContains: ["X1", "ACME-X1"]
  versionPrefixes: ["v9"]
metrics: []
`)
	writeProfile(t, dir, "README.txt", "忽略")
	ps, err := LoadProfiles(dir)
	if err != nil {
		t.Fatal(err)
	}
	g := ps["grand"]
	if g.Vendor != "acme" || len(g.Match.OIDPrefixes) != 1 || g.Match.OIDPrefixes[0] != "1.3.6.1.4.1.99" {
		t.Fatalf("继承 vendor / match 不符：%+v", g)
	}
	if len(g.Metrics) != 3 || g.Metrics[1].Name != "cpu_usage" || g.Metrics[1].OID != "1.3.6.1.4.1.99.1.0" || g.Metrics[2].Name != "sessions" {
		t.Fatalf("指标合并不符：%+v", g.Metrics)
	}
	if g.InterfaceTable == nil || len(g.InterfaceTable.Columns) != 2 {
		t.Fatalf("接口表列合并不符：%+v", g.InterfaceTable)
	}
	if ps["base"].InterfaceTable.Columns["ifName"] != "" {
		t.Fatal("合并不应修改父 Profile")
	}
	if modelOf(g) != "ACME-X1" || !strings.HasPrefix(versionOf(g), "v9") {
		t.Fatalf("型号 / 版本推导不符：%s %s", modelOf(g), versionOf(g))
	}
	if got := ProfileCodes(ps); strings.Join(got, ",") != "base,child,grand" {
		t.Fatalf("ProfileCodes 不符：%v", got)
	}
}

func TestLoadProfilesErrors(t *testing.T) {
	if _, err := LoadProfiles(filepath.Join(t.TempDir(), "missing")); err == nil {
		t.Fatal("目录不存在应报错")
	}
	if _, err := LoadProfiles(t.TempDir()); err == nil {
		t.Fatal("空目录应报错")
	}
	cases := map[string][]string{
		"缺少 code": {"code: ''\n"},
		"重复 code": {"code: a\n", "code: a\n"},
		"父级缺失":    {"code: a\nextends: nope\n"},
		"循环继承":    {"code: a\nextends: b\n", "code: b\nextends: a\n"},
		"YAML 非法": {"code: [\n"},
	}
	for name, bodies := range cases {
		dir := t.TempDir()
		for i, b := range bodies {
			writeProfile(t, dir, "p"+strconv.Itoa(i)+".yml", b)
		}
		if _, err := LoadProfiles(dir); err == nil {
			t.Fatalf("%s：应报错", name)
		}
	}
}

func TestRepoProfilesBuildDevices(t *testing.T) {
	ps, err := LoadProfiles(repoProfiles)
	if err != nil {
		t.Fatalf("加载仓库 Profile 失败：%v", err)
	}
	start := time.Unix(1_700_000_000, 0)
	devices, err := BuildDevices(ps, PlanOptions{Count: 10, BaseIP: "127.0.1.1", Port: 16161, Ports: 4}, start)
	if err != nil {
		t.Fatal(err)
	}
	if len(devices) != 10 || devices[0].Spec.IP != "127.0.1.1" || devices[9].Spec.IP != "127.0.1.10" {
		t.Fatalf("地址分配不符")
	}
	if devices[0].Spec.Profile != "huawei-vrp" || devices[4].Spec.Profile != "fortigate-110f-v7-6" || devices[5].Spec.Profile != "huawei-vrp" {
		t.Fatalf("厂商轮换不符")
	}
	if devices[0].Spec.Name != "sim-001-huawei" || devices[4].Spec.Name != "sim-005-fortinet" {
		t.Fatalf("设备命名不符：%s %s", devices[0].Spec.Name, devices[4].Spec.Name)
	}
	now := start.Add(90 * time.Second)
	fg := devices[4]
	if fg.Model != "FortiGate-110F" || !strings.HasPrefix(fg.Version, "v7.6") {
		t.Fatalf("FortiGate 型号 / 版本不符：%s %s", fg.Model, fg.Version)
	}
	if pdu, ok := fg.Get("1.3.6.1.4.1.12356.101.4.1.2.0", now); !ok || string(pdu.Value.([]byte)) != "FortiGate-110F" {
		t.Fatalf("fgSysModel 不符：%+v", pdu)
	}
	if pdu, ok := fg.Get(".1.3.6.1.4.1.12356.101.4.1.3.0", now); !ok || pdu.Type != gosnmp.Integer {
		t.Fatalf("fgSysCpuUsage 不符：%+v", pdu)
	} else if v := pdu.Value.(int); v < 0 || v > 100 {
		t.Fatalf("CPU 百分比越界：%d", v)
	}
	if pdu, ok := fg.Get(oidSysObjectID, now); !ok || pdu.Value.(string) != ".1.3.6.1.4.1.12356.101.1.1" {
		t.Fatalf("sysObjectID 不符：%+v", pdu)
	}
	if pdu, ok := fg.Get(oidSysUpTime, now); !ok || pdu.Value.(uint32) != 9000 {
		t.Fatalf("sysUpTime 应为 9000 ticks：%+v", pdu)
	}
	hw := devices[0]
	for _, oid := range []string{"1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5.1", "1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5.2", "1.3.6.1.4.1.2011.5.25.31.1.1.1.1.11.1"} {
		if _, ok := hw.Get(oid, now); !ok {
			t.Fatalf("华为 walk 表缺少 %s", oid)
		}
	}
	if pdu, ok := hw.Get("1.3.6.1.2.1.2.2.1.8.4", now); !ok || pdu.Value.(int) != 2 {
		t.Fatalf("最后一个端口应为 down：%+v", pdu)
	}
	if pdu, ok := hw.Get("1.3.6.1.2.1.2.2.1.8.1", now); !ok || pdu.Value.(int) != 1 {
		t.Fatalf("端口 1 应为 up：%+v", pdu)
	}
	in1, _ := hw.Get("1.3.6.1.2.1.31.1.1.1.6.1", now)
	in2, _ := hw.Get("1.3.6.1.2.1.31.1.1.1.6.1", now.Add(10*time.Second))
	if in2.Value.(uint64) <= in1.Value.(uint64) || in2.Type != gosnmp.Counter64 {
		t.Fatalf("64 位入流量计数器应递增：%v → %v", in1.Value, in2.Value)
	}
	if _, ok := hw.Get("1.3.6.1.4.1.12356.101.4.1.3.0", now); ok {
		t.Fatal("华为设备不应应答 FortiGate OID")
	}
	// GetNext 遍历有序且最终结束。
	cur, count := "1.3.6.1.2.1", 0
	for {
		pdu, ok := hw.Next(cur, now)
		if !ok {
			break
		}
		a, _ := parseOID(cur)
		b, _ := parseOID(pdu.Name)
		if compareOID(b, a) <= 0 {
			t.Fatalf("GetNext 未严格递增：%s → %s", cur, pdu.Name)
		}
		cur = pdu.Name
		count++
	}
	if count != hw.OIDCount() {
		t.Fatalf("遍历数量 %d 与 OID 数 %d 不一致", count, hw.OIDCount())
	}
}

func TestBuildDevicesErrors(t *testing.T) {
	ps, err := LoadProfiles(repoProfiles)
	if err != nil {
		t.Fatal(err)
	}
	bad := []PlanOptions{
		{Count: 0, BaseIP: "127.0.0.1"},
		{Count: 1001, BaseIP: "127.0.0.1"},
		{Count: 1, BaseIP: "::1"},
		{Count: 1, BaseIP: "not-ip"},
		{Count: 1, BaseIP: "127.0.0.1", Port: 70000},
		{Count: 1, BaseIP: "127.0.0.1", Mix: []string{"nope"}},
		{Count: 3, BaseIP: "255.255.255.254"},
	}
	for i, o := range bad {
		if _, err := BuildDevices(ps, o, time.Now()); err == nil {
			t.Fatalf("用例 %d 应报错：%+v", i, o)
		}
	}
}

// startSim 在 127.0.0.1 随机端口启动一台指定 Profile 的模拟设备。
func startSim(t *testing.T, profile string) (*Simulator, *Device, int) {
	t.Helper()
	ps, err := LoadProfiles(repoProfiles)
	if err != nil {
		t.Fatal(err)
	}
	d, err := NewDevice(DeviceSpec{Name: "sim-test", IP: "127.0.0.1", Port: 0, Profile: profile, Ports: 3}, ps[profile], time.Now().Add(-time.Minute))
	if err != nil {
		t.Fatal(err)
	}
	sim := NewSimulator("public", []*Device{d}, nil)
	if err := sim.Start(); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(sim.Close)
	_, portStr, _ := net.SplitHostPort(sim.Addr("sim-test"))
	port, _ := strconv.Atoi(portStr)
	return sim, d, port
}

func client(port int, version gosnmp.SnmpVersion, community string) *gosnmp.GoSNMP {
	return &gosnmp.GoSNMP{Target: "127.0.0.1", Port: uint16(port), Version: version, Community: community,
		Timeout: 500 * time.Millisecond, Retries: 0, MaxRepetitions: 10}
}

func TestSNMPEndToEnd(t *testing.T) {
	_, d, port := startSim(t, "huawei-vrp")
	g := client(port, gosnmp.Version2c, "public")
	if err := g.Connect(); err != nil {
		t.Fatal(err)
	}
	defer g.Conn.Close()

	res, err := g.Get([]string{oidSysName, oidSysUpTime, "1.3.6.1.4.1.9.9.9.0"})
	if err != nil {
		t.Fatal(err)
	}
	if string(res.Variables[0].Value.([]byte)) != "sim-test" || res.Variables[1].Type != gosnmp.TimeTicks {
		t.Fatalf("Get 应答不符：%+v", res.Variables)
	}
	if res.Variables[2].Type != gosnmp.NoSuchObject {
		t.Fatalf("不存在的 OID 应返回 noSuchObject：%+v", res.Variables[2])
	}

	var bulk []gosnmp.SnmpPDU
	if err := g.BulkWalk("1.3.6.1.2.1.2.2.1.8", func(p gosnmp.SnmpPDU) error { bulk = append(bulk, p); return nil }); err != nil {
		t.Fatal(err)
	}
	if len(bulk) != 3 || gosnmp.ToBigInt(bulk[2].Value).Int64() != 2 {
		t.Fatalf("BulkWalk ifOperStatus 不符：%+v", bulk)
	}
	var walked []gosnmp.SnmpPDU
	if err := g.Walk("1.3.6.1.4.1.2011.5.25.31.1.1.1.1.5", func(p gosnmp.SnmpPDU) error { walked = append(walked, p); return nil }); err != nil {
		t.Fatal(err)
	}
	if len(walked) != 2 {
		t.Fatalf("GetNext Walk 华为 CPU 表应为 2 行：%+v", walked)
	}
	// 一次大 BulkWalk 覆盖全部 OID，验证分片与 EndOfMibView。
	var all int
	if err := g.BulkWalk("1.3", func(gosnmp.SnmpPDU) error { all++; return nil }); err != nil {
		t.Fatal(err)
	}
	if all != d.OIDCount() {
		t.Fatalf("全量 BulkWalk 数量 %d 与 OID 数 %d 不一致", all, d.OIDCount())
	}

	// v1：不存在的 OID 返回 noSuchName 错误。
	g1 := client(port, gosnmp.Version1, "public")
	if err := g1.Connect(); err != nil {
		t.Fatal(err)
	}
	defer g1.Conn.Close()
	r1, err := g1.Get([]string{"1.3.6.1.4.1.9.9.9.0"})
	if err != nil {
		t.Fatal(err)
	}
	if r1.Error != gosnmp.NoSuchName || r1.ErrorIndex != 1 {
		t.Fatalf("v1 不存在 OID 应返回 noSuchName：%+v", r1)
	}
	r1, err = g1.GetNext([]string{oidSysDescr})
	if err != nil || r1.Variables[0].Name != ".1.3.6.1.2.1.1.2.0" {
		t.Fatalf("v1 GetNext 不符：%+v %v", r1, err)
	}
}

func TestSNMPCommunityAndDown(t *testing.T) {
	_, d, port := startSim(t, "fortigate-110f-v7-6")
	bad := client(port, gosnmp.Version2c, "wrong")
	if err := bad.Connect(); err != nil {
		t.Fatal(err)
	}
	defer bad.Conn.Close()
	if _, err := bad.Get([]string{oidSysName}); err == nil {
		t.Fatal("community 错误应超时无应答")
	}
	g := client(port, gosnmp.Version2c, "public")
	if err := g.Connect(); err != nil {
		t.Fatal(err)
	}
	defer g.Conn.Close()
	d.SetUp(false)
	if _, err := g.Get([]string{oidSysName}); err == nil {
		t.Fatal("设备离线时应超时无应答")
	}
	d.SetUp(true)
	if res, err := g.Get([]string{"1.3.6.1.4.1.12356.101.4.1.8.0"}); err != nil || res.Variables[0].Type != gosnmp.Integer {
		t.Fatalf("恢复后应正常应答会话数：%+v %v", res, err)
	}
}

func TestControlHandlerAndInventory(t *testing.T) {
	sim, d, _ := startSim(t, "cisco-ios")
	srv := httptest.NewServer(sim.ControlHandler())
	defer srv.Close()

	resp, err := http.Get(srv.URL + "/devices")
	if err != nil {
		t.Fatal(err)
	}
	var list []DeviceStatus
	_ = json.NewDecoder(resp.Body).Decode(&list)
	resp.Body.Close()
	if len(list) != 1 || list[0].Name != "sim-test" || !list[0].Up || list[0].Vendor != "cisco" || list[0].OIDs == 0 || list[0].Addr == "" {
		t.Fatalf("设备列表不符：%+v", list)
	}
	post := func(path string) int {
		r, err := http.Post(srv.URL+path, "application/json", nil)
		if err != nil {
			t.Fatal(err)
		}
		r.Body.Close()
		return r.StatusCode
	}
	if code := post("/devices/127.0.0.1/down"); code != 200 || d.Up() {
		t.Fatalf("按地址下线失败：%d", code)
	}
	if code := post("/devices/all/up"); code != 200 || !d.Up() {
		t.Fatalf("全部上线失败：%d", code)
	}
	if code := post("/devices/sim-test/reboot"); code != 404 {
		t.Fatalf("非法动作应 404：%d", code)
	}
	if code := post("/devices/nope/down"); code != 404 {
		t.Fatalf("不存在的设备应 404：%d", code)
	}
	if code := post("/devices/down"); code != 404 {
		t.Fatalf("缺少设备键应 404：%d", code)
	}
	r, _ := http.Post(srv.URL+"/devices", "application/json", nil)
	r.Body.Close()
	if r.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("POST /devices 应 405：%d", r.StatusCode)
	}
	r, _ = http.Get(srv.URL + "/devices/sim-test/up")
	r.Body.Close()
	if r.StatusCode != http.StatusMethodNotAllowed {
		t.Fatalf("GET 动作应 405：%d", r.StatusCode)
	}

	inv := sim.Inventory("cred://simdev")
	if len(inv) != 1 || inv[0].MgmtIP != "127.0.0.1" || inv[0].ProfileCode != "cisco-ios" || inv[0].CredentialRef != "cred://simdev" ||
		inv[0].SNMPVersion != "v2c" || inv[0].Category != "network" {
		t.Fatalf("台账条目不符：%+v", inv)
	}
	raw, _ := json.Marshal(inv)
	if strings.Contains(string(raw), "public") {
		t.Fatal("台账不应包含 community 明文")
	}
}

func TestStartFailsOnBusyAddress(t *testing.T) {
	busy, err := net.ListenPacket("udp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer busy.Close()
	_, portStr, _ := net.SplitHostPort(busy.LocalAddr().String())
	port, _ := strconv.Atoi(portStr)
	ps, _ := LoadProfiles(repoProfiles)
	d, _ := NewDevice(DeviceSpec{Name: "x", IP: "127.0.0.1", Port: port, Profile: "generic-snmp"}, ps["generic-snmp"], time.Now())
	sim := NewSimulator("public", []*Device{d}, nil)
	if err := sim.Start(); err == nil {
		sim.Close()
		t.Fatal("端口被占用时应启动失败")
	}
}

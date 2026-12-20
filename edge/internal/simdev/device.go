package simdev

import (
	"fmt"
	"hash/fnv"
	"math"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"
	"time"

	"github.com/gosnmp/gosnmp"
)

// 标准 MIB-II system 组 OID。
const (
	oidSysDescr    = "1.3.6.1.2.1.1.1.0"
	oidSysObjectID = "1.3.6.1.2.1.1.2.0"
	oidSysUpTime   = "1.3.6.1.2.1.1.3.0"
	oidSysName     = "1.3.6.1.2.1.1.5.0"
	// 没有厂商前缀时使用 net-snmp 的通用 sysObjectID。
	fallbackSysObjectID = "1.3.6.1.4.1.8072.3.2.10"
)

// DeviceSpec 描述一台模拟设备。
type DeviceSpec struct {
	Name    string
	IP      string
	Port    int
	Profile string
	Ports   int
}

// valueFunc 按当前时间生成一个变量绑定值。
type valueFunc func(now time.Time) (gosnmp.Asn1BER, interface{})

type oidEntry struct {
	oid   []uint32
	name  string
	value valueFunc
}

// Device 为一台运行中的模拟设备：OID 按字典序排列，支持 Get / GetNext / GetBulk。
type Device struct {
	Spec    DeviceSpec
	Vendor  string
	Model   string
	Version string
	start   time.Time
	seed    float64
	up      atomic.Bool
	entries []oidEntry
}

// NewDevice 按 Profile 生成模拟设备的 OID 树。
func NewDevice(spec DeviceSpec, profile *Profile, start time.Time) (*Device, error) {
	if profile == nil {
		return nil, fmt.Errorf("设备 %s 未指定 Profile", spec.Name)
	}
	if spec.Ports <= 0 {
		spec.Ports = 8
	}
	d := &Device{Spec: spec, Vendor: profile.Vendor, start: start}
	h := fnv.New32a()
	_, _ = h.Write([]byte(spec.Name + "|" + spec.IP))
	d.seed = float64(h.Sum32()%1000) / 1000.0
	d.Model = modelOf(profile)
	d.Version = versionOf(profile)
	d.up.Store(true)

	byOID := map[string]valueFunc{}
	add := func(oid string, fn valueFunc) {
		oid = strings.TrimPrefix(strings.TrimSpace(oid), ".")
		if oid == "" {
			return
		}
		if _, exists := byOID[oid]; !exists {
			byOID[oid] = fn
		}
	}

	sysObjectID := fallbackSysObjectID
	if len(profile.Match.OIDPrefixes) > 0 {
		sysObjectID = strings.TrimPrefix(profile.Match.OIDPrefixes[0], ".") + ".1.1"
	}
	descr := profile.Name
	if len(profile.Match.DescrContains) > 0 {
		descr = profile.Match.DescrContains[0]
	}
	descr = fmt.Sprintf("%s %s (NetOps 模拟设备 %s)", descr, d.Model, spec.Name)
	add(oidSysDescr, constString(descr))
	add(oidSysObjectID, func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.ObjectIdentifier, "." + sysObjectID })
	add(oidSysUpTime, d.uptime)
	add(oidSysName, constString(spec.Name))

	for i, m := range profile.Metrics {
		fn := d.metricValue(m, i, sysObjectID)
		op := strings.ToLower(strings.TrimSpace(m.Op))
		if op == "walk" || op == "table" {
			// 多实体表：模拟两块单板。
			add(m.OID+".1", fn)
			add(m.OID+".2", d.offset(fn, 3))
			continue
		}
		add(m.OID, fn)
	}

	if profile.InterfaceTable != nil {
		for col, oid := range profile.InterfaceTable.Columns {
			for idx := 1; idx <= spec.Ports; idx++ {
				add(oid+"."+strconv.Itoa(idx), d.ifValue(col, idx))
			}
		}
	}

	entries := make([]oidEntry, 0, len(byOID))
	for oid, fn := range byOID {
		parsed, err := parseOID(oid)
		if err != nil {
			return nil, fmt.Errorf("Profile %s 中的 OID 非法：%w", profile.Code, err)
		}
		entries = append(entries, oidEntry{oid: parsed, name: "." + oid, value: fn})
	}
	sort.Slice(entries, func(i, j int) bool { return compareOID(entries[i].oid, entries[j].oid) < 0 })
	d.entries = entries
	return d, nil
}

// Up 返回设备是否在线（离线时不应答任何请求，模拟设备宕机 / 断网）。
func (d *Device) Up() bool { return d.up.Load() }

// SetUp 设置设备在线状态。
func (d *Device) SetUp(up bool) { d.up.Store(up) }

// OIDCount 返回设备可应答的 OID 数量。
func (d *Device) OIDCount() int { return len(d.entries) }

// Get 精确查询；不存在时 ok 为 false。
func (d *Device) Get(oid string, now time.Time) (gosnmp.SnmpPDU, bool) {
	parsed, err := parseOID(oid)
	if err != nil {
		return gosnmp.SnmpPDU{}, false
	}
	i := sort.Search(len(d.entries), func(i int) bool { return compareOID(d.entries[i].oid, parsed) >= 0 })
	if i < len(d.entries) && compareOID(d.entries[i].oid, parsed) == 0 {
		return d.pdu(d.entries[i], now), true
	}
	return gosnmp.SnmpPDU{}, false
}

// Next 返回字典序严格大于 oid 的下一个变量；没有时 ok 为 false（EndOfMibView）。
func (d *Device) Next(oid string, now time.Time) (gosnmp.SnmpPDU, bool) {
	parsed, err := parseOID(oid)
	if err != nil {
		parsed = nil
	}
	i := sort.Search(len(d.entries), func(i int) bool { return compareOID(d.entries[i].oid, parsed) > 0 })
	if i < len(d.entries) {
		return d.pdu(d.entries[i], now), true
	}
	return gosnmp.SnmpPDU{}, false
}

func (d *Device) pdu(e oidEntry, now time.Time) gosnmp.SnmpPDU {
	t, v := e.value(now)
	return gosnmp.SnmpPDU{Name: e.name, Type: t, Value: v}
}

func (d *Device) uptime(now time.Time) (gosnmp.Asn1BER, interface{}) {
	ticks := now.Sub(d.start) / (10 * time.Millisecond)
	if ticks < 0 {
		ticks = 0
	}
	return gosnmp.TimeTicks, uint32(int64(ticks) % (1 << 32))
}

// wave 生成围绕 base 波动的数值（周期 10 分钟，设备之间相位不同），用于 CPU / 内存等曲线。
func (d *Device) wave(now time.Time, base, amp float64) int {
	phase := d.seed * 2 * math.Pi
	x := float64(now.UnixMilli()%600000) / 600000.0 * 2 * math.Pi
	v := base + amp*math.Sin(x+phase)
	return int(math.Round(v))
}

func (d *Device) offset(fn valueFunc, delta int) valueFunc {
	return func(now time.Time) (gosnmp.Asn1BER, interface{}) {
		t, v := fn(now)
		if n, ok := v.(int); ok {
			return t, n + delta
		}
		return t, v
	}
}

func (d *Device) metricValue(m ProfileMetric, idx int, sysObjectID string) valueFunc {
	typ := strings.ToLower(strings.TrimSpace(m.Type))
	unit := strings.ToLower(strings.TrimSpace(m.Unit))
	name := strings.ToLower(m.Name)
	switch typ {
	case "string":
		switch {
		case strings.Contains(name, "version"):
			return constString(d.Version)
		case strings.Contains(name, "model"):
			return constString(d.Model)
		default:
			return constString("sim-" + m.Name)
		}
	case "oid":
		return func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.ObjectIdentifier, "." + sysObjectID }
	case "timeticks":
		return d.uptime
	}
	switch unit {
	case "percent":
		base := 25.0 + float64(idx%3)*10
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, d.wave(now, base, 15) }
	case "celsius":
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, d.wave(now, 45, 6) }
	case "count":
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, d.wave(now, 20000, 8000) }
	case "sessions/s":
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, d.wave(now, 150, 100) }
	case "mb":
		return constInt(4096)
	case "bytes":
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) {
			return gosnmp.Gauge32, uint(d.wave(now, 300_000_000, 100_000_000))
		}
	default:
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, d.wave(now, 50, 20) }
	}
}

// ifValue 生成接口表各列：最后一个端口 down，其余 up；64 位计数器按约 10 Mbps 递增。
func (d *Device) ifValue(column string, idx int) valueFunc {
	lastPort := idx == d.Spec.Ports && d.Spec.Ports > 1
	switch column {
	case "ifIndex":
		return constInt(idx)
	case "ifDescr", "ifName":
		return constString(fmt.Sprintf("GigabitEthernet0/0/%d", idx))
	case "ifAlias":
		return constString(fmt.Sprintf("sim-port-%d", idx))
	case "ifType":
		return constInt(6)
	case "ifSpeed":
		return func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Gauge32, uint(1_000_000_000) }
	case "ifHighSpeed":
		return func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Gauge32, uint(1000) }
	case "ifAdminStatus":
		return constInt(1)
	case "ifOperStatus":
		if lastPort {
			return constInt(2)
		}
		return constInt(1)
	case "ifHCInOctets", "ifHCOutOctets":
		rate := 1_250_000.0 * float64(1+idx%4) // 约 10–40 Mbps
		if column == "ifHCOutOctets" {
			rate /= 2
		}
		return func(now time.Time) (gosnmp.Asn1BER, interface{}) {
			if lastPort {
				return gosnmp.Counter64, uint64(0)
			}
			secs := now.Sub(d.start).Seconds()
			if secs < 0 {
				secs = 0
			}
			return gosnmp.Counter64, uint64(secs * rate)
		}
	default:
		return constInt(0)
	}
}

func constString(s string) valueFunc {
	return func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.OctetString, []byte(s) }
}

func constInt(n int) valueFunc {
	return func(time.Time) (gosnmp.Asn1BER, interface{}) { return gosnmp.Integer, n }
}

func modelOf(p *Profile) string {
	if len(p.Match.ModelContains) > 0 {
		// 优先取带连字符的完整型号（如 FortiGate-110F）。
		for _, m := range p.Match.ModelContains {
			if strings.Contains(m, "-") {
				return m
			}
		}
		return p.Match.ModelContains[0]
	}
	return "SIM-" + strings.ToUpper(p.Code)
}

func versionOf(p *Profile) string {
	if len(p.Match.VersionPrefixes) > 0 {
		return p.Match.VersionPrefixes[0] + ".0,build0000,simulated"
	}
	return "v1.0.0,simulated"
}

func parseOID(oid string) ([]uint32, error) {
	oid = strings.TrimPrefix(strings.TrimSpace(oid), ".")
	if oid == "" {
		return nil, fmt.Errorf("空 OID")
	}
	parts := strings.Split(oid, ".")
	out := make([]uint32, len(parts))
	for i, p := range parts {
		n, err := strconv.ParseUint(p, 10, 32)
		if err != nil {
			return nil, fmt.Errorf("OID %q 第 %d 段非法", oid, i+1)
		}
		out[i] = uint32(n)
	}
	return out, nil
}

func compareOID(a, b []uint32) int {
	for i := 0; i < len(a) && i < len(b); i++ {
		if a[i] != b[i] {
			if a[i] < b[i] {
				return -1
			}
			return 1
		}
	}
	switch {
	case len(a) < len(b):
		return -1
	case len(a) > len(b):
		return 1
	default:
		return 0
	}
}

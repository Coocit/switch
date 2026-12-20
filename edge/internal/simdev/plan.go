package simdev

import (
	"fmt"
	"net"
	"strings"
	"time"
)

// DefaultMix 为默认的厂商轮换顺序：华为 / 华三 / 锐捷 / 思科 / FortiGate 110F（对应 M0 验收的五类设备）。
var DefaultMix = []string{"huawei-vrp", "h3c-comware", "ruijie-rgos", "cisco-ios", "fortigate-110f-v7-6"}

// PlanOptions 为批量生成模拟设备的参数。
type PlanOptions struct {
	Count      int      // 设备数量
	BaseIP     string   // 起始管理地址（IPv4，逐台加 1）
	Port       int      // 每台设备的 SNMP 监听端口（同一端口、不同地址）
	Ports      int      // 每台设备的接口数
	Mix        []string // Profile 编码轮换顺序
	NamePrefix string   // 设备名前缀
}

// BuildDevices 按参数生成设备：第 i 台使用 BaseIP+i 与 Mix[i%len(Mix)]。
func BuildDevices(profiles map[string]*Profile, opt PlanOptions, start time.Time) ([]*Device, error) {
	if opt.Count <= 0 || opt.Count > 1000 {
		return nil, fmt.Errorf("设备数量必须在 1–1000 之间，当前为 %d", opt.Count)
	}
	if opt.Port < 0 || opt.Port > 65535 {
		return nil, fmt.Errorf("端口必须在 0–65535 之间，当前为 %d", opt.Port)
	}
	mix := opt.Mix
	if len(mix) == 0 {
		mix = DefaultMix
	}
	for _, code := range mix {
		if _, ok := profiles[code]; !ok {
			return nil, fmt.Errorf("Profile 不存在：%s（可用：%s）", code, strings.Join(ProfileCodes(profiles), ", "))
		}
	}
	base := net.ParseIP(strings.TrimSpace(opt.BaseIP)).To4()
	if base == nil {
		return nil, fmt.Errorf("起始地址必须是 IPv4：%q", opt.BaseIP)
	}
	prefix := opt.NamePrefix
	if prefix == "" {
		prefix = "sim"
	}
	start32 := uint32(base[0])<<24 | uint32(base[1])<<16 | uint32(base[2])<<8 | uint32(base[3])
	if uint64(start32)+uint64(opt.Count) > 0xFFFFFFFF {
		return nil, fmt.Errorf("起始地址 %s 之后不足 %d 个地址", opt.BaseIP, opt.Count)
	}
	devices := make([]*Device, 0, opt.Count)
	for i := 0; i < opt.Count; i++ {
		n := start32 + uint32(i)
		ip := net.IPv4(byte(n>>24), byte(n>>16), byte(n>>8), byte(n)).String()
		code := mix[i%len(mix)]
		spec := DeviceSpec{
			Name:    fmt.Sprintf("%s-%03d-%s", prefix, i+1, vendorShort(profiles[code].Vendor)),
			IP:      ip,
			Port:    opt.Port,
			Profile: code,
			Ports:   opt.Ports,
		}
		d, err := NewDevice(spec, profiles[code], start)
		if err != nil {
			return nil, err
		}
		devices = append(devices, d)
	}
	return devices, nil
}

func vendorShort(vendor string) string {
	v := strings.ToLower(strings.TrimSpace(vendor))
	if v == "" {
		return "generic"
	}
	return v
}

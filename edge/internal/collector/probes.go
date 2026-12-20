package collector

import (
	"context"
	"errors"
	"fmt"
	"net"
	"os"
	"time"

	"golang.org/x/net/icmp"
	"golang.org/x/net/ipv4"
)

// ICMP 能力模式（与注册时 capabilities.icmp 取值及 13 号部署手册 §2.3 一致）。
const (
	// ICMPModeSocket 表示非特权 ICMP 数据报套接字可用（依赖 sysctl net.ipv4.ping_group_range）。
	ICMPModeSocket = "socket"
	// ICMPModeSetcap 表示原始套接字可用（依赖 setcap cap_net_raw+ep 或 root）。
	ICMPModeSetcap = "setcap"
	// ICMPModeNone 表示 ICMP 不可用，需降级为 TCP 探测。
	ICMPModeNone = "none"
)

// ErrICMPUnavailable 表示本机既无非特权 ICMP 套接字也无原始套接字权限。
var ErrICMPUnavailable = errors.New("ICMP 不可用（无 ping_group_range 且无 CAP_NET_RAW）")

// ICMPCapability 描述本机 ICMP 探测能力。
type ICMPCapability struct {
	Mode    string
	Network string // "udp4" | "ip4:icmp" | ""
}

// DetectICMP 依次尝试非特权套接字（socket）与原始套接字（setcap），均不可用返回 none。
func DetectICMP() ICMPCapability {
	for _, c := range []struct{ mode, network string }{
		{ICMPModeSocket, "udp4"},
		{ICMPModeSetcap, "ip4:icmp"},
	} {
		conn, err := icmp.ListenPacket(c.network, "0.0.0.0")
		if err == nil {
			_ = conn.Close()
			return ICMPCapability{Mode: c.mode, Network: c.network}
		}
	}
	return ICMPCapability{Mode: ICMPModeNone}
}

func listenICMP() (*icmp.PacketConn, string, error) {
	for _, network := range []string{"udp4", "ip4:icmp"} {
		conn, err := icmp.ListenPacket(network, "0.0.0.0")
		if err == nil {
			return conn, network, nil
		}
	}
	return nil, "", ErrICMPUnavailable
}

// PingICMP 向 IPv4 主机发送一个 ICMP Echo 并等待应答，返回往返时延。
func PingICMP(host string, timeout time.Duration) (time.Duration, error) {
	if timeout <= 0 {
		timeout = time.Second
	}
	ip, err := resolveIPv4(host, timeout)
	if err != nil {
		return 0, err
	}
	conn, network, err := listenICMP()
	if err != nil {
		return 0, err
	}
	defer func() { _ = conn.Close() }()

	id := os.Getpid() & 0xffff
	seq := 1
	msg := icmp.Message{
		Type: ipv4.ICMPTypeEcho,
		Code: 0,
		Body: &icmp.Echo{ID: id, Seq: seq, Data: []byte("netops-edge")},
	}
	wb, err := msg.Marshal(nil)
	if err != nil {
		return 0, fmt.Errorf("构造 ICMP 请求失败：%w", err)
	}
	start := time.Now()
	if err := conn.SetDeadline(start.Add(timeout)); err != nil {
		return 0, err
	}
	if _, err := conn.WriteTo(wb, &net.IPAddr{IP: ip}); err != nil {
		return 0, err
	}
	buf := make([]byte, 1500)
	for {
		n, _, rerr := conn.ReadFrom(buf)
		if rerr != nil {
			return 0, rerr
		}
		rm, perr := icmp.ParseMessage(1, buf[:n]) // 1 = ICMPv4 协议号
		if perr != nil {
			continue
		}
		if rm.Type != ipv4.ICMPTypeEchoReply {
			continue
		}
		echo, ok := rm.Body.(*icmp.Echo)
		if !ok || echo.Seq != seq {
			continue
		}
		// 原始套接字（ip4:icmp）会收到本机所有 ICMP 报文，需再校验 ID；
		// 非特权数据报套接字由内核按套接字分用，ID 会被内核改写，不校验 ID。
		if network == "ip4:icmp" && echo.ID != id {
			continue
		}
		return time.Since(start), nil
	}
}

func resolveIPv4(host string, timeout time.Duration) (net.IP, error) {
	if ip := net.ParseIP(host); ip != nil {
		if v4 := ip.To4(); v4 != nil {
			return v4, nil
		}
		return nil, fmt.Errorf("仅支持 IPv4 ICMP 探测：%s", host)
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	addrs, err := net.DefaultResolver.LookupIP(ctx, "ip4", host)
	if err != nil || len(addrs) == 0 {
		if err == nil {
			err = errors.New("无 IPv4 解析结果")
		}
		return nil, err
	}
	return addrs[0].To4(), nil
}

// PingTCP 通过 TCP 连接探测目标可达性（ICMP 不可用时的降级探测），返回建连时延。
func PingTCP(addr string, timeout time.Duration) (time.Duration, error) {
	if timeout <= 0 {
		timeout = time.Second
	}
	start := time.Now()
	conn, err := net.DialTimeout("tcp", addr, timeout)
	if err != nil {
		return 0, err
	}
	_ = conn.Close()
	return time.Since(start), nil
}

// ProbeResult 为一次可达性探测的结果。
type ProbeResult struct {
	OK        bool
	Mode      string // socket | setcap | tcp
	LatencyMs float64
	Err       string
}

// Prober 封装可达性探测：优先 ICMP，ICMP 能力为 none 时降级 TCP（13 号手册 §2.3）。
type Prober struct {
	Capability ICMPCapability
	// TCPFallbackAddr 为降级 TCP 探测时使用的 host:port（如 "10.0.0.1:22"）。
	TCPFallbackAddr string
	Timeout         time.Duration
}

// Probe 探测 host 是否可达。
func (p Prober) Probe(host string) ProbeResult {
	timeout := p.Timeout
	if timeout <= 0 {
		timeout = time.Second
	}
	if p.Capability.Mode != "" && p.Capability.Mode != ICMPModeNone {
		d, err := PingICMP(host, timeout)
		if err == nil {
			return ProbeResult{OK: true, Mode: p.Capability.Mode, LatencyMs: float64(d.Microseconds()) / 1000}
		}
		res := ProbeResult{OK: false, Mode: p.Capability.Mode, Err: err.Error()}
		if p.TCPFallbackAddr == "" {
			return res
		}
	}
	if p.TCPFallbackAddr == "" {
		return ProbeResult{OK: false, Mode: ICMPModeNone, Err: ErrICMPUnavailable.Error()}
	}
	d, err := PingTCP(p.TCPFallbackAddr, timeout)
	if err != nil {
		return ProbeResult{OK: false, Mode: "tcp", Err: err.Error()}
	}
	return ProbeResult{OK: true, Mode: "tcp", LatencyMs: float64(d.Microseconds()) / 1000}
}

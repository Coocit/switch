package simdev

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/gosnmp/gosnmp"
)

// 单个 GetBulk 应答最多返回的变量数，避免 UDP 报文过大。
const maxBulkVars = 120

// Simulator 管理一组模拟设备：每台设备一个 UDP 监听，按 community 校验后应答 SNMP v1 / v2c 请求。
type Simulator struct {
	Community string
	Logger    *slog.Logger
	Now       func() time.Time

	mu      sync.RWMutex
	devices []*Device
	conns   map[string]net.PacketConn
	addrs   map[string]string
	wg      sync.WaitGroup
}

// NewSimulator 创建模拟器。
func NewSimulator(community string, devices []*Device, logger *slog.Logger) *Simulator {
	if logger == nil {
		logger = slog.Default()
	}
	return &Simulator{
		Community: community,
		Logger:    logger,
		Now:       time.Now,
		devices:   devices,
		conns:     map[string]net.PacketConn{},
		addrs:     map[string]string{},
	}
}

// Start 为每台设备打开 UDP 监听并开始应答；任意一台监听失败即关闭已打开的监听并返回错误。
func (s *Simulator) Start() error {
	for _, d := range s.devices {
		addr := net.JoinHostPort(d.Spec.IP, fmt.Sprint(d.Spec.Port))
		conn, err := net.ListenPacket("udp", addr)
		if err != nil {
			s.Close()
			return fmt.Errorf("模拟设备 %s 监听 %s 失败：%w", d.Spec.Name, addr, err)
		}
		s.mu.Lock()
		s.conns[d.Spec.Name] = conn
		s.addrs[d.Spec.Name] = conn.LocalAddr().String()
		s.mu.Unlock()
		s.wg.Add(1)
		go s.serve(d, conn)
	}
	return nil
}

// Addr 返回设备实际监听地址（端口为 0 时由系统分配）。
func (s *Simulator) Addr(name string) string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.addrs[name]
}

// Close 关闭全部监听并等待应答协程退出。
func (s *Simulator) Close() {
	s.mu.Lock()
	for name, c := range s.conns {
		_ = c.Close()
		delete(s.conns, name)
	}
	s.mu.Unlock()
	s.wg.Wait()
}

// Devices 返回设备列表（按名称排序）。
func (s *Simulator) Devices() []*Device {
	out := append([]*Device(nil), s.devices...)
	sort.Slice(out, func(i, j int) bool { return out[i].Spec.Name < out[j].Spec.Name })
	return out
}

// Find 按名称或管理地址查找设备。
func (s *Simulator) Find(key string) *Device {
	for _, d := range s.devices {
		if d.Spec.Name == key || d.Spec.IP == key {
			return d
		}
	}
	return nil
}

func (s *Simulator) serve(d *Device, conn net.PacketConn) {
	defer s.wg.Done()
	decoder := &gosnmp.GoSNMP{Version: gosnmp.Version2c, Logger: gosnmp.NewLogger(nil)}
	buf := make([]byte, 65535)
	for {
		n, from, err := conn.ReadFrom(buf)
		if err != nil {
			if errors.Is(err, net.ErrClosed) {
				return
			}
			continue
		}
		if !d.Up() {
			continue
		}
		req, err := decoder.SnmpDecodePacket(append([]byte(nil), buf[:n]...))
		if err != nil {
			s.Logger.Debug("忽略无法解析的 SNMP 报文", "device", d.Spec.Name, "error", err)
			continue
		}
		if req.Version == gosnmp.Version3 || req.Community != s.Community {
			// 与真实设备一致：community 错误或 v3 请求不作应答，由采集端超时。
			continue
		}
		resp := s.respond(d, req)
		out, err := resp.MarshalMsg()
		if err != nil {
			s.Logger.Warn("SNMP 应答编码失败", "device", d.Spec.Name, "error", err)
			continue
		}
		_, _ = conn.WriteTo(out, from)
	}
}

func (s *Simulator) respond(d *Device, req *gosnmp.SnmpPacket) *gosnmp.SnmpPacket {
	now := s.Now()
	resp := &gosnmp.SnmpPacket{
		Version:   req.Version,
		Community: req.Community,
		PDUType:   gosnmp.GetResponse,
		RequestID: req.RequestID,
	}
	v1 := req.Version == gosnmp.Version1
	switch req.PDUType {
	case gosnmp.GetRequest:
		for i, v := range req.Variables {
			if pdu, ok := d.Get(v.Name, now); ok {
				resp.Variables = append(resp.Variables, pdu)
				continue
			}
			if v1 {
				return v1Error(resp, req, i)
			}
			resp.Variables = append(resp.Variables, gosnmp.SnmpPDU{Name: v.Name, Type: gosnmp.NoSuchObject})
		}
	case gosnmp.GetNextRequest:
		for i, v := range req.Variables {
			if pdu, ok := d.Next(v.Name, now); ok {
				resp.Variables = append(resp.Variables, pdu)
				continue
			}
			if v1 {
				return v1Error(resp, req, i)
			}
			resp.Variables = append(resp.Variables, gosnmp.SnmpPDU{Name: v.Name, Type: gosnmp.EndOfMibView})
		}
	case gosnmp.GetBulkRequest:
		nonRep := int(req.NonRepeaters)
		if nonRep > len(req.Variables) {
			nonRep = len(req.Variables)
		}
		for _, v := range req.Variables[:nonRep] {
			resp.Variables = append(resp.Variables, nextOrEnd(d, v.Name, now))
		}
		repeaters := req.Variables[nonRep:]
		cursors := make([]string, len(repeaters))
		for i, v := range repeaters {
			cursors[i] = v.Name
		}
		maxRep := int(req.MaxRepetitions)
		if maxRep <= 0 {
			maxRep = 1
		}
		for r := 0; r < maxRep && len(repeaters) > 0; r++ {
			allEnd := true
			for i := range cursors {
				if len(resp.Variables) >= maxBulkVars {
					return resp
				}
				pdu := nextOrEnd(d, cursors[i], now)
				resp.Variables = append(resp.Variables, pdu)
				if pdu.Type != gosnmp.EndOfMibView {
					cursors[i] = pdu.Name
					allEnd = false
				}
			}
			if allEnd {
				break
			}
		}
	default:
		resp.Error = gosnmp.GenErr
	}
	return resp
}

func nextOrEnd(d *Device, oid string, now time.Time) gosnmp.SnmpPDU {
	if pdu, ok := d.Next(oid, now); ok {
		return pdu
	}
	return gosnmp.SnmpPDU{Name: oid, Type: gosnmp.EndOfMibView}
}

func v1Error(resp, req *gosnmp.SnmpPacket, index int) *gosnmp.SnmpPacket {
	resp.Error = gosnmp.NoSuchName
	resp.ErrorIndex = uint8(index + 1)
	resp.Variables = append([]gosnmp.SnmpPDU(nil), req.Variables...)
	for i := range resp.Variables {
		resp.Variables[i].Type = gosnmp.Null
		resp.Variables[i].Value = nil
	}
	return resp
}

// DeviceStatus 为控制接口返回的设备状态。
type DeviceStatus struct {
	Name    string `json:"name"`
	IP      string `json:"ip"`
	Addr    string `json:"addr"`
	Profile string `json:"profile"`
	Vendor  string `json:"vendor"`
	Model   string `json:"model"`
	Up      bool   `json:"up"`
	OIDs    int    `json:"oids"`
}

// ControlHandler 返回本机控制接口（仅用于测试环境）：
//   - GET  /devices                  设备列表与在线状态；
//   - POST /devices/{名称或地址}/down  模拟设备宕机（停止应答）；
//   - POST /devices/{名称或地址}/up    恢复应答；
//   - POST /devices/all/down|up      全部设备。
func (s *Simulator) ControlHandler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/devices", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodGet {
			http.Error(w, "仅支持 GET", http.StatusMethodNotAllowed)
			return
		}
		writeJSON(w, http.StatusOK, s.statuses())
	})
	mux.HandleFunc("/devices/", func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost {
			http.Error(w, "仅支持 POST", http.StatusMethodNotAllowed)
			return
		}
		rest := strings.TrimPrefix(r.URL.Path, "/devices/")
		slash := strings.LastIndex(rest, "/")
		if slash <= 0 {
			http.Error(w, "路径应为 /devices/{名称或地址}/up|down", http.StatusNotFound)
			return
		}
		key, action := rest[:slash], rest[slash+1:]
		var up bool
		switch action {
		case "up":
			up = true
		case "down":
			up = false
		default:
			http.Error(w, "动作只能是 up 或 down", http.StatusNotFound)
			return
		}
		var targets []*Device
		if key == "all" {
			targets = s.devices
		} else if d := s.Find(key); d != nil {
			targets = []*Device{d}
		} else {
			http.Error(w, "设备不存在："+key, http.StatusNotFound)
			return
		}
		for _, d := range targets {
			d.SetUp(up)
		}
		s.Logger.Info("模拟设备状态已切换", "target", key, "up", up, "count", len(targets))
		writeJSON(w, http.StatusOK, map[string]any{"target": key, "up": up, "count": len(targets)})
	})
	return mux
}

func (s *Simulator) statuses() []DeviceStatus {
	list := s.Devices()
	out := make([]DeviceStatus, 0, len(list))
	for _, d := range list {
		out = append(out, DeviceStatus{
			Name: d.Spec.Name, IP: d.Spec.IP, Addr: s.Addr(d.Spec.Name), Profile: d.Spec.Profile,
			Vendor: d.Vendor, Model: d.Model, Up: d.Up(), OIDs: d.OIDCount(),
		})
	}
	return out
}

// ServeControl 在 addr 上提供控制接口，ctx 取消时优雅关闭。
func (s *Simulator) ServeControl(ctx context.Context, addr string) error {
	srv := &http.Server{Addr: addr, Handler: s.ControlHandler(), ReadHeaderTimeout: 5 * time.Second}
	errCh := make(chan error, 1)
	go func() { errCh <- srv.ListenAndServe() }()
	select {
	case <-ctx.Done():
		shutdownCtx, cancel := context.WithTimeout(context.Background(), 3*time.Second)
		defer cancel()
		_ = srv.Shutdown(shutdownCtx)
		return nil
	case err := <-errCh:
		if errors.Is(err, http.ErrServerClosed) {
			return nil
		}
		return err
	}
}

func writeJSON(w http.ResponseWriter, status int, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(v)
}

// InventoryItem 为可直接提交给中心 POST /api/v1/devices/import 的设备条目。
type InventoryItem struct {
	Name          string `json:"name"`
	MgmtIP        string `json:"mgmtIp"`
	Category      string `json:"category"`
	Vendor        string `json:"vendor"`
	Model         string `json:"model"`
	ProfileCode   string `json:"profileCode"`
	SNMPVersion   string `json:"snmpVersion"`
	CredentialRef string `json:"credentialRef"`
}

// Inventory 生成设备台账导入条目（credentialRef 为边缘本地凭据映射键，不含社区串明文）。
func (s *Simulator) Inventory(credentialRef string) []InventoryItem {
	list := s.Devices()
	out := make([]InventoryItem, 0, len(list))
	for _, d := range list {
		out = append(out, InventoryItem{
			Name: d.Spec.Name, MgmtIP: d.Spec.IP, Category: "network", Vendor: d.Vendor, Model: d.Model,
			ProfileCode: d.Spec.Profile, SNMPVersion: "v2c", CredentialRef: credentialRef,
		})
	}
	return out
}

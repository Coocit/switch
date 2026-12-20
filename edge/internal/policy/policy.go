// Package policy 负责交易时段档位、限额参数与策略副本的本地持久化（见 05 LLD §2.1、§9.2）。
//
// 档位计算规则与中心 platform-core 的 SlotPolicyService 保持一致：
//   - 夜间 [nightStart, 24:00) ∪ [00:00, nightEnd) → NIGHT；
//   - 交易日 [tradingStart, tradingEnd) → TRADING；
//   - 交易日 [tradingEnd, postCloseEnd) → POST_CLOSE；
//   - 其余 → STANDARD。
//
// 中心在线时以心跳下发的策略快照为准；快照过期（nextSwitchAt 已过）或中心不可达时，
// 边缘按本地策略副本自行判定档位，保证断隧道后交易时段保护仍然生效。
package policy

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"time"
	_ "time/tzdata" // 内置时区库：边缘主机无 zoneinfo 时仍可加载 Asia/Shanghai
)

// 档位名称（与中心 TimeSlot 枚举一致）。
const (
	SlotTrading   = "TRADING"
	SlotPostClose = "POST_CLOSE"
	SlotStandard  = "STANDARD"
	SlotNight     = "NIGHT"
)

// Trading 为交易时段（强保护）参数。交易时段一律禁止整表采集，不提供开关。
type Trading struct {
	CriticalIntervalSec  int `json:"criticalIntervalSec" yaml:"criticalIntervalSec"`
	NormalIntervalSec    int `json:"normalIntervalSec" yaml:"normalIntervalSec"`
	MaxConcurrentDevices int `json:"maxConcurrentDevices" yaml:"maxConcurrentDevices"`
	MinRequestIntervalMs int `json:"minRequestIntervalMs" yaml:"minRequestIntervalMs"`
}

// Phase 为非强保护档位参数。
type Phase struct {
	IntervalSec   int  `json:"intervalSec" yaml:"intervalSec"`
	AllowFullWalk bool `json:"allowFullWalk" yaml:"allowFullWalk"`
}

// SlotParams 对应中心 trade_policy.slot_params JSON。
type SlotParams struct {
	Trading   Trading `json:"trading" yaml:"trading"`
	PostClose Phase   `json:"postClose" yaml:"postClose"`
	Standard  Phase   `json:"standard" yaml:"standard"`
	Night     Phase   `json:"night" yaml:"night"`
}

// DefaultSlotParams 返回默认参数（与中心 SlotParams.defaults() 一致）：
// 交易时段核心设备 120 秒 / 其余 300 秒、并发 4、最小间隔 200 ms；其余档位 60 秒全量。
func DefaultSlotParams() SlotParams {
	return SlotParams{
		Trading:   Trading{CriticalIntervalSec: 120, NormalIntervalSec: 300, MaxConcurrentDevices: 4, MinRequestIntervalMs: 200},
		PostClose: Phase{IntervalSec: 60, AllowFullWalk: true},
		Standard:  Phase{IntervalSec: 60, AllowFullWalk: true},
		Night:     Phase{IntervalSec: 60, AllowFullWalk: true},
	}
}

// Normalize 用默认值补齐缺失或非法的字段，容忍部分字段缺失的历史副本。
func (p SlotParams) Normalize() SlotParams {
	d := DefaultSlotParams()
	if p == (SlotParams{}) {
		// 整个 slotParams 缺失：按默认值（其余档位默认允许整表）。
		return d
	}
	out := p
	if out.Trading.CriticalIntervalSec <= 0 {
		out.Trading.CriticalIntervalSec = d.Trading.CriticalIntervalSec
	}
	if out.Trading.NormalIntervalSec <= 0 {
		out.Trading.NormalIntervalSec = d.Trading.NormalIntervalSec
	}
	if out.Trading.MaxConcurrentDevices <= 0 {
		out.Trading.MaxConcurrentDevices = d.Trading.MaxConcurrentDevices
	}
	if out.Trading.MinRequestIntervalMs < 0 {
		out.Trading.MinRequestIntervalMs = d.Trading.MinRequestIntervalMs
	}
	if out.PostClose.IntervalSec <= 0 {
		out.PostClose.IntervalSec = d.PostClose.IntervalSec
	}
	if out.Standard.IntervalSec <= 0 {
		out.Standard.IntervalSec = d.Standard.IntervalSec
	}
	if out.Night.IntervalSec <= 0 {
		out.Night.IntervalSec = d.Night.IntervalSec
	}
	return out
}

// PhaseFor 返回指定档位的非强保护参数；TRADING 返回 Standard（调用方不应在 TRADING 下使用）。
func (p SlotParams) PhaseFor(slot string) Phase {
	switch slot {
	case SlotPostClose:
		return p.PostClose
	case SlotNight:
		return p.Night
	default:
		return p.Standard
	}
}

// AllowFullWalk 指定档位是否允许整表采集（walk/table）。TRADING 恒为 false，不受配置影响。
func (p SlotParams) AllowFullWalk(slot string) bool {
	if slot == SlotTrading {
		return false
	}
	return p.PhaseFor(slot).AllowFullWalk
}

// MaxConcurrentDevices 返回每站点最大并发设备数；非交易档位返回 0（不额外限制）。
func (p SlotParams) MaxConcurrentDevices(slot string) int {
	if slot == SlotTrading {
		return p.Trading.MaxConcurrentDevices
	}
	return 0
}

// MinRequestIntervalMs 返回每请求最小间隔（毫秒）；非交易档位返回 0（不额外限制）。
func (p SlotParams) MinRequestIntervalMs(slot string) int {
	if slot == SlotTrading {
		return p.Trading.MinRequestIntervalMs
	}
	return 0
}

// NormalizeSlot 规范化档位名；未知档位按 STANDARD 处理（整表采集仍需经 AllowFullWalk 判定）。
func NormalizeSlot(slot string) string {
	switch strings.ToUpper(strings.TrimSpace(slot)) {
	case SlotTrading:
		return SlotTrading
	case SlotPostClose:
		return SlotPostClose
	case SlotNight:
		return SlotNight
	default:
		return SlotStandard
	}
}

// Snapshot 是中心心跳下发的策略快照（policy 字段）。
type Snapshot struct {
	Slot         string     `json:"slot"`
	NextSwitchAt int64      `json:"nextSwitchAt"`
	TradingDay   bool       `json:"tradingDay"`
	SlotParams   SlotParams `json:"slotParams"`
}

// LocalPolicy 是本地策略副本：交易时段窗口、时区、休市日与档位参数。
type LocalPolicy struct {
	Timezone     string     `json:"timezone" yaml:"timezone"`
	Enabled      bool       `json:"enabled" yaml:"enabled"`
	TradingStart string     `json:"tradingStart" yaml:"tradingStart"`
	TradingEnd   string     `json:"tradingEnd" yaml:"tradingEnd"`
	PostCloseEnd string     `json:"postCloseEnd" yaml:"postCloseEnd"`
	NightStart   string     `json:"nightStart" yaml:"nightStart"`
	NightEnd     string     `json:"nightEnd" yaml:"nightEnd"`
	ClosedDates  []string   `json:"closedDates,omitempty" yaml:"closedDates,omitempty"`
	SlotParams   SlotParams `json:"slotParams" yaml:"slotParams"`
}

// DefaultLocalPolicy 返回默认本地策略：亚洲/上海时区，09:00–15:00 交易，15:00–15:30 收盘后，
// 22:00–06:00 夜间；交易日按周一至周五且不在休市日列表内判定。
func DefaultLocalPolicy() LocalPolicy {
	return LocalPolicy{
		Timezone:     "Asia/Shanghai",
		Enabled:      true,
		TradingStart: "09:00",
		TradingEnd:   "15:00",
		PostCloseEnd: "15:30",
		NightStart:   "22:00",
		NightEnd:     "06:00",
		SlotParams:   DefaultSlotParams(),
	}
}

// Normalize 用默认值补齐空字段。
func (l LocalPolicy) Normalize() LocalPolicy {
	d := DefaultLocalPolicy()
	if strings.TrimSpace(l.Timezone) == "" {
		l.Timezone = d.Timezone
	}
	if strings.TrimSpace(l.TradingStart) == "" {
		l.TradingStart = d.TradingStart
	}
	if strings.TrimSpace(l.TradingEnd) == "" {
		l.TradingEnd = d.TradingEnd
	}
	if strings.TrimSpace(l.PostCloseEnd) == "" {
		l.PostCloseEnd = d.PostCloseEnd
	}
	if strings.TrimSpace(l.NightStart) == "" {
		l.NightStart = d.NightStart
	}
	if strings.TrimSpace(l.NightEnd) == "" {
		l.NightEnd = d.NightEnd
	}
	l.SlotParams = l.SlotParams.Normalize()
	return l
}

// Decision 为本地档位判定结果。
type Decision struct {
	Slot         string
	NextSwitchAt int64
	TradingDay   bool
}

type window struct {
	tradingStart int // 自 0 点起的秒数
	tradingEnd   int
	postCloseEnd int
	nightStart   int
	nightEnd     int
}

func parseClock(text, field string) (int, error) {
	parts := strings.Split(strings.TrimSpace(text), ":")
	if len(parts) < 2 || len(parts) > 3 {
		return 0, fmt.Errorf("本地策略字段 %s 时间格式无效（应为 HH:mm）：%q", field, text)
	}
	h, err1 := strconv.Atoi(parts[0])
	m, err2 := strconv.Atoi(parts[1])
	s := 0
	var err3 error
	if len(parts) == 3 {
		s, err3 = strconv.Atoi(parts[2])
	}
	if err1 != nil || err2 != nil || err3 != nil || h < 0 || h > 23 || m < 0 || m > 59 || s < 0 || s > 59 {
		return 0, fmt.Errorf("本地策略字段 %s 时间格式无效（应为 HH:mm）：%q", field, text)
	}
	return h*3600 + m*60 + s, nil
}

func (l LocalPolicy) window() (window, *time.Location, error) {
	loc, err := time.LoadLocation(strings.TrimSpace(l.Timezone))
	if err != nil {
		return window{}, nil, fmt.Errorf("本地策略时区无效：%q", l.Timezone)
	}
	var w window
	if w.tradingStart, err = parseClock(l.TradingStart, "tradingStart"); err != nil {
		return w, loc, err
	}
	if w.tradingEnd, err = parseClock(l.TradingEnd, "tradingEnd"); err != nil {
		return w, loc, err
	}
	if w.postCloseEnd, err = parseClock(l.PostCloseEnd, "postCloseEnd"); err != nil {
		return w, loc, err
	}
	if w.nightStart, err = parseClock(l.NightStart, "nightStart"); err != nil {
		return w, loc, err
	}
	if w.nightEnd, err = parseClock(l.NightEnd, "nightEnd"); err != nil {
		return w, loc, err
	}
	if !(w.tradingStart < w.tradingEnd && w.tradingEnd < w.postCloseEnd) {
		return w, loc, errors.New("本地策略时间无效：要求 tradingStart < tradingEnd < postCloseEnd")
	}
	if w.nightEnd > w.tradingStart {
		return w, loc, errors.New("本地策略时间无效：nightEnd 不得晚于 tradingStart")
	}
	if w.nightStart < w.postCloseEnd {
		return w, loc, errors.New("本地策略时间无效：nightStart 不得早于 postCloseEnd")
	}
	if w.nightEnd >= w.nightStart {
		return w, loc, errors.New("本地策略时间无效：nightEnd 必须早于 nightStart")
	}
	return w, loc, nil
}

func (l LocalPolicy) isTradingDay(date time.Time) bool {
	wd := date.Weekday()
	if wd == time.Saturday || wd == time.Sunday {
		return false
	}
	key := date.Format("2006-01-02")
	for _, d := range l.ClosedDates {
		if strings.TrimSpace(d) == key {
			return false
		}
	}
	return true
}

// Decide 按本地策略副本判定 now 时刻的档位，并给出下一次切换时刻（UTC 毫秒）。
// 与中心规则一致：Enabled 为 false 时不做交易强保护，恒为 STANDARD。
func (l LocalPolicy) Decide(now time.Time) Decision {
	l = l.Normalize()
	_, loc, err := l.window()
	if err != nil {
		// 本地策略非法时采取保守策略：按交易时段处理，禁止整表采集与升级。
		return Decision{Slot: SlotTrading}
	}
	if !l.Enabled {
		return Decision{Slot: SlotStandard, TradingDay: l.isTradingDay(now.In(loc))}
	}
	w, loc, _ := l.window()
	local := now.In(loc)
	y, m, d := local.Date()
	sec := local.Hour()*3600 + local.Minute()*60 + local.Second()
	date := time.Date(y, m, d, 0, 0, 0, 0, loc)
	at := func(day time.Time, secOfDay int) int64 {
		return time.Date(day.Year(), day.Month(), day.Day(), secOfDay/3600, (secOfDay%3600)/60, secOfDay%60, 0, loc).UnixMilli()
	}
	tradingDay := l.isTradingDay(date)
	if sec >= w.nightStart || sec < w.nightEnd {
		// 22:00 之后为当天夜间，切换点为次日 nightEnd；06:00 之前为跨零点后的夜间，切换点为当天 nightEnd。
		switchDate := date
		if sec >= w.nightStart {
			switchDate = date.AddDate(0, 0, 1)
		}
		return Decision{Slot: SlotNight, NextSwitchAt: at(switchDate, w.nightEnd), TradingDay: tradingDay}
	}
	if tradingDay && l.Enabled {
		if sec < w.tradingStart {
			return Decision{Slot: SlotStandard, NextSwitchAt: at(date, w.tradingStart), TradingDay: true}
		}
		if sec < w.tradingEnd {
			return Decision{Slot: SlotTrading, NextSwitchAt: at(date, w.tradingEnd), TradingDay: true}
		}
		if sec < w.postCloseEnd {
			return Decision{Slot: SlotPostClose, NextSwitchAt: at(date, w.postCloseEnd), TradingDay: true}
		}
	}
	return Decision{Slot: SlotStandard, NextSwitchAt: at(date, w.nightStart), TradingDay: tradingDay}
}

// Effective 是某一时刻生效的档位、参数及其来源。
type Effective struct {
	Slot         string
	NextSwitchAt int64
	TradingDay   bool
	Params       SlotParams
	Source       string // "center" | "local"
}

// CollectorInterval 返回某作业在当前档位下的实际执行周期（秒）。
// 交易时段：不低于交易时段核心设备周期（作业周期 >= 该值时沿用作业周期），即周期只放宽不收紧；
// 非交易档位：不超过该档位配置的周期上限。
func (e Effective) CollectorInterval(jobIntervalSec int) int {
	p := e.Params.Normalize()
	if e.Slot == SlotTrading {
		iv := p.Trading.CriticalIntervalSec
		if jobIntervalSec > iv {
			iv = jobIntervalSec
		}
		return iv
	}
	phase := p.PhaseFor(e.Slot)
	if jobIntervalSec <= 0 || jobIntervalSec > phase.IntervalSec {
		return phase.IntervalSec
	}
	return jobIntervalSec
}

// AllowFullWalk 当前档位是否允许 walk/table 整表采集。交易时段恒为 false。
func (e Effective) AllowFullWalk() bool {
	if e.Slot == SlotTrading {
		return false
	}
	return e.Params.Normalize().AllowFullWalk(e.Slot)
}

// MaxConcurrentDevices 当前档位每站点最大并发设备数；0 表示不额外限制。
func (e Effective) MaxConcurrentDevices() int {
	return e.Params.Normalize().MaxConcurrentDevices(e.Slot)
}

// MinRequestInterval 当前档位每请求最小间隔。
func (e Effective) MinRequestInterval() time.Duration {
	return time.Duration(e.Params.Normalize().MinRequestIntervalMs(e.Slot)) * time.Millisecond
}

// AgentIntervalSec 交易主机 Agent 采样周期：交易时段自动放宽到 [120, 300] 秒。
func (e Effective) AgentIntervalSec(base int) int {
	if base <= 0 {
		base = 60
	}
	if e.Slot != SlotTrading {
		return base
	}
	if base < 120 {
		return 120
	}
	if base > 300 {
		return 300
	}
	return base
}

// ProcessTopN 交易时段暂停进程 TopN（返回 0）。
func (e Effective) ProcessTopN(n int) int {
	if e.Slot == SlotTrading || n < 0 {
		return 0
	}
	return n
}

// State 是持久化的策略副本文件内容。
type State struct {
	PolicyVersion string      `json:"policyVersion"`
	Snapshot      *Snapshot   `json:"snapshot,omitempty"`
	Local         LocalPolicy `json:"local"`
	UpdatedAt     int64       `json:"updatedAt"`
}

// Store 管理策略副本的内存状态与磁盘持久化（原子写入）。
type Store struct {
	mu    sync.RWMutex
	path  string
	state State
	now   func() time.Time
}

// OpenStore 打开（或创建）策略副本文件。文件损坏时回退到默认本地策略并以备份形式保留原文件。
func OpenStore(path string, local LocalPolicy, now func() time.Time) (*Store, error) {
	if now == nil {
		now = time.Now
	}
	local = local.Normalize()
	s := &Store{path: path, state: State{Local: local}, now: now}
	raw, err := os.ReadFile(path)
	switch {
	case err == nil:
		var st State
		if jerr := json.Unmarshal(raw, &st); jerr != nil {
			// 损坏的副本不阻塞启动：改名保留，回退到默认本地策略。
			_ = os.Rename(path, path+".corrupt")
		} else {
			st.Local = st.Local.Normalize()
			if st.Snapshot != nil {
				st.Snapshot.SlotParams = st.Snapshot.SlotParams.Normalize()
			}
			s.state = st
		}
	case errors.Is(err, os.ErrNotExist):
		// 首次启动：落盘默认副本。
		if serr := s.Save(); serr != nil {
			return nil, serr
		}
	default:
		return nil, fmt.Errorf("读取策略副本失败：%w", err)
	}
	return s, nil
}

// Snapshot 记录中心下发的策略快照并持久化。快照中各字段缺省时沿用原值/本地副本。
func (s *Store) Snapshot(policyVersion string, snap Snapshot, now time.Time) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	slot := NormalizeSlot(snap.Slot)
	snap.Slot = slot
	snap.SlotParams = snap.SlotParams.Normalize()
	s.state.PolicyVersion = policyVersion
	s.state.Snapshot = &snap
	s.state.UpdatedAt = now.UnixMilli()
	return s.saveLocked()
}

// Effective 返回 now 时刻生效的档位：优先使用中心快照（未过切换点），否则按本地副本判定。
func (s *Store) Effective(now time.Time) Effective {
	s.mu.RLock()
	defer s.mu.RUnlock()
	snap := s.state.Snapshot
	if snap != nil && snap.Slot != "" {
		// nextSwitchAt 为 0 表示中心未给出切换点，快照持续有效直到下一次心跳覆盖。
		if snap.NextSwitchAt == 0 || now.UnixMilli() < snap.NextSwitchAt {
			return Effective{Slot: NormalizeSlot(snap.Slot), NextSwitchAt: snap.NextSwitchAt, TradingDay: snap.TradingDay,
				Params: snap.SlotParams.Normalize(), Source: "center"}
		}
	}
	local := s.state.Local.Normalize()
	d := local.Decide(now)
	return Effective{Slot: d.Slot, NextSwitchAt: d.NextSwitchAt, TradingDay: d.TradingDay, Params: local.SlotParams, Source: "local"}
}

// Local 返回本地策略副本。
func (s *Store) Local() LocalPolicy {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.state.Local
}

// State 返回状态快照（副本）。
func (s *Store) State() State {
	s.mu.RLock()
	defer s.mu.RUnlock()
	st := s.state
	if st.Snapshot != nil {
		cp := *st.Snapshot
		st.Snapshot = &cp
	}
	return st
}

// Save 原子持久化当前状态。
func (s *Store) Save() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.saveLocked()
}

func (s *Store) saveLocked() error {
	dir := filepath.Dir(s.path)
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return fmt.Errorf("创建策略副本目录失败：%w", err)
	}
	data, err := json.MarshalIndent(s.state, "", "  ")
	if err != nil {
		return fmt.Errorf("序列化策略副本失败：%w", err)
	}
	tmp, err := os.CreateTemp(dir, ".policy-*.tmp")
	if err != nil {
		return fmt.Errorf("写入策略副本失败：%w", err)
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(append(data, '\n')); err != nil {
		tmp.Close()
		os.Remove(tmpName)
		return fmt.Errorf("写入策略副本失败：%w", err)
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		os.Remove(tmpName)
		return fmt.Errorf("写入策略副本失败：%w", err)
	}
	if err := tmp.Close(); err != nil {
		os.Remove(tmpName)
		return fmt.Errorf("写入策略副本失败：%w", err)
	}
	if err := os.Rename(tmpName, s.path); err != nil {
		os.Remove(tmpName)
		return fmt.Errorf("替换策略副本失败：%w", err)
	}
	return nil
}

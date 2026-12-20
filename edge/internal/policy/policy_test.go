package policy

import (
	"encoding/json"
	"os"
	"path/filepath"
	"testing"
	"time"
)

func shanghai(t *testing.T) *time.Location {
	t.Helper()
	loc, err := time.LoadLocation("Asia/Shanghai")
	if err != nil {
		t.Fatalf("加载 Asia/Shanghai 失败：%v", err)
	}
	return loc
}

// 2026-03-09 为周一，2026-03-14 为周六。
func at(t *testing.T, loc *time.Location, month time.Month, day, hour, min int) time.Time {
	t.Helper()
	return time.Date(2026, month, day, hour, min, 0, 0, loc)
}

func TestLocalPolicyDecide(t *testing.T) {
	loc := shanghai(t)
	p := DefaultLocalPolicy()
	cases := []struct {
		name     string
		now      time.Time
		policy   LocalPolicy
		wantSlot string
		wantNext time.Time
		wantDay  bool
	}{
		{"交易日盘前 STANDARD", at(t, loc, 3, 9, 8, 0), p, SlotStandard, at(t, loc, 3, 9, 9, 0), true},
		{"交易日 09:00 整切入 TRADING", at(t, loc, 3, 9, 9, 0), p, SlotTrading, at(t, loc, 3, 9, 15, 0), true},
		{"交易日盘中 TRADING", at(t, loc, 3, 9, 10, 30), p, SlotTrading, at(t, loc, 3, 9, 15, 0), true},
		{"交易日 15:00 整切入 POST_CLOSE", at(t, loc, 3, 9, 15, 0), p, SlotPostClose, at(t, loc, 3, 9, 15, 30), true},
		{"交易日盘后 15:29 POST_CLOSE", at(t, loc, 3, 9, 15, 29), p, SlotPostClose, at(t, loc, 3, 9, 15, 30), true},
		{"交易日 15:30 起 STANDARD 直到夜间", at(t, loc, 3, 9, 15, 30), p, SlotStandard, at(t, loc, 3, 9, 22, 0), true},
		{"交易日 22:00 整切入 NIGHT", at(t, loc, 3, 9, 22, 0), p, SlotNight, at(t, loc, 3, 10, 6, 0), true},
		{"交易日 23:59 NIGHT", at(t, loc, 3, 9, 23, 59), p, SlotNight, at(t, loc, 3, 10, 6, 0), true},
		{"跨零点凌晨 05:59 仍为 NIGHT", at(t, loc, 3, 10, 5, 59), p, SlotNight, at(t, loc, 3, 10, 6, 0), true},
		{"06:00 整切回 STANDARD", at(t, loc, 3, 10, 6, 0), p, SlotStandard, at(t, loc, 3, 10, 9, 0), true},
		{"周六盘中不进入 TRADING", at(t, loc, 3, 14, 10, 0), p, SlotStandard, at(t, loc, 3, 14, 22, 0), false},
		{"周六夜间仍为 NIGHT", at(t, loc, 3, 14, 23, 0), p, SlotNight, at(t, loc, 3, 15, 6, 0), false},
		{"休市日不进入 TRADING", at(t, loc, 3, 9, 10, 0), func() LocalPolicy {
			q := p
			q.ClosedDates = []string{"2026-03-09"}
			return q
		}(), SlotStandard, at(t, loc, 3, 9, 22, 0), false},
		{"关闭交易保护恒为 STANDARD", at(t, loc, 3, 9, 10, 0), func() LocalPolicy {
			q := p
			q.Enabled = false
			return q
		}(), SlotStandard, time.Time{}, true},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			got := tc.policy.Decide(tc.now)
			if got.Slot != tc.wantSlot {
				t.Fatalf("档位=%s，期望 %s", got.Slot, tc.wantSlot)
			}
			if got.TradingDay != tc.wantDay {
				t.Fatalf("交易日=%v，期望 %v", got.TradingDay, tc.wantDay)
			}
			if tc.wantNext.IsZero() {
				if got.NextSwitchAt != 0 {
					t.Fatalf("NextSwitchAt=%d，期望 0", got.NextSwitchAt)
				}
			} else if got.NextSwitchAt != tc.wantNext.UnixMilli() {
				t.Fatalf("NextSwitchAt=%s，期望 %s", time.UnixMilli(got.NextSwitchAt).In(loc), tc.wantNext)
			}
		})
	}
}

func TestLocalPolicyInvalidFallsBackToTrading(t *testing.T) {
	p := DefaultLocalPolicy()
	p.TradingEnd = "08:00" // tradingStart < tradingEnd 不成立
	got := p.Decide(time.Date(2026, 3, 9, 20, 0, 0, 0, shanghai(t)))
	if got.Slot != SlotTrading {
		t.Fatalf("非法本地策略应按 TRADING 保守处理，实际 %s", got.Slot)
	}
	p2 := DefaultLocalPolicy()
	p2.Timezone = "Not/AZone"
	if got := p2.Decide(time.Now()); got.Slot != SlotTrading {
		t.Fatalf("非法时区应按 TRADING 保守处理，实际 %s", got.Slot)
	}
}

func TestSlotParamsNormalizeAndLimits(t *testing.T) {
	var empty SlotParams
	n := empty.Normalize()
	if n != DefaultSlotParams() {
		t.Fatalf("空参数应补齐为默认值：%+v", n)
	}
	p := DefaultSlotParams()
	p.Trading.CriticalIntervalSec = 0
	p.Trading.MinRequestIntervalMs = -5
	p.Standard.IntervalSec = 0
	n = p.Normalize()
	if n.Trading.CriticalIntervalSec != 120 || n.Trading.MinRequestIntervalMs != 200 || n.Standard.IntervalSec != 60 {
		t.Fatalf("非法字段未回退默认值：%+v", n)
	}
	if n.AllowFullWalk(SlotTrading) {
		t.Fatal("TRADING 档位禁止整表采集")
	}
	// 即使配置里误把交易时段写成允许，也必须恒为 false。
	p2 := DefaultSlotParams()
	p2.Trading = Trading{CriticalIntervalSec: 120, NormalIntervalSec: 300, MaxConcurrentDevices: 4, MinRequestIntervalMs: 200}
	if p2.AllowFullWalk(SlotTrading) {
		t.Fatal("TRADING 档位禁止整表采集（不受配置影响）")
	}
	p2.Night.AllowFullWalk = false
	if p2.AllowFullWalk(SlotNight) {
		t.Fatal("NIGHT allowFullWalk=false 应生效")
	}
	if p2.AllowFullWalk(SlotPostClose) != true {
		t.Fatal("POST_CLOSE 默认允许整表")
	}
	if p2.MaxConcurrentDevices(SlotTrading) != 4 || p2.MaxConcurrentDevices(SlotStandard) != 0 {
		t.Fatal("并发设备限制仅交易时段生效")
	}
	if p2.MinRequestIntervalMs(SlotTrading) != 200 || p2.MinRequestIntervalMs(SlotNight) != 0 {
		t.Fatal("最小请求间隔仅交易时段生效")
	}
}

func TestEffectiveHelpers(t *testing.T) {
	params := DefaultSlotParams()
	tr := Effective{Slot: SlotTrading, Params: params}
	if got := tr.CollectorInterval(60); got != 120 {
		t.Fatalf("交易时段 60 秒作业应放宽到 120，实际 %d", got)
	}
	if got := tr.CollectorInterval(300); got != 300 {
		t.Fatalf("交易时段 300 秒作业保持 300，实际 %d", got)
	}
	if got := tr.CollectorInterval(0); got != 120 {
		t.Fatalf("交易时段缺省周期按 120，实际 %d", got)
	}
	if tr.AllowFullWalk() {
		t.Fatal("TRADING 不允许整表")
	}
	if tr.MaxConcurrentDevices() != 4 || tr.MinRequestInterval() != 200*time.Millisecond {
		t.Fatalf("交易时段限额不符：%d / %v", tr.MaxConcurrentDevices(), tr.MinRequestInterval())
	}
	if got := tr.AgentIntervalSec(60); got != 120 {
		t.Fatalf("交易时段 Agent 周期 60 应放宽到 120，实际 %d", got)
	}
	if got := tr.AgentIntervalSec(600); got != 300 {
		t.Fatalf("交易时段 Agent 周期 600 应收敛到 300，实际 %d", got)
	}
	if got := tr.AgentIntervalSec(180); got != 180 {
		t.Fatalf("交易时段 Agent 周期 180 保持 180，实际 %d", got)
	}
	if tr.ProcessTopN(5) != 0 {
		t.Fatal("交易时段进程 TopN 应暂停")
	}
	std := Effective{Slot: SlotStandard, Params: params}
	if got := std.CollectorInterval(300); got != 60 {
		t.Fatalf("标准时段 300 秒作业应收敛到 60，实际 %d", got)
	}
	if got := std.CollectorInterval(30); got != 30 {
		t.Fatalf("标准时段 30 秒作业保持 30，实际 %d", got)
	}
	if !std.AllowFullWalk() || std.MaxConcurrentDevices() != 0 || std.MinRequestInterval() != 0 {
		t.Fatal("标准时段应允许整表且无额外限额")
	}
	if std.AgentIntervalSec(60) != 60 || std.ProcessTopN(5) != 5 {
		t.Fatal("标准时段 Agent 参数不应被放宽")
	}
	if std.AgentIntervalSec(0) != 60 {
		t.Fatal("非法 Agent 周期按 60 处理")
	}
}

func TestNormalizeSlot(t *testing.T) {
	cases := map[string]string{"trading": SlotTrading, " Post_Close ": SlotPostClose, "NIGHT": SlotNight, "standard": SlotStandard, "???": SlotStandard, "": SlotStandard}
	for in, want := range cases {
		if got := NormalizeSlot(in); got != want {
			t.Fatalf("NormalizeSlot(%q)=%s，期望 %s", in, got, want)
		}
	}
}

func TestStoreSnapshotPriorityAndPersistence(t *testing.T) {
	loc := shanghai(t)
	dir := t.TempDir()
	path := filepath.Join(dir, "policy.json")
	now := at(t, loc, 3, 9, 10, 30) // 交易日盘中
	clock := func() time.Time { return now }

	store, err := OpenStore(path, DefaultLocalPolicy(), clock)
	if err != nil {
		t.Fatalf("OpenStore: %v", err)
	}
	// 首次打开落盘默认副本。
	if _, err := os.Stat(path); err != nil {
		t.Fatalf("策略副本文件未创建：%v", err)
	}
	// 无快照时按本地副本判定 → TRADING。
	eff := store.Effective(now)
	if eff.Slot != SlotTrading || eff.Source != "local" {
		t.Fatalf("无快照应按本地副本判定为 TRADING/local，实际 %s/%s", eff.Slot, eff.Source)
	}

	// 中心快照（未过切换点）优先。
	switchAt := now.Add(2 * time.Hour)
	snapParams := DefaultSlotParams()
	snapParams.Trading.MaxConcurrentDevices = 2
	if err := store.Snapshot("v-7", Snapshot{Slot: "standard", NextSwitchAt: switchAt.UnixMilli(), TradingDay: true, SlotParams: snapParams}, now); err != nil {
		t.Fatalf("Snapshot: %v", err)
	}
	eff = store.Effective(now)
	if eff.Slot != SlotStandard || eff.Source != "center" || eff.MaxConcurrentDevices() != 0 {
		t.Fatalf("未过切换点应以中心快照为准：%+v", eff)
	}
	if eff.Params.Trading.MaxConcurrentDevices != 2 {
		t.Fatalf("中心快照参数未保存：%+v", eff.Params)
	}

	// 重新打开后快照仍在。
	store2, err := OpenStore(path, DefaultLocalPolicy(), clock)
	if err != nil {
		t.Fatalf("重新打开失败：%v", err)
	}
	st := store2.State()
	if st.PolicyVersion != "v-7" || st.Snapshot == nil || st.Snapshot.Slot != SlotStandard {
		t.Fatalf("重新打开后快照丢失：%+v", st)
	}

	// 过了切换点（中心不可达）→ 回退到本地副本判定，交易时段保护仍然生效。
	after := switchAt.Add(time.Second)
	eff = store2.Effective(after)
	if eff.Slot != SlotTrading || eff.Source != "local" {
		t.Fatalf("快照过期后应按本地副本降档为 TRADING，实际 %s/%s", eff.Slot, eff.Source)
	}

	// nextSwitchAt 为 0 的快照持续有效。
	if err := store2.Snapshot("v-8", Snapshot{Slot: SlotNight}, after); err != nil {
		t.Fatalf("Snapshot: %v", err)
	}
	if eff := store2.Effective(after.Add(48 * time.Hour)); eff.Slot != SlotNight || eff.Source != "center" {
		t.Fatalf("nextSwitchAt=0 的快照应持续有效，实际 %s/%s", eff.Slot, eff.Source)
	}
}

func TestStoreCorruptFileAndPartialFields(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "policy.json")
	if err := os.WriteFile(path, []byte("{not-json"), 0o600); err != nil {
		t.Fatal(err)
	}
	store, err := OpenStore(path, DefaultLocalPolicy(), nil)
	if err != nil {
		t.Fatalf("损坏副本不应阻塞启动：%v", err)
	}
	if _, err := os.Stat(path + ".corrupt"); err != nil {
		t.Fatalf("损坏副本应改名保留：%v", err)
	}
	if store.Local().Timezone != "Asia/Shanghai" {
		t.Fatalf("应回退到默认本地策略：%+v", store.Local())
	}

	// 部分字段缺失的副本：补齐默认值，且 missing 的 slotParams 不导致除零或空配置。
	path2 := filepath.Join(dir, "partial.json")
	partial := `{"policyVersion":"v1","local":{"timezone":"Asia/Shanghai","enabled":true},"snapshot":{"slot":"TRADING","nextSwitchAt":0,"tradingDay":true,"slotParams":{"trading":{"criticalIntervalSec":0}}}}`
	if err := os.WriteFile(path2, []byte(partial), 0o600); err != nil {
		t.Fatal(err)
	}
	store2, err := OpenStore(path2, DefaultLocalPolicy(), nil)
	if err != nil {
		t.Fatalf("部分字段副本打开失败：%v", err)
	}
	eff := store2.Effective(time.Now())
	if eff.Slot != SlotTrading {
		t.Fatalf("快照档位应保留，实际 %s", eff.Slot)
	}
	if eff.Params.Trading.CriticalIntervalSec != 120 || eff.Params.Trading.MaxConcurrentDevices != 4 {
		t.Fatalf("缺失的 slotParams 字段应补齐默认值：%+v", eff.Params)
	}
	if eff.AllowFullWalk() {
		t.Fatal("TRADING 不允许整表")
	}
	// 本地策略时间字段被补齐为默认值。
	if store2.Local().TradingStart != "09:00" || store2.Local().NightEnd != "06:00" {
		t.Fatalf("本地策略时间字段应补齐默认值：%+v", store2.Local())
	}
	raw, _ := json.Marshal(store2.State())
	if len(raw) == 0 {
		t.Fatal("State 不可序列化")
	}
}

func TestOpenStoreInvalidDirectory(t *testing.T) {
	dir := t.TempDir()
	// 把父路径指向一个普通文件，制造无法创建目录的错误。
	file := filepath.Join(dir, "plain")
	if err := os.WriteFile(file, []byte("x"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := OpenStore(filepath.Join(file, "sub", "policy.json"), DefaultLocalPolicy(), nil); err == nil {
		t.Fatal("无法创建目录时应返回错误")
	}
}

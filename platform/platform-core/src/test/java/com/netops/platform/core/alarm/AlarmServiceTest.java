package com.netops.platform.core.alarm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.ErrorCodes;
import com.netops.platform.core.common.PageResult;
import com.netops.platform.core.event.Event;
import com.netops.platform.core.event.EventBus;
import com.netops.platform.core.event.Topics;
import com.netops.platform.core.support.TestDatabase;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class AlarmServiceTest {

    @TempDir
    Path dir;
    private JdbcTemplate jdbc;
    private EventBus bus;
    private List<Event> events;
    private AlarmService alarms;

    @BeforeEach
    void setUp() {
        jdbc = TestDatabase.open(dir, "alarm.db");
        bus = new EventBus();
        events = new ArrayList<>();
        bus.subscribe(Topics.ALL, events::add);
        alarms = new AlarmService(jdbc, bus);
    }

    @Test
    void raiseWithSingleCycleActivatesImmediatelyAndPublishesEvent() {
        AlarmEvent a = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "设备离线：核心交换机", "device_offline:d-1", 1, 1000L);
        assertEquals(AlarmState.ACTIVE.code(), a.state());
        assertEquals(1, a.count());
        assertEquals(1000L, a.firstAt());
        assertEquals("s-01", a.siteId());
        assertTrue(a.id().matches("a-[0-9a-f]{8}"));
        assertEquals(1, events.size());
        assertEquals(Topics.ALARM_RAISED, events.get(0).topic());
        assertEquals(a.id(), events.get(0).payload().get("alarmId"));
        assertEquals("P2", events.get(0).payload().get("level"));
    }

    @Test
    void repeatedRaiseMergesIntoOpenAlarmAndCounts() {
        AlarmEvent first = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 1000L);
        AlarmEvent second = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t2", "k-1", 1, 2000L);
        assertEquals(first.id(), second.id());
        assertEquals(2, second.count());
        assertEquals(1000L, second.firstAt());
        assertEquals(2000L, second.lastAt());
        assertEquals("t2", second.title());
        // 合并不会再发 raised 事件
        assertEquals(1, events.size());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM alarm_event", Integer.class));
    }

    @Test
    void pendingAlarmNeedsConfirmCyclesBeforeActivating() {
        AlarmEvent p1 = alarms.raise("s-01", "d-1", null, "cpu_high", "P3", "CPU 高", "cpu:d-1", 3, 1000L);
        assertEquals(AlarmState.PENDING.code(), p1.state());
        assertTrue(events.isEmpty());

        AlarmEvent p2 = alarms.raise("s-01", "d-1", null, "cpu_high", "P3", "CPU 高", "cpu:d-1", 3, 2000L);
        assertEquals(AlarmState.PENDING.code(), p2.state());
        assertTrue(events.isEmpty());

        AlarmEvent p3 = alarms.raise("s-01", "d-1", null, "cpu_high", "P3", "CPU 高", "cpu:d-1", 3, 3000L);
        assertEquals(AlarmState.ACTIVE.code(), p3.state());
        assertEquals(3, p3.count());
        assertEquals(1, events.size());
        assertEquals(Topics.ALARM_RAISED, events.get(0).topic());

        AlarmEvent p4 = alarms.raise("s-01", "d-1", null, "cpu_high", "P3", "CPU 高", "cpu:d-1", 3, 4000L);
        assertEquals(AlarmState.ACTIVE.code(), p4.state());
        assertEquals(4, p4.count());
        assertEquals(1, events.size());
    }

    @Test
    void recoverMovesActiveAlarmToRecoveredAndPublishesEvent() {
        AlarmEvent a = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 1000L);
        events.clear();

        AlarmEvent r = alarms.recover("k-1", 5000L).orElseThrow();
        assertEquals(a.id(), r.id());
        assertEquals(AlarmState.RECOVERED.code(), r.state());
        assertEquals(5000L, r.recoveredAt());
        assertEquals(1, events.size());
        assertEquals(Topics.ALARM_RECOVERED, events.get(0).topic());

        // 已恢复后再次恢复返回空，不重复发事件
        assertTrue(alarms.recover("k-1", 6000L).isEmpty());
        assertEquals(1, events.size());

        // 恢复后再次触发会创建新的告警实例
        AlarmEvent again = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 7000L);
        assertNotNull(again.id());
        assertTrue(!again.id().equals(a.id()));
        assertEquals(AlarmState.ACTIVE.code(), again.state());
    }

    @Test
    void pendingAlarmRecoverDoesNotPublishRecoveredEvent() {
        alarms.raise("s-01", "d-1", null, "cpu_high", "P3", "CPU 高", "cpu:d-1", 3, 1000L);
        AlarmEvent r = alarms.recover("cpu:d-1", 2000L).orElseThrow();
        assertEquals(AlarmState.RECOVERED.code(), r.state());
        assertTrue(events.isEmpty());
    }

    @Test
    void ackAndClearRespectStateMachine() {
        AlarmEvent a = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 1000L);

        AlarmEvent acked = alarms.ack(a.id(), "u-1", "已知晓，处理中", 2000L);
        assertEquals(AlarmState.ACKED.code(), acked.state());
        assertEquals("u-1", acked.ackedBy());
        assertEquals(2000L, acked.ackedAt());
        assertEquals("已知晓，处理中", acked.ackedNote());
        // 重复确认幂等
        assertEquals(AlarmState.ACKED.code(), alarms.ack(a.id(), "u-2", "x", 3000L).state());

        // 已确认的告警仍可恢复
        AlarmEvent recovered = alarms.recover("k-1", 4000L).orElseThrow();
        assertEquals(AlarmState.RECOVERED.code(), recovered.state());

        // 已恢复的告警不允许确认
        ApiException ex = assertThrows(ApiException.class, () -> alarms.ack(a.id(), "u-1", null, 5000L));
        assertEquals(ErrorCodes.CONFLICT, ex.getCode());
        assertEquals(409, ex.getHttpStatus());

        AlarmEvent cleared = alarms.clear(a.id(), 6000L);
        assertEquals(AlarmState.CLEARED.code(), cleared.state());
        assertEquals(6000L, cleared.clearedAt());
        // 重复清除幂等
        assertEquals(6000L, alarms.clear(a.id(), 7000L).clearedAt());
    }

    @Test
    void missingAlarmReturnsNotFound() {
        ApiException ex = assertThrows(ApiException.class, () -> alarms.ack("a-missing", "u-1", null, 1L));
        assertEquals(ErrorCodes.NOT_FOUND, ex.getCode());
        assertEquals(ErrorCodes.NOT_FOUND, assertThrows(ApiException.class, () -> alarms.clear("a-missing", 1L)).getCode());
    }

    @Test
    void clearWorksFromAnyState() {
        AlarmEvent a = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 1000L);
        AlarmEvent c = alarms.clear(a.id(), 2000L);
        assertEquals(AlarmState.CLEARED.code(), c.state());
        assertNull(c.ackedAt());
        // 清除后可重新触发
        AlarmEvent next = alarms.raise("s-01", "d-1", null, "device_offline", "P2", "t", "k-1", 1, 3000L);
        assertTrue(!next.id().equals(a.id()));
    }

    @Test
    void autoArchiveClearsOldRecoveredAlarmsOnly() {
        AlarmEvent old = alarms.raise("s-01", "d-1", null, "t", "P2", "old", "k-old", 1, 1000L);
        alarms.recover("k-old", 2000L);
        AlarmEvent recent = alarms.raise("s-01", "d-1", null, "t", "P2", "recent", "k-recent", 1, 1000L);
        alarms.recover("k-recent", 90_000L);
        alarms.raise("s-01", "d-1", null, "t", "P2", "active", "k-active", 1, 1000L);

        // 保留期 60 秒：old 恢复于 2000，now=100000 → 归档；recent 恢复于 90000 → 保留
        int archived = alarms.autoArchive(100_000L, 60_000L);
        assertEquals(1, archived);
        assertEquals(AlarmState.CLEARED.code(), alarms.findById(old.id()).orElseThrow().state());
        assertEquals(100_000L, alarms.findById(old.id()).orElseThrow().clearedAt());
        assertEquals(AlarmState.RECOVERED.code(), alarms.findById(recent.id()).orElseThrow().state());
        assertEquals(AlarmState.ACTIVE.code(), alarms.findOpen("k-active").orElseThrow().state());
    }

    @Test
    void listFiltersAndPaginates() {
        alarms.raise("s-01", "d-1", null, "device_offline", "P2", "a", "k1", 1, 1000L);
        alarms.raise("s-01", "d-2", null, "device_offline", "P2", "b", "k2", 1, 2000L);
        alarms.raise("s-02", "d-3", null, "clock_skew", "P3", "c", "k3", 1, 3000L);
        AlarmEvent rec = alarms.raise("s-01", "d-4", null, "device_offline", "P2", "d", "k4", 1, 4000L);
        alarms.recover("k4", 5000L);

        // 站点范围：仅 s-01 → 3 条；空集合 → 0 条；null → 全部 4 条
        PageResult<AlarmEvent> s01 = alarms.list(new AlarmFilter(List.of("s-01"), null, null, null, null, null, null, 1, 20));
        assertEquals(3, s01.total());
        assertEquals(3, s01.items().size());
        PageResult<AlarmEvent> none = alarms.list(new AlarmFilter(List.of(), null, null, null, null, null, null, 1, 20));
        assertEquals(0, none.total());
        assertTrue(none.items().isEmpty());
        assertEquals(4, alarms.list(new AlarmFilter(null, null, null, null, null, null, null, 1, 20)).total());

        // 状态 open 仅含 pending/active/acked
        assertEquals(3, alarms.list(new AlarmFilter(null, "open", null, null, null, null, null, 1, 20)).total());
        assertEquals(1, alarms.list(new AlarmFilter(null, "recovered", null, null, null, null, null, 1, 20)).total());

        // 级别 + 设备过滤
        assertEquals(1, alarms.list(new AlarmFilter(null, null, "P3", null, null, null, null, 1, 20)).total());
        assertEquals(1, alarms.list(new AlarmFilter(null, null, null, "d-2", null, null, null, 1, 20)).total());
        // 类型过滤
        assertEquals(1, alarms.list(new AlarmFilter(null, null, null, null, "clock_skew", null, null, 1, 20)).total());
        // 时间范围（按最近触发时间）
        assertEquals(2, alarms.list(new AlarmFilter(null, null, null, null, null, 3000L, 5000L, 1, 20)).total());

        // 分页与倒序（last_at 最大在前）
        PageResult<AlarmEvent> page1 = alarms.list(new AlarmFilter(null, null, null, null, null, null, null, 1, 2));
        PageResult<AlarmEvent> page2 = alarms.list(new AlarmFilter(null, null, null, null, null, null, null, 2, 2));
        assertEquals(4, page1.total());
        assertEquals(2, page1.items().size());
        assertEquals(2, page2.items().size());
        // 恢复时 last_at 更新为恢复时刻（5000），排在首位
        assertEquals(5000L, page1.items().get(0).lastAt());
        assertEquals(rec.id(), page1.items().get(0).id());
        assertTrue(page1.items().get(1).lastAt() >= page2.items().get(0).lastAt());
        assertNotNull(rec.id());
    }

    @Test
    void validatesInputs() {
        assertThrows(IllegalArgumentException.class, () -> alarms.raise("s-01", "d", null, "t", "P2", "x", " ", 1, 1L));
        assertThrows(IllegalArgumentException.class, () -> alarms.raise(" ", "d", null, "t", "P2", "x", "k", 1, 1L));
        assertThrows(IllegalArgumentException.class, () -> alarms.raise("s-01", "d", null, " ", "P2", "x", "k", 1, 1L));
        assertThrows(IllegalArgumentException.class, () -> new AlarmFilter(null, "bogus", null, null, null, null, null, 1, 20));
        assertThrows(IllegalArgumentException.class, () -> new AlarmFilter(null, null, null, null, null, 10L, 5L, 1, 20));
        AlarmFilter clamped = new AlarmFilter(null, " ACTIVE ", null, "", null, null, null, 0, 9999);
        assertEquals("active", clamped.state());
        assertEquals(1, clamped.page());
        assertEquals(AlarmFilter.MAX_SIZE, clamped.size());
        assertNull(clamped.deviceId());
        assertEquals(5, new AlarmFilter(Set.of("s-01"), null, null, null, null, null, null, 1, 5).size());
    }
}

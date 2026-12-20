package com.netops.platform.api.alarm;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.alarm.AlarmEvent;
import com.netops.platform.core.alarm.AlarmFilter;
import com.netops.platform.core.alarm.AlarmService;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.PageResult;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 告警接口：列表（状态、级别、站点、设备、类型、时间范围）、确认、清除。
 * 列表自动按当前用户站点范围过滤；单条操作对站点范围外的告警返回 403 NOP-2103。
 */
@RestController
@RequestMapping("/api/v1/alarms")
public class AlarmController {

    private static final Set<String> LEVELS = Set.of("P1", "P2", "P3", "P4");

    private final AlarmService alarms;
    private final AuditService audit;
    private final Clock clock;

    public AlarmController(AlarmService alarms, AuditService audit, Clock clock) {
        this.alarms = alarms;
        this.audit = audit;
        this.clock = clock;
    }

    public record AckRequest(String note) {
    }

    @GetMapping
    public ApiResponse<PageResult<AlarmEvent>> list(@RequestParam(required = false) String state,
                                                    @RequestParam(required = false) String level,
                                                    @RequestParam(required = false) String siteId,
                                                    @RequestParam(required = false) String deviceId,
                                                    @RequestParam(required = false) String type,
                                                    @RequestParam(required = false) Long from,
                                                    @RequestParam(required = false) Long to,
                                                    @RequestParam(required = false) Integer page,
                                                    @RequestParam(required = false) Integer size) {
        AuthContext.requirePermission(Permissions.ALARM_READ);
        Collection<String> siteIds;
        String siteFilter = Validate.optional(siteId, "siteId", 64);
        if (siteFilter != null) {
            AuthContext.requireSite(siteFilter);
            siteIds = List.of(siteFilter);
        } else {
            siteIds = AuthContext.siteFilter();
        }
        String lv = Validate.optional(level, "level", 8);
        if (lv != null) {
            lv = lv.toUpperCase();
            if (!LEVELS.contains(lv)) {
                throw ApiException.validation("level 取值无效：" + level + "（可选：P1、P2、P3、P4）");
            }
        }
        AlarmFilter filter = new AlarmFilter(siteIds, state, lv, Validate.optional(deviceId, "deviceId", 64),
                Validate.optional(type, "type", 64), from, to, Validate.page(page), Validate.size(size));
        return ApiResponse.ok(alarms.list(filter));
    }

    @PostMapping("/{id}/ack")
    public ApiResponse<AlarmEvent> ack(@PathVariable String id, @RequestBody(required = false) AckRequest request,
                                       HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.ALARM_HANDLE);
        String note = request == null ? null : Validate.optional(request.note(), "note", 500);
        AlarmEvent before = requireAlarm(id);
        long now = clock.millis();
        AlarmEvent after = alarms.ack(id, principal.actorId(), note, now);
        Map<String, Object> beforeSnapshot = new LinkedHashMap<>();
        beforeSnapshot.put("state", before.state());
        Map<String, Object> afterSnapshot = new LinkedHashMap<>();
        afterSnapshot.put("state", after.state());
        afterSnapshot.put("note", note);
        audit.record(before.siteId(), principal.actorId(), "alarm.ack", "alarm", id, beforeSnapshot, afterSnapshot,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(after);
    }

    @PostMapping("/{id}/clear")
    public ApiResponse<AlarmEvent> clear(@PathVariable String id, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.ALARM_HANDLE);
        AlarmEvent before = requireAlarm(id);
        AlarmEvent after = alarms.clear(id, clock.millis());
        Map<String, Object> beforeSnapshot = new LinkedHashMap<>();
        beforeSnapshot.put("state", before.state());
        Map<String, Object> afterSnapshot = new LinkedHashMap<>();
        afterSnapshot.put("state", after.state());
        audit.record(before.siteId(), principal.actorId(), "alarm.clear", "alarm", id, beforeSnapshot, afterSnapshot,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(after);
    }

    private AlarmEvent requireAlarm(String id) {
        AlarmEvent alarm = alarms.findById(id).orElseThrow(() -> ApiException.notFound("告警不存在：" + id));
        AuthContext.requireSite(alarm.siteId());
        return alarm;
    }
}

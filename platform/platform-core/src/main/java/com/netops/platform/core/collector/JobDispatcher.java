package com.netops.platform.core.collector;

import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.profile.CompileRequest;
import com.netops.platform.core.profile.Job;
import com.netops.platform.core.profile.JobCompiler;
import com.netops.platform.core.profile.ResolvedProfile;
import com.netops.platform.core.schedule.PolicyRepository;
import com.netops.platform.core.schedule.SlotDecision;
import com.netops.platform.core.schedule.SlotPolicyService;
import com.netops.platform.core.schedule.TradeCalendar;
import com.netops.platform.core.schedule.TradePolicy;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 站点级作业调度：按站点时区、交易日历与策略计算档位，并为站点下每个启用设备编译 job/v0 作业。
 *
 * <p>作业 ID 规则：{@code j-<deviceId>}（如 {@code j-d-1a2b3c4d}），同一设备多次下发 ID 稳定，
 * 便于结果幂等入库与问题排查。M0 每次心跳全量下发作业（单站点规模 ≤ 数百台，报文很小）。
 */
@Service
public class JobDispatcher {

    private static final Logger log = LoggerFactory.getLogger(JobDispatcher.class);

    private final JdbcTemplate jdbc;
    private final DeviceProfileResolver profileResolver;
    private final JobCompiler compiler;
    private final SlotPolicyService slotPolicy;
    private final TradeCalendar calendar;
    private final PolicyRepository policies;

    public JobDispatcher(JdbcTemplate jdbc, DeviceProfileResolver profileResolver, JobCompiler compiler,
                         SlotPolicyService slotPolicy, TradeCalendar calendar, PolicyRepository policies) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.profileResolver = Objects.requireNonNull(profileResolver, "profileResolver");
        this.compiler = Objects.requireNonNull(compiler, "compiler");
        this.slotPolicy = Objects.requireNonNull(slotPolicy, "slotPolicy");
        this.calendar = Objects.requireNonNull(calendar, "calendar");
        this.policies = Objects.requireNonNull(policies, "policies");
    }

    /** 计算站点在指定时刻的档位并编译全部作业。 */
    public SiteDispatch dispatch(String siteId, Instant now) {
        SiteRow site = loadSite(siteId);
        PolicyRepository.PolicyRow policyRow = policies.loadRow(site.policyId());
        TradePolicy policy = policyRow.policy();
        SlotDecision decision = slotPolicy.decide(now, zoneOf(site.timezone()), policy, calendar, site.calendarCode());

        List<Job> jobs = new ArrayList<>();
        for (DeviceRow d : loadDevices(siteId)) {
            try {
                ResolvedProfile resolved = profileResolver.resolve(d.profileCode(), d.model(), d.profileVersion());
                CompileRequest request = new CompileRequest(jobIdFor(d.id()), siteId, d.id(), d.mgmtIp(), d.credentialRef(),
                        resolved, decision.slot(), d.critical(), policy.slotParams(), null, null);
                compiler.compile(request).ifPresent(jobs::add);
            } catch (RuntimeException e) {
                log.warn("设备作业编译失败，已跳过：deviceId={}，原因={}", d.id(), e.toString());
            }
        }
        return new SiteDispatch(siteId, decision.slot(), decision.nextSwitchAt(), decision.tradingDay(),
                policyRow.version(), policy.slotParams(), jobs);
    }

    /** 设备作业 ID：j- 前缀 + 设备 ID（如 j-d-1a2b3c4d）。 */
    public static String jobIdFor(String deviceId) {
        return "j-" + deviceId;
    }

    public SiteRow loadSite(String siteId) {
        List<SiteRow> rows = jdbc.query(
                "SELECT id, code, name, timezone, access_mode, calendar_code, policy_id FROM site WHERE id = ? AND deleted_at IS NULL",
                (rs, i) -> new SiteRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5), rs.getString(6), rs.getString(7)), siteId);
        if (rows.isEmpty()) {
            throw ApiException.notFound("站点不存在：" + siteId);
        }
        return rows.get(0);
    }

    public List<DeviceRow> loadDevices(String siteId) {
        return jdbc.query("SELECT id, site_id, name, mgmt_ip, model, profile_code, profile_version, credential_ref, "
                        + "is_critical, ha_group_id, ha_role, last_seen_at, last_status, enabled, deleted_at "
                        + "FROM device WHERE site_id = ? AND deleted_at IS NULL AND enabled = 1 ORDER BY id",
                (rs, i) -> new DeviceRow(
                        rs.getString("id"), rs.getString("site_id"), rs.getString("name"), rs.getString("mgmt_ip"),
                        rs.getString("model"), rs.getString("profile_code"), rs.getString("profile_version"),
                        rs.getString("credential_ref"), rs.getInt("is_critical") != 0, rs.getString("ha_group_id"),
                        rs.getString("ha_role"), nullableLong(rs, "last_seen_at"), rs.getString("last_status"),
                        rs.getInt("enabled") != 0, nullableLong(rs, "deleted_at")), siteId);
    }

    private static ZoneId zoneOf(String timezone) {
        try {
            return timezone == null || timezone.isBlank() ? ZoneId.of("Asia/Shanghai") : ZoneId.of(timezone.trim());
        } catch (RuntimeException e) {
            log.warn("站点时区无效，按 Asia/Shanghai 处理：timezone={}", timezone);
            return ZoneId.of("Asia/Shanghai");
        }
    }

    private static Long nullableLong(java.sql.ResultSet rs, String column) throws java.sql.SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    /** 站点调度相关字段。 */
    public record SiteRow(String id, String code, String name, String timezone, String accessMode,
                          String calendarCode, String policyId) {
    }
}

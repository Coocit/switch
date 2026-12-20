package com.netops.platform.core.schedule;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 交易时段策略读取（{@code trade_policy} 表）。策略不存在时回退到默认策略，保证调度不中断。
 */
@Component
public class PolicyRepository {

    private final JdbcTemplate jdbc;

    public PolicyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 加载生效策略；不存在时返回默认策略。 */
    public TradePolicy load(String policyId) {
        return loadRow(policyId).policy();
    }

    /**
     * 加载策略及其版本标识（{@code <id>@<updated_at>}，供边缘判断策略副本是否过期）。
     */
    public PolicyRow loadRow(String policyId) {
        String id = policyId == null || policyId.isBlank() ? "default" : policyId.trim();
        List<PolicyRow> rows = jdbc.query(
                "SELECT id, name, trading_start, trading_end, post_close_end, night_start, night_end, enabled, slot_params, updated_at "
                        + "FROM trade_policy WHERE id = ?",
                (rs, i) -> map(rs), id);
        if (rows.isEmpty()) {
            TradePolicy fallback = TradePolicy.defaults();
            return new PolicyRow(fallback, fallback.id() + "@0");
        }
        return rows.get(0);
    }

    private static PolicyRow map(ResultSet rs) throws SQLException {
        TradePolicy policy = new TradePolicy(
                rs.getString("id"),
                rs.getString("name"),
                TradePolicy.parseTime(rs.getString("trading_start"), "trading_start"),
                TradePolicy.parseTime(rs.getString("trading_end"), "trading_end"),
                TradePolicy.parseTime(rs.getString("post_close_end"), "post_close_end"),
                TradePolicy.parseTime(rs.getString("night_start"), "night_start"),
                TradePolicy.parseTime(rs.getString("night_end"), "night_end"),
                rs.getInt("enabled") != 0,
                SlotParams.fromJson(rs.getString("slot_params")));
        long updatedAt = rs.getLong("updated_at");
        boolean wasNull = rs.wasNull();
        return new PolicyRow(policy, policy.id() + "@" + (wasNull ? 0 : updatedAt));
    }

    /** 策略及其版本标识。 */
    public record PolicyRow(TradePolicy policy, String version) {
    }
}

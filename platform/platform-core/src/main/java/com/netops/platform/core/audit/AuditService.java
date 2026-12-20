package com.netops.platform.core.audit;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

/**
 * 审计服务：只追加（无更新、无删除方法），对应 {@code audit_log} 表。
 * 关键写操作在业务完成后调用 {@link #record} 记录操作人、对象、前后快照与来源 IP。
 */
@Service
public class AuditService {

    private static final String INSERT_SQL = "INSERT INTO audit_log "
            + "(site_id, user_id, action, object_type, object_id, \"before\", \"after\", ip, trace_id, at) "
            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private static final String SELECT_SQL = "SELECT id, site_id, user_id, action, object_type, object_id, "
            + "\"before\", \"after\", ip, trace_id, at FROM audit_log";

    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Autowired
    public AuditService(JdbcTemplate jdbc, ObjectMapper mapper) {
        this(jdbc, mapper, Clock.systemUTC());
    }

    public AuditService(JdbcTemplate jdbc, ObjectMapper mapper, Clock clock) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 追加入口（无前后快照）。 */
    public long record(String siteId, String userId, String action, String objectType, String objectId,
                       String ip, String traceId) {
        return record(siteId, userId, action, objectType, objectId, null, null, ip, traceId);
    }

    /**
     * 追加一条审计记录。
     *
     * @param before 变更前快照（可序列化为 JSON 的对象，可为 null）
     * @param after  变更后快照（可序列化为 JSON 的对象，可为 null）
     * @return 新记录的自增序号
     */
    public long record(String siteId, String userId, String action, String objectType, String objectId,
                       Object before, Object after, String ip, String traceId) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("审计动作不能为空");
        }
        long at = clock.millis();
        String beforeJson = toJson(before);
        String afterJson = toJson(after);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(INSERT_SQL, Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, siteId);
            ps.setString(2, userId);
            ps.setString(3, action);
            ps.setString(4, objectType);
            ps.setString(5, objectId);
            ps.setString(6, beforeJson);
            ps.setString(7, afterJson);
            ps.setString(8, ip);
            ps.setString(9, traceId);
            ps.setLong(10, at);
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        return key == null ? -1L : key.longValue();
    }

    /** 按条件检索审计记录（按时间倒序）。 */
    public List<AuditEntry> search(AuditFilter filter) {
        Objects.requireNonNull(filter, "filter");
        StringBuilder sql = new StringBuilder(SELECT_SQL).append(" WHERE 1 = 1");
        List<Object> args = new ArrayList<>();
        if (filter.siteId() != null) {
            sql.append(" AND site_id = ?");
            args.add(filter.siteId());
        }
        if (filter.userId() != null) {
            sql.append(" AND user_id = ?");
            args.add(filter.userId());
        }
        if (filter.action() != null) {
            sql.append(" AND action = ?");
            args.add(filter.action());
        }
        if (filter.objectType() != null) {
            sql.append(" AND object_type = ?");
            args.add(filter.objectType());
        }
        if (filter.objectId() != null) {
            sql.append(" AND object_id = ?");
            args.add(filter.objectId());
        }
        if (filter.fromAt() != null) {
            sql.append(" AND at >= ?");
            args.add(filter.fromAt());
        }
        if (filter.toAt() != null) {
            sql.append(" AND at <= ?");
            args.add(filter.toAt());
        }
        sql.append(" ORDER BY at DESC, id DESC LIMIT ? OFFSET ?");
        args.add(filter.limit());
        args.add(filter.offset());
        return jdbc.query(sql.toString(), (rs, i) -> new AuditEntry(
                rs.getLong("id"),
                rs.getString("site_id"),
                rs.getString("user_id"),
                rs.getString("action"),
                rs.getString("object_type"),
                rs.getString("object_id"),
                rs.getString("before"),
                rs.getString("after"),
                rs.getString("ip"),
                rs.getString("trace_id"),
                rs.getLong("at")), args.toArray());
    }

    private String toJson(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("审计快照序列化失败：" + e.getOriginalMessage(), e);
        }
    }
}

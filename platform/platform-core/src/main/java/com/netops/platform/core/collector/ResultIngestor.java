package com.netops.platform.core.collector;

import com.netops.platform.core.monitor.MonitorService;
import com.netops.platform.core.profile.DerivedCalculator;
import com.netops.platform.core.profile.InterfaceTableSpec;
import com.netops.platform.core.profile.MetricSpec;
import com.netops.platform.core.profile.ResolvedProfile;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 结果入库：把 result/v0 解析为分钟级指标点（{@code metric_point}）与端口状态（{@code device_port}）。
 *
 * <p>处理规则：
 * <ol>
 *   <li>校验协议标识、设备存在且属于采集器所在站点；</li>
 *   <li>采集失败结果（error 非空）只返回状态，不更新设备在线状态，也不写指标；</li>
 *   <li>按设备生效 Profile 把返回值映射为指标：get 取精确 OID，walk 按索引前缀匹配并按 agg 汇总（max/min/sum/avg/last），
 *       端口类指标按索引逐条写入（port_id = ifIndex）；单位换算按 {@code scale}；</li>
 *   <li>派生指标（如思科内存使用率）在标量指标齐备后计算并同样入库；</li>
 *   <li>接口表列写入 {@code device_port}（状态、速率、名称），按 ifIndex upsert；</li>
 *   <li>幂等：以 {@code (device_id, metric, port_id, at)} 唯一键判重，全部命中冲突时返回 duplicate；</li>
 *   <li>成功结果会更新设备在线状态；此前离线则触发上线事件与离线告警恢复。</li>
 * </ol>
 */
@Service
public class ResultIngestor {

    private static final Logger log = LoggerFactory.getLogger(ResultIngestor.class);

    private final JdbcTemplate jdbc;
    private final DeviceProfileResolver profileResolver;
    private final MonitorService monitor;

    public ResultIngestor(JdbcTemplate jdbc, DeviceProfileResolver profileResolver, MonitorService monitor) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.profileResolver = Objects.requireNonNull(profileResolver, "profileResolver");
        this.monitor = Objects.requireNonNull(monitor, "monitor");
    }

    /**
     * 处理单条结果。
     *
     * @param collectorSiteId 采集器所属站点（以长期令牌绑定的站点为准）
     * @param receivedAt      中心接收时刻（UTC 毫秒）
     */
    public IngestOutcome ingest(String collectorSiteId, ResultPayload result, long receivedAt) {
        if (result == null) {
            return IngestOutcome.rejected(null, null, "结果为空");
        }
        String jobId = result.jobId();
        if (result.protocol() != null && !ResultPayload.PROTOCOL.equals(result.protocol())) {
            return IngestOutcome.rejected(jobId, result.deviceId(), "不支持的结果协议：" + result.protocol());
        }
        String deviceId = result.deviceId();
        if (deviceId == null || deviceId.isBlank()) {
            return IngestOutcome.rejected(jobId, null, "缺少 deviceId");
        }
        DeviceRow device = loadDevice(deviceId.trim());
        if (device == null) {
            return IngestOutcome.rejected(jobId, deviceId, "设备不存在：" + deviceId);
        }
        if (device.deletedAt() != null) {
            return IngestOutcome.rejected(jobId, deviceId, "设备已删除");
        }
        if (!device.siteId().equals(collectorSiteId)) {
            return IngestOutcome.rejected(jobId, deviceId, "设备不属于该采集器所在站点");
        }
        long collectedAt = result.collectedAt() == null ? receivedAt : result.collectedAt();
        if (collectedAt <= 0) {
            return IngestOutcome.rejected(jobId, deviceId, "collectedAt 无效");
        }
        if (result.error() != null) {
            String code = result.error().code() == null ? "UNKNOWN" : result.error().code();
            return IngestOutcome.accepted(jobId, deviceId, "采集失败：" + code);
        }
        try {
            ResolvedProfile profile = profileResolver.resolve(device.profileCode(), device.model(), device.profileVersion());
            Stats stats = ingestValues(device, profile, result.values(), collectedAt, receivedAt);
            if (stats.attempted() > 0 && stats.inserted() == 0) {
                return IngestOutcome.duplicate(jobId, deviceId);
            }
            return IngestOutcome.accepted(jobId, deviceId, null);
        } catch (RuntimeException e) {
            log.warn("结果入库失败，已拒绝：jobId={}，deviceId={}，原因={}", jobId, deviceId, e.toString());
            return IngestOutcome.rejected(jobId, deviceId, "结果处理失败");
        }
    }

    private Stats ingestValues(DeviceRow device, ResolvedProfile profile, List<ResultPayload.ResultValue> values,
                               long collectedAt, long receivedAt) {
        monitor.markOnline(device.id(), device.siteId(), device.haGroupId(), device.lastStatus(), receivedAt);

        List<NormValue> norm = new ArrayList<>();
        for (ResultPayload.ResultValue v : values) {
            if (v == null) {
                continue;
            }
            String oid = normalizeOid(v.oid());
            if (oid != null) {
                norm.add(new NormValue(oid, v.index(), v.value()));
            }
        }

        Map<String, Double> scalars = new LinkedHashMap<>();
        List<Point> points = new ArrayList<>();

        for (MetricSpec m : profile.metrics().values()) {
            if (!m.monitor()) {
                continue;
            }
            if (MetricSpec.OP_GET.equals(m.op())) {
                for (NormValue nv : norm) {
                    if (nv.oid().equals(m.oid())) {
                        Double raw = toDouble(nv.value());
                        if (raw != null) {
                            scalars.put(m.name(), raw * m.scale());
                        }
                        break;
                    }
                }
            } else if (MetricSpec.OP_WALK.equals(m.op())) {
                if (m.port()) {
                    Map<Long, Double> perPort = new LinkedHashMap<>();
                    for (NormValue nv : norm) {
                        String idx = indexOf(nv.oid(), m.oid(), nv.index());
                        Long portId = idx == null ? null : parseLong(idx);
                        Double raw = toDouble(nv.value());
                        if (portId != null && raw != null) {
                            perPort.put(portId, raw * m.scale());
                        }
                    }
                    perPort.forEach((portId, val) -> points.add(new Point(m.name(), portId, val)));
                } else {
                    List<Double> gathered = new ArrayList<>();
                    for (NormValue nv : norm) {
                        if (indexOf(nv.oid(), m.oid(), nv.index()) == null) {
                            continue;
                        }
                        Double raw = toDouble(nv.value());
                        if (raw != null) {
                            gathered.add(raw);
                        }
                    }
                    Double aggregated = aggregate(m.agg(), gathered);
                    if (aggregated != null) {
                        scalars.put(m.name(), aggregated * m.scale());
                    }
                }
            }
        }
        scalars.forEach((name, val) -> points.add(new Point(name, 0L, val)));

        Map<String, Double> derived = DerivedCalculator.compute(scalars, profile.derived().values());
        derived.forEach((name, val) -> points.add(new Point(name, 0L, val)));

        InterfaceTableSpec table = profile.interfaceTable();
        if (table != null && !table.columns().isEmpty()) {
            upsertPorts(device.id(), table, norm, receivedAt);
        }

        int attempted = 0;
        int inserted = 0;
        for (Point p : points) {
            if (p.value() == null || !Double.isFinite(p.value())) {
                continue;
            }
            attempted++;
            inserted += jdbc.update("INSERT INTO metric_point (device_id, metric, port_id, at, value, quality) "
                            + "VALUES (?, ?, ?, ?, ?, 'good') ON CONFLICT (device_id, metric, port_id, at) DO NOTHING",
                    device.id(), p.metric(), p.portId(), collectedAt, p.value());
        }
        return new Stats(attempted, inserted);
    }

    private void upsertPorts(String deviceId, InterfaceTableSpec table, List<NormValue> norm, long updatedAt) {
        Map<Long, Map<String, Object>> rows = new LinkedHashMap<>();
        for (Map.Entry<String, String> col : table.columns().entrySet()) {
            String prefix = col.getValue();
            for (NormValue nv : norm) {
                String idx = indexOf(nv.oid(), prefix, nv.index());
                Long ifIndex = idx == null ? null : parseLong(idx);
                if (ifIndex != null) {
                    rows.computeIfAbsent(ifIndex, k -> new HashMap<>()).put(col.getKey(), nv.value());
                }
            }
        }
        for (Map.Entry<Long, Map<String, Object>> row : rows.entrySet()) {
            Map<String, Object> c = row.getValue();
            String ifDescr = str(c.get("ifDescr"));
            String ifName = str(c.get("ifName"));
            Long highSpeed = toLong(c.get("ifHighSpeed"));
            Long speedBps = toLong(c.get("ifSpeed"));
            Long speedMbps = null;
            if (highSpeed != null && highSpeed > 0) {
                speedMbps = highSpeed;
            } else if (speedBps != null && speedBps > 0) {
                speedMbps = speedBps / 1_000_000L;
            }
            jdbc.update("INSERT INTO device_port (device_id, if_index, if_name, if_descr, admin_status, oper_status, speed_mbps, updated_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (device_id, if_index) DO UPDATE SET "
                            + "if_name = excluded.if_name, if_descr = excluded.if_descr, admin_status = excluded.admin_status, "
                            + "oper_status = excluded.oper_status, speed_mbps = excluded.speed_mbps, updated_at = excluded.updated_at",
                    deviceId, row.getKey(), ifName != null ? ifName : ifDescr, ifDescr,
                    statusText(toDouble(c.get("ifAdminStatus"))), statusText(toDouble(c.get("ifOperStatus"))),
                    speedMbps, updatedAt);
        }
    }

    private DeviceRow loadDevice(String deviceId) {
        List<DeviceRow> rows = jdbc.query("SELECT id, site_id, name, mgmt_ip, model, profile_code, profile_version, "
                        + "credential_ref, is_critical, ha_group_id, ha_role, last_seen_at, last_status, enabled, deleted_at "
                        + "FROM device WHERE id = ?",
                (rs, i) -> new DeviceRow(
                        rs.getString("id"), rs.getString("site_id"), rs.getString("name"), rs.getString("mgmt_ip"),
                        rs.getString("model"), rs.getString("profile_code"), rs.getString("profile_version"),
                        rs.getString("credential_ref"), rs.getInt("is_critical") != 0, rs.getString("ha_group_id"),
                        rs.getString("ha_role"), nullableLong(rs, "last_seen_at"), rs.getString("last_status"),
                        rs.getInt("enabled") != 0, nullableLong(rs, "deleted_at")), deviceId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    // ------------------------------------------------------------------
    // 值转换与匹配
    // ------------------------------------------------------------------

    private static String normalizeOid(String oid) {
        if (oid == null) {
            return null;
        }
        String s = oid.trim();
        while (s.startsWith(".")) {
            s = s.substring(1);
        }
        return s.isEmpty() ? null : s;
    }

    /**
     * 取表列索引：优先使用 value.index；否则若 OID 以 {@code prefix + "."} 开头，取其后的第一段。
     */
    static String indexOf(String oid, String prefix, String indexField) {
        if (oid == null || prefix == null) {
            return null;
        }
        String head = normalizeOid(prefix) + ".";
        // 必须先确认 OID 归属该前缀，否则 index 字段会让所有表列互相串值
        if (!oid.startsWith(head)) {
            return null;
        }
        if (indexField != null && !indexField.isBlank()) {
            return indexField.trim();
        }
        String suffix = oid.substring(head.length());
        if (suffix.isEmpty()) {
            return null;
        }
        int dot = suffix.indexOf('.');
        return dot >= 0 ? suffix.substring(0, dot) : suffix;
    }

    static Double toDouble(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        if (value instanceof String s) {
            try {
                double d = Double.parseDouble(s.trim());
                return Double.isFinite(d) ? d : null;
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    private static Long toLong(Object value) {
        Double d = toDouble(value);
        return d == null ? null : d.longValue();
    }

    private static Long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Object value) {
        if (value == null) {
            return null;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? null : (s.length() > 255 ? s.substring(0, 255) : s);
    }

    static Double aggregate(String agg, List<Double> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        String a = agg == null || agg.isBlank() ? "last" : agg;
        return switch (a) {
            case "max" -> values.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
            case "min" -> values.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
            case "sum" -> values.stream().mapToDouble(Double::doubleValue).sum();
            case "avg" -> values.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
            case "last" -> values.get(values.size() - 1);
            default -> null;
        };
    }

    private static String statusText(Double code) {
        if (code == null) {
            return null;
        }
        int v = (int) Math.round(code);
        return switch (v) {
            case 1 -> "up";
            case 2 -> "down";
            case 3 -> "testing";
            default -> "unknown";
        };
    }

    private static Long nullableLong(ResultSet rs, String column) throws SQLException {
        long v = rs.getLong(column);
        return rs.wasNull() ? null : v;
    }

    private record NormValue(String oid, String index, Object value) {
    }

    private record Point(String metric, long portId, Double value) {
    }

    private record Stats(int attempted, int inserted) {
    }
}

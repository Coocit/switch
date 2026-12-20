package com.netops.platform.core.profile;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 指标定义（Profile 的最小单元）。
 *
 * @param name        指标名（如 cpu_usage），在合并后的 Profile 内唯一
 * @param oid         数值化 OID；get 为完整 OID（含 .0），walk / table 为列前缀
 * @param op          采集方式：get / walk / table
 * @param type        SNMP 数据类型：integer / gauge / counter / counter64 / string / oid / timeticks 等
 * @param unit        单位（percent、celsius、bytes、MB、count 等，仅用于展示与换算说明）
 * @param scale       数值换算系数（原始值 × scale = 指标值），默认 1.0
 * @param agg         多索引汇总方式：max / min / sum / avg / last（端口类指标按索引逐条存储，不使用该字段）
 * @param indexed     是否为表列（带索引返回多个值）
 * @param port        是否为接口（端口）指标，索引对应 ifIndex
 * @param counter     是否为累计计数器（需由入库侧换算速率）
 * @param monitor     是否入指标库并参与告警评估；false 表示仅用于匹配 / 展示（如 sysDescr）
 * @param maxRows     walk / table 最大行数，防止大表拖垮采集
 * @param description 中文说明
 */
public record MetricSpec(String name, String oid, String op, String type, String unit, double scale,
                         String agg, boolean indexed, boolean port, boolean counter, boolean monitor,
                         int maxRows, String description) {

    public static final String OP_GET = "get";
    public static final String OP_WALK = "walk";
    public static final String OP_TABLE = "table";

    public static final Set<String> OPS = Set.of(OP_GET, OP_WALK, OP_TABLE);
    public static final Set<String> AGGS = Set.of("max", "min", "sum", "avg", "last");

    public static final int DEFAULT_MAX_ROWS = 512;

    private static final Pattern OID_PATTERN = Pattern.compile("\\d+(\\.\\d+)+");
    private static final Pattern NAME_PATTERN = Pattern.compile("[a-z][a-z0-9_]*");

    public MetricSpec {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("指标名无效（应为小写字母、数字、下划线）：" + name);
        }
        if (oid == null || !OID_PATTERN.matcher(oid).matches()) {
            throw new IllegalArgumentException("指标 " + name + " 的 OID 无效：" + oid);
        }
        if (op == null || !OPS.contains(op)) {
            throw new IllegalArgumentException("指标 " + name + " 的采集方式无效：" + op);
        }
        type = type == null || type.isBlank() ? "integer" : type;
        unit = unit == null ? "" : unit;
        agg = agg == null || agg.isBlank() ? "last" : agg;
        if (!AGGS.contains(agg)) {
            throw new IllegalArgumentException("指标 " + name + " 的汇总方式无效：" + agg);
        }
        if (!Double.isFinite(scale)) {
            throw new IllegalArgumentException("指标 " + name + " 的换算系数无效：" + scale);
        }
        if (maxRows <= 0) {
            maxRows = DEFAULT_MAX_ROWS;
        }
        description = description == null ? "" : description;
    }

    /**
     * 交易时段是否可采集：仅标量指标（非端口、非计数器、非 table），
     * 对应 05 详细设计“仅标量指标与关键端口”的 M0 简化实现（关键端口联动在 M1 补齐）。
     */
    public boolean scalarForTrading() {
        return !port && !counter && !OP_TABLE.equals(op);
    }

    public static MetricSpec get(String name, String oid, String unit, String description) {
        return new MetricSpec(name, oid, OP_GET, "integer", unit, 1.0, "last", false, false, false, true,
                DEFAULT_MAX_ROWS, description);
    }
}

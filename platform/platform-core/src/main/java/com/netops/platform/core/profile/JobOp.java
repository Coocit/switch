package com.netops.platform.core.profile;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * 采集作业中的单个操作（job/v0 协议，见 06 接口设计 4.2 节）。
 * <ul>
 *   <li>{@code get}：{@code {op:"get", oids:[...]}}</li>
 *   <li>{@code walk}：{@code {op:"walk", oid:"...", maxRows:n}}</li>
 *   <li>{@code table}：{@code {op:"table", oids:[列 OID...], maxRows:n}}</li>
 * </ul>
 * 序列化时省略 null 字段。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record JobOp(String op, List<String> oids, String oid, Integer maxRows) {

    public JobOp {
        if (op == null || !MetricSpec.OPS.contains(op)) {
            throw new IllegalArgumentException("作业操作类型无效：" + op);
        }
        if (oids != null) {
            oids = List.copyOf(oids);
        }
        if (MetricSpec.OP_WALK.equals(op)) {
            if (oid == null || oid.isBlank()) {
                throw new IllegalArgumentException("walk 操作必须指定 oid");
            }
            if (maxRows == null || maxRows <= 0) {
                throw new IllegalArgumentException("walk 操作必须指定大于 0 的 maxRows");
            }
        } else {
            if (oids == null || oids.isEmpty()) {
                throw new IllegalArgumentException(op + " 操作必须指定非空的 oids");
            }
            if (MetricSpec.OP_TABLE.equals(op) && (maxRows == null || maxRows <= 0)) {
                throw new IllegalArgumentException("table 操作必须指定大于 0 的 maxRows");
            }
        }
    }

    public static JobOp get(List<String> oids) {
        return new JobOp(MetricSpec.OP_GET, oids, null, null);
    }

    public static JobOp walk(String oid, int maxRows) {
        return new JobOp(MetricSpec.OP_WALK, null, oid, maxRows);
    }

    public static JobOp table(List<String> columnOids, int maxRows) {
        return new JobOp(MetricSpec.OP_TABLE, columnOids, null, maxRows);
    }
}

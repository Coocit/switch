package com.netops.platform.core.profile;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 接口表定义（IF-MIB ifTable / ifXTable 列）。
 *
 * @param name    表名（默认 ifTable）
 * @param maxRows 最大行数；null 表示未指定（解析时继承父层，最终默认 512）
 * @param columns 列名 → 列 OID 前缀（按声明顺序）
 */
public record InterfaceTableSpec(String name, Integer maxRows, Map<String, String> columns) {

    private static final Pattern OID_PATTERN = Pattern.compile("\\d+(\\.\\d+)+");

    public InterfaceTableSpec {
        name = name == null || name.isBlank() ? "ifTable" : name;
        if (maxRows != null && maxRows <= 0) {
            throw new IllegalArgumentException("接口表 maxRows 必须大于 0");
        }
        Map<String, String> copy = new LinkedHashMap<>();
        if (columns != null) {
            for (Map.Entry<String, String> e : columns.entrySet()) {
                if (e.getKey() == null || e.getKey().isBlank()) {
                    throw new IllegalArgumentException("接口表列名不能为空");
                }
                if (e.getValue() == null || !OID_PATTERN.matcher(e.getValue()).matches()) {
                    throw new IllegalArgumentException("接口表列 " + e.getKey() + " 的 OID 无效：" + e.getValue());
                }
                copy.put(e.getKey(), e.getValue());
            }
        }
        columns = Collections.unmodifiableMap(copy);
    }

    /** 实际生效的最大行数（未指定时为 512）。 */
    public int resolvedMaxRows() {
        return maxRows == null ? MetricSpec.DEFAULT_MAX_ROWS : maxRows;
    }
}

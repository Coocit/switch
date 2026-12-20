package com.netops.platform.core.profile;

import java.util.Set;
import java.util.regex.Pattern;

/**
 * 派生指标定义：由同一 Profile 下的其它指标计算得到（见 {@link DerivedCalculator}）。
 *
 * @param name        派生指标名
 * @param kind        计算方式：percent_of（left / right × scale）、percent_of_sum（left / (left + right) × scale）、
 *                    ratio（left / right × scale）、sum（(left + right) × scale）、diff（(left − right) × scale）
 * @param left        左操作数指标名
 * @param right       右操作数指标名
 * @param scale       系数（percent_* 类默认 100，其余默认 1）
 * @param unit        单位
 * @param description 中文说明
 */
public record DerivedSpec(String name, String kind, String left, String right, double scale,
                          String unit, String description) {

    public static final String PERCENT_OF = "percent_of";
    public static final String PERCENT_OF_SUM = "percent_of_sum";
    public static final String RATIO = "ratio";
    public static final String SUM = "sum";
    public static final String DIFF = "diff";

    public static final Set<String> KINDS = Set.of(PERCENT_OF, PERCENT_OF_SUM, RATIO, SUM, DIFF);

    private static final Pattern NAME_PATTERN = Pattern.compile("[a-z][a-z0-9_]*");

    public DerivedSpec {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException("派生指标名无效：" + name);
        }
        if (kind == null || !KINDS.contains(kind)) {
            throw new IllegalArgumentException("派生指标 " + name + " 的计算方式无效：" + kind);
        }
        if (left == null || left.isBlank() || right == null || right.isBlank()) {
            throw new IllegalArgumentException("派生指标 " + name + " 必须指定 left 与 right 操作数");
        }
        if (!Double.isFinite(scale)) {
            throw new IllegalArgumentException("派生指标 " + name + " 的系数无效：" + scale);
        }
        unit = unit == null ? "" : unit;
        description = description == null ? "" : description;
    }
}

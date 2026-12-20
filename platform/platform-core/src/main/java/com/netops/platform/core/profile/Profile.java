package com.netops.platform.core.profile;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 单层 Profile 定义（对应 {@code profiles/*.yml} 文件，未合并继承链）。
 *
 * @param code           唯一编码（如 fortigate-110f）
 * @param name           中文名称
 * @param vendor         厂商标识（generic / huawei / h3c / ruijie / cisco / fortinet）
 * @param priority       匹配优先级，数值越大越优先
 * @param extendsCode    父层编码；根层为 null
 * @param match          匹配条件
 * @param interfaceTable 接口表覆盖（列按名称覆盖父层）
 * @param disable        屏蔽列表：命中的指标名、派生指标名或 OID 在本层及以下不生效
 * @param metrics        指标定义列表
 * @param derived        派生指标列表
 * @param source         来源文件（用于错误提示，不参与业务）
 */
public record Profile(String code, String name, String vendor, int priority, String extendsCode,
                      MatchSpec match, InterfaceTableSpec interfaceTable, Set<String> disable,
                      List<MetricSpec> metrics, List<DerivedSpec> derived, String source) {

    private static final Pattern CODE_PATTERN = Pattern.compile("[a-z0-9][a-z0-9-]*");

    public Profile {
        if (code == null || !CODE_PATTERN.matcher(code).matches()) {
            throw new IllegalArgumentException("Profile code 无效（应为小写字母、数字、连字符）：" + code);
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Profile " + code + " 缺少 name");
        }
        if (priority < 0) {
            throw new IllegalArgumentException("Profile " + code + " 的 priority 不能为负");
        }
        if (extendsCode != null && (extendsCode.isBlank() || extendsCode.equals(code))) {
            throw new IllegalArgumentException("Profile " + code + " 的 extends 无效：" + extendsCode);
        }
        match = match == null ? MatchSpec.EMPTY : match;
        disable = disable == null ? Set.of() : Set.copyOf(disable);
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        derived = derived == null ? List.of() : List.copyOf(derived);

        Set<String> names = new HashSet<>();
        for (MetricSpec m : metrics) {
            if (!names.add(m.name())) {
                throw new IllegalArgumentException("Profile " + code + " 中指标名重复：" + m.name());
            }
        }
        for (DerivedSpec d : derived) {
            if (!names.add(d.name())) {
                throw new IllegalArgumentException("Profile " + code + " 中指标名与派生指标名重复：" + d.name());
            }
        }
    }
}

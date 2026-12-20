package com.netops.platform.core.profile;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 合并继承链后的生效 Profile（common → 型号 → 版本，子层覆盖父层）。
 *
 * @param code           生效 Profile 编码（继承链最末层）
 * @param name           名称
 * @param vendor         厂商
 * @param layers         继承链（根层在前）
 * @param metrics        合并后的指标（按声明顺序）
 * @param derived        合并后的派生指标
 * @param interfaceTable 合并后的接口表；无接口表时为 null
 */
public record ResolvedProfile(String code, String name, String vendor, List<String> layers,
                              Map<String, MetricSpec> metrics, Map<String, DerivedSpec> derived,
                              InterfaceTableSpec interfaceTable) {

    public ResolvedProfile {
        layers = List.copyOf(layers);
        metrics = Collections.unmodifiableMap(new LinkedHashMap<>(metrics));
        derived = Collections.unmodifiableMap(new LinkedHashMap<>(derived));
    }

    public Optional<MetricSpec> metric(String name) {
        return Optional.ofNullable(metrics.get(name));
    }

    /** 可入指标库并参与告警评估的指标。 */
    public List<MetricSpec> monitorMetrics() {
        return metrics.values().stream().filter(MetricSpec::monitor).toList();
    }
}

package com.netops.platform.core.profile;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 派生指标计算：按声明顺序依次计算，后面的派生指标可以引用前面的结果。
 * 任一操作数缺失、非有限数值或除数为 0 时跳过该派生指标（不输出 NaN / Infinity）。
 */
public final class DerivedCalculator {

    private DerivedCalculator() {
    }

    /**
     * @param inputs 已按指标名归集的原始值（可为空）
     * @param specs  派生指标定义（按顺序计算）
     * @return 成功计算的派生指标名 → 值（按声明顺序）
     */
    public static Map<String, Double> compute(Map<String, Double> inputs, Collection<DerivedSpec> specs) {
        Map<String, Double> working = inputs == null ? new HashMap<>() : new HashMap<>(inputs);
        Map<String, Double> out = new LinkedHashMap<>();
        if (specs == null) {
            return out;
        }
        for (DerivedSpec spec : specs) {
            Double left = working.get(spec.left());
            Double right = working.get(spec.right());
            if (!finite(left) || !finite(right)) {
                continue;
            }
            Double value = switch (spec.kind()) {
                case DerivedSpec.PERCENT_OF -> right == 0.0 ? null : left / right * spec.scale();
                case DerivedSpec.PERCENT_OF_SUM -> (left + right) == 0.0 ? null : left / (left + right) * spec.scale();
                case DerivedSpec.RATIO -> right == 0.0 ? null : left / right * spec.scale();
                case DerivedSpec.SUM -> (left + right) * spec.scale();
                case DerivedSpec.DIFF -> (left - right) * spec.scale();
                default -> null;
            };
            if (finite(value)) {
                out.put(spec.name(), value);
                working.put(spec.name(), value);
            }
        }
        return out;
    }

    private static boolean finite(Double v) {
        return v != null && Double.isFinite(v);
    }
}

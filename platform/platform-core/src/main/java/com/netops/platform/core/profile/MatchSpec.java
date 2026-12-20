package com.netops.platform.core.profile;

import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Profile 匹配条件。各组内为“任一满足”，组间为“全部满足”：
 * <ul>
 *   <li>{@code oidPrefixes}：sysObjectID 以任一前缀开头；</li>
 *   <li>{@code descrContains}：sysDescr 包含任一关键字（忽略大小写）；</li>
 *   <li>{@code modelContains}：型号包含任一关键字（忽略大小写）；</li>
 *   <li>{@code versionPrefixes}：固件版本以任一前缀开头（忽略大小写）。</li>
 * </ul>
 * 空条件（{@link #EMPTY}）不参与匹配，仅作为兜底 Profile。
 */
public record MatchSpec(List<String> oidPrefixes, List<String> descrContains,
                        List<String> modelContains, List<String> versionPrefixes) {

    public static final MatchSpec EMPTY = new MatchSpec(List.of(), List.of(), List.of(), List.of());

    public MatchSpec {
        oidPrefixes = normalizeOidPrefixes(oidPrefixes);
        descrContains = copyNonNull(descrContains);
        modelContains = copyNonNull(modelContains);
        versionPrefixes = copyNonNull(versionPrefixes);
    }

    public boolean isEmpty() {
        return oidPrefixes.isEmpty() && descrContains.isEmpty()
                && modelContains.isEmpty() && versionPrefixes.isEmpty();
    }

    /** 条件条数，用于同优先级时的细分排序。 */
    public int specificity() {
        return oidPrefixes.size() + descrContains.size() + modelContains.size() + versionPrefixes.size();
    }

    public boolean matches(MatchInput input) {
        if (isEmpty() || input == null) {
            return false;
        }
        if (!oidPrefixes.isEmpty()) {
            String oid = normalizeOid(input.sysObjectId());
            if (oid == null || oidPrefixes.stream().noneMatch(oid::startsWith)) {
                return false;
            }
        }
        if (!descrContains.isEmpty()) {
            String descr = lower(input.sysDescr());
            if (descr == null || descrContains.stream().noneMatch(k -> descr.contains(k.toLowerCase(Locale.ROOT)))) {
                return false;
            }
        }
        if (!modelContains.isEmpty()) {
            String model = lower(input.model());
            if (model == null || modelContains.stream().noneMatch(k -> model.contains(k.toLowerCase(Locale.ROOT)))) {
                return false;
            }
        }
        if (!versionPrefixes.isEmpty()) {
            String version = lower(input.fwVersion());
            if (version == null || versionPrefixes.stream().noneMatch(k -> version.startsWith(k.toLowerCase(Locale.ROOT)))) {
                return false;
            }
        }
        return true;
    }

    /** 去除首尾空白与前导点；空值返回 null。 */
    static String normalizeOid(String oid) {
        if (oid == null) {
            return null;
        }
        String s = oid.trim();
        while (s.startsWith(".")) {
            s = s.substring(1);
        }
        return s.isEmpty() ? null : s;
    }

    private static List<String> normalizeOidPrefixes(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().map(MatchSpec::normalizeOid).filter(Objects::nonNull).toList();
    }

    private static List<String> copyNonNull(List<String> raw) {
        if (raw == null) {
            return List.of();
        }
        return raw.stream().filter(Objects::nonNull).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static String lower(String s) {
        return s == null || s.isBlank() ? null : s.toLowerCase(Locale.ROOT);
    }
}

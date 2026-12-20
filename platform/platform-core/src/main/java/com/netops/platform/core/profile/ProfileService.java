package com.netops.platform.core.profile;

import com.netops.platform.core.common.ApiException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.core.io.support.ResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Profile 加载、校验、匹配与合并。
 *
 * <p>启动时加载 {@code classpath*:profiles/*.yml} 并完成全部校验（字段、OID 格式、继承引用、循环继承），
 * 任何一处非法都直接抛出 {@link IllegalStateException}，避免带病运行。
 */
@Service
public class ProfileService {

    /** 未匹配到任何厂商 Profile 时的兜底编码。 */
    public static final String FALLBACK_CODE = "generic-snmp";
    public static final String DEFAULT_PATTERN = "classpath*:profiles/*.yml";

    private static final Set<String> TOP_KEYS = Set.of(
            "code", "name", "vendor", "priority", "extends", "match", "interfaceTable", "disable", "metrics", "derived");
    private static final Set<String> MATCH_KEYS = Set.of("oidPrefixes", "descrContains", "modelContains", "versionPrefixes");
    private static final Set<String> TABLE_KEYS = Set.of("name", "maxRows", "columns");
    private static final Set<String> METRIC_KEYS = Set.of(
            "name", "oid", "op", "type", "unit", "scale", "agg", "indexed", "port", "counter", "monitor", "maxRows", "description");
    private static final Set<String> DERIVED_KEYS = Set.of("name", "kind", "left", "right", "scale", "unit", "description");

    private final Map<String, Profile> profiles;

    public ProfileService() {
        this(new PathMatchingResourcePatternResolver(), DEFAULT_PATTERN);
    }

    public ProfileService(ResourcePatternResolver resolver, String locationPattern) {
        Objects.requireNonNull(resolver, "resolver");
        Objects.requireNonNull(locationPattern, "locationPattern");
        this.profiles = Collections.unmodifiableMap(loadAll(resolver, locationPattern));
    }

    /** 全部 Profile（按 code 升序）。 */
    public Collection<Profile> all() {
        return profiles.values();
    }

    public int size() {
        return profiles.size();
    }

    public Profile get(String code) {
        Profile p = profiles.get(code);
        if (p == null) {
            throw ApiException.notFound("Profile 不存在：" + code);
        }
        return p;
    }

    /**
     * 按匹配输入选择最合适的 Profile（优先级高者胜，同级取条件更细者），未命中时回退到通用 Profile。
     * 返回合并继承链后的生效 Profile。
     */
    public ResolvedProfile match(MatchInput input) {
        Profile best = null;
        int bestSpecificity = -1;
        for (Profile p : profiles.values()) {
            if (!p.match().matches(input)) {
                continue;
            }
            int specificity = p.match().specificity();
            boolean better = best == null
                    || p.priority() > best.priority()
                    || (p.priority() == best.priority() && specificity > bestSpecificity)
                    || (p.priority() == best.priority() && specificity == bestSpecificity
                        && p.code().compareTo(best.code()) < 0);
            if (better) {
                best = p;
                bestSpecificity = specificity;
            }
        }
        return resolve(best == null ? FALLBACK_CODE : best.code());
    }

    /** 解析继承链并合并：根层 → 叶层，子层同名指标 / 派生指标 / 接口表列覆盖父层，disable 屏蔽父层对象。 */
    public ResolvedProfile resolve(String code) {
        Profile leaf = get(code);

        List<Profile> chain = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Profile current = leaf;
        while (current != null) {
            if (!seen.add(current.code())) {
                throw new IllegalStateException("Profile 继承存在循环：" + current.code());
            }
            chain.add(current);
            current = current.extendsCode() == null ? null : profiles.get(current.extendsCode());
        }
        Collections.reverse(chain); // 根层在前

        LinkedHashMap<String, MetricSpec> metrics = new LinkedHashMap<>();
        LinkedHashMap<String, DerivedSpec> derived = new LinkedHashMap<>();
        String tableName = null;
        Integer tableMaxRows = null;
        LinkedHashMap<String, String> tableColumns = new LinkedHashMap<>();
        boolean hasTable = false;
        String vendor = null;

        for (Profile layer : chain) {
            Set<String> dis = layer.disable();
            if (!dis.isEmpty()) {
                metrics.entrySet().removeIf(e -> dis.contains(e.getKey()) || dis.contains(e.getValue().oid()));
                derived.entrySet().removeIf(e -> dis.contains(e.getKey()));
                tableColumns.entrySet().removeIf(e -> dis.contains(e.getKey()) || dis.contains(e.getValue()));
            }
            for (MetricSpec m : layer.metrics()) {
                if (dis.contains(m.name()) || dis.contains(m.oid())) {
                    continue;
                }
                metrics.put(m.name(), m);
            }
            for (DerivedSpec d : layer.derived()) {
                if (dis.contains(d.name())) {
                    continue;
                }
                derived.put(d.name(), d);
            }
            InterfaceTableSpec table = layer.interfaceTable();
            if (table != null) {
                hasTable = true;
                tableName = table.name();
                if (table.maxRows() != null) {
                    tableMaxRows = table.maxRows();
                }
                tableColumns.putAll(table.columns());
            }
            // 厂商标识随继承层级向下覆盖：最具体的层（叶层）优先
            if (layer.vendor() != null && !layer.vendor().isBlank()) {
                vendor = layer.vendor();
            }
        }

        InterfaceTableSpec resolvedTable = null;
        if (hasTable && !tableColumns.isEmpty()) {
            resolvedTable = new InterfaceTableSpec(tableName == null ? "ifTable" : tableName,
                    tableMaxRows == null ? MetricSpec.DEFAULT_MAX_ROWS : tableMaxRows, tableColumns);
        }
        List<String> layers = chain.stream().map(Profile::code).toList();
        return new ResolvedProfile(leaf.code(), leaf.name(), vendor, layers, metrics, derived, resolvedTable);
    }

    // ------------------------------------------------------------------
    // 加载与解析
    // ------------------------------------------------------------------

    private static Map<String, Profile> loadAll(ResourcePatternResolver resolver, String locationPattern) {
        Resource[] resources;
        try {
            resources = resolver.getResources(locationPattern);
        } catch (IOException e) {
            throw new IllegalStateException("读取 Profile 资源失败：" + locationPattern, e);
        }
        List<Resource> yml = new ArrayList<>();
        for (Resource r : resources) {
            String filename = r.getFilename();
            if (filename != null && (filename.endsWith(".yml") || filename.endsWith(".yaml"))) {
                yml.add(r);
            }
        }
        if (yml.isEmpty()) {
            throw new IllegalStateException("未找到任何 Profile 定义：" + locationPattern);
        }
        yml.sort(Comparator.comparing(r -> Objects.toString(r.getFilename(), "")));

        Map<String, Profile> loaded = new TreeMap<>();
        for (Resource r : yml) {
            Profile p = parse(r);
            Profile prev = loaded.putIfAbsent(p.code(), p);
            if (prev != null) {
                throw new IllegalStateException("Profile code 重复：" + p.code() + "（" + prev.source() + " 与 " + p.source() + "）");
            }
        }
        validateInheritance(loaded);
        return loaded;
    }

    private static void validateInheritance(Map<String, Profile> loaded) {
        if (!loaded.containsKey(FALLBACK_CODE)) {
            throw new IllegalStateException("缺少兜底 Profile：" + FALLBACK_CODE);
        }
        for (Profile p : loaded.values()) {
            Set<String> seen = new LinkedHashSet<>();
            Profile cur = p;
            while (cur != null) {
                if (!seen.add(cur.code())) {
                    throw new IllegalStateException("Profile 继承存在循环：" + String.join(" → ", seen) + " → " + cur.code());
                }
                if (cur.extendsCode() == null) {
                    break;
                }
                Profile parent = loaded.get(cur.extendsCode());
                if (parent == null) {
                    throw new IllegalStateException("Profile " + cur.code() + "（" + cur.source() + "）的 extends 指向不存在的 Profile：" + cur.extendsCode());
                }
                cur = parent;
            }
        }
    }

    private static Profile parse(Resource resource) {
        String file = Objects.toString(resource.getFilename(), "?");
        Map<String, Object> root;
        try (InputStream in = resource.getInputStream();
             Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(reader);
            if (!(loaded instanceof Map<?, ?> map)) {
                throw error(file, "顶层必须为映射（key: value）");
            }
            root = castMap(map);
        } catch (IOException e) {
            throw new IllegalStateException("Profile 文件 " + file + " 读取失败：" + e.getMessage(), e);
        }
        checkKeys(root, TOP_KEYS, file, "顶层");

        String code = reqString(root, "code", file);
        String name = reqString(root, "name", file);
        String vendor = optString(root, "vendor", file);
        int priority = optInt(root, "priority", 0, file);
        String extendsCode = optString(root, "extends", file);

        MatchSpec match = parseMatch(optMap(root, "match", file), file);
        InterfaceTableSpec interfaceTable = parseInterfaceTable(optMap(root, "interfaceTable", file), file);
        Set<String> disable = new LinkedHashSet<>(optStringList(root, "disable", file));
        List<MetricSpec> metrics = parseMetrics(root.get("metrics"), file);
        List<DerivedSpec> derived = parseDerived(root.get("derived"), file);

        try {
            return new Profile(code, name, vendor, priority, extendsCode, match, interfaceTable,
                    disable, metrics, derived, file);
        } catch (IllegalArgumentException e) {
            throw error(file, e.getMessage());
        }
    }

    private static MatchSpec parseMatch(Map<String, Object> map, String file) {
        if (map == null) {
            return MatchSpec.EMPTY;
        }
        checkKeys(map, MATCH_KEYS, file, "match");
        try {
            return new MatchSpec(
                    stringList(map.get("oidPrefixes"), file, "match.oidPrefixes"),
                    stringList(map.get("descrContains"), file, "match.descrContains"),
                    stringList(map.get("modelContains"), file, "match.modelContains"),
                    stringList(map.get("versionPrefixes"), file, "match.versionPrefixes"));
        } catch (IllegalArgumentException e) {
            throw error(file, "match 配置无效：" + e.getMessage());
        }
    }

    private static InterfaceTableSpec parseInterfaceTable(Map<String, Object> map, String file) {
        if (map == null) {
            return null;
        }
        checkKeys(map, TABLE_KEYS, file, "interfaceTable");
        String name = optString(map, "name", file);
        Integer maxRows = map.get("maxRows") == null ? null : optInt(map, "maxRows", 0, file);
        Map<String, String> columns = new LinkedHashMap<>();
        Map<String, Object> rawColumns = optMap(map, "columns", file);
        if (rawColumns != null) {
            for (Map.Entry<String, Object> e : rawColumns.entrySet()) {
                if (!(e.getValue() instanceof String s)) {
                    throw error(file, "interfaceTable.columns." + e.getKey() + " 必须为字符串 OID");
                }
                columns.put(e.getKey(), s.trim());
            }
        }
        try {
            return new InterfaceTableSpec(name, maxRows, columns);
        } catch (IllegalArgumentException e) {
            throw error(file, e.getMessage());
        }
    }

    private static List<MetricSpec> parseMetrics(Object raw, String file) {
        if (raw == null) {
            return List.of();
        }
        List<Object> list = asList(raw, file, "metrics");
        List<MetricSpec> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> m)) {
                throw error(file, "metrics[" + i + "] 必须为映射");
            }
            Map<String, Object> map = castMap(m);
            checkKeys(map, METRIC_KEYS, file, "metrics[" + i + "]");
            String name = reqString(map, "name", file);
            String op = reqString(map, "op", file);
            String oid = reqString(map, "oid", file);
            String type = optString(map, "type", file);
            String unit = optString(map, "unit", file);
            double scale = optDouble(map, "scale", 1.0, file);
            String agg = optString(map, "agg", file);
            boolean indexed = optBool(map, "indexed", MetricSpec.OP_WALK.equals(op) || MetricSpec.OP_TABLE.equals(op), file);
            boolean port = optBool(map, "port", false, file);
            boolean counter = optBool(map, "counter", false, file);
            boolean monitor = optBool(map, "monitor", true, file);
            int maxRows = optInt(map, "maxRows", MetricSpec.DEFAULT_MAX_ROWS, file);
            String description = optString(map, "description", file);
            try {
                out.add(new MetricSpec(name, oid, op, type, unit, scale, agg, indexed, port, counter,
                        monitor, maxRows, description));
            } catch (IllegalArgumentException e) {
                throw error(file, "metrics[" + i + "]：" + e.getMessage());
            }
        }
        return out;
    }

    private static List<DerivedSpec> parseDerived(Object raw, String file) {
        if (raw == null) {
            return List.of();
        }
        List<Object> list = asList(raw, file, "derived");
        List<DerivedSpec> out = new ArrayList<>();
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> m)) {
                throw error(file, "derived[" + i + "] 必须为映射");
            }
            Map<String, Object> map = castMap(m);
            checkKeys(map, DERIVED_KEYS, file, "derived[" + i + "]");
            String name = reqString(map, "name", file);
            String kind = reqString(map, "kind", file);
            String left = reqString(map, "left", file);
            String right = reqString(map, "right", file);
            double defaultScale = kind.startsWith("percent") ? 100.0 : 1.0;
            double scale = optDouble(map, "scale", defaultScale, file);
            String unit = optString(map, "unit", file);
            String description = optString(map, "description", file);
            try {
                out.add(new DerivedSpec(name, kind, left, right, scale, unit, description));
            } catch (IllegalArgumentException e) {
                throw error(file, "derived[" + i + "]：" + e.getMessage());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 解析辅助
    // ------------------------------------------------------------------

    private static IllegalStateException error(String file, String message) {
        return new IllegalStateException("Profile 文件 " + file + " 解析失败：" + message);
    }

    private static void checkKeys(Map<String, Object> map, Set<String> allowed, String file, String where) {
        for (String key : map.keySet()) {
            if (!allowed.contains(key)) {
                throw error(file, where + " 含未知字段：" + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object map) {
        return (Map<String, Object>) map;
    }

    private static Map<String, Object> optMap(Map<String, Object> map, String key, String file) {
        Object v = map.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof Map<?, ?> m)) {
            throw error(file, key + " 必须为映射");
        }
        return castMap(m);
    }

    private static List<Object> asList(Object value, String file, String field) {
        if (!(value instanceof List<?> l)) {
            throw error(file, field + " 必须为列表");
        }
        return new ArrayList<>(l);
    }

    private static List<String> stringList(Object value, String file, String field) {
        if (value == null) {
            return List.of();
        }
        List<Object> raw = asList(value, file, field);
        List<String> out = new ArrayList<>();
        for (Object o : raw) {
            if (!(o instanceof String s)) {
                throw new IllegalArgumentException(field + " 的元素必须为字符串");
            }
            out.add(s);
        }
        return out;
    }

    private static List<String> optStringList(Map<String, Object> map, String key, String file) {
        Object v = map.get(key);
        if (v == null) {
            return List.of();
        }
        return stringList(v, file, key);
    }

    private static String reqString(Map<String, Object> map, String key, String file) {
        Object v = map.get(key);
        if (!(v instanceof String s) || s.isBlank()) {
            throw error(file, "缺少必填字段或类型错误：" + key);
        }
        return s.trim();
    }

    private static String optString(Map<String, Object> map, String key, String file) {
        Object v = map.get(key);
        if (v == null) {
            return null;
        }
        if (!(v instanceof String s)) {
            throw error(file, key + " 必须为字符串");
        }
        return s.isBlank() ? null : s.trim();
    }

    private static int optInt(Map<String, Object> map, String key, int fallback, String file) {
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        if (!(v instanceof Integer || v instanceof Long)) {
            throw error(file, key + " 必须为整数");
        }
        return ((Number) v).intValue();
    }

    private static double optDouble(Map<String, Object> map, String key, double fallback, String file) {
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        if (!(v instanceof Number n)) {
            throw error(file, key + " 必须为数值");
        }
        return n.doubleValue();
    }

    private static boolean optBool(Map<String, Object> map, String key, boolean fallback, String file) {
        Object v = map.get(key);
        if (v == null) {
            return fallback;
        }
        if (!(v instanceof Boolean b)) {
            throw error(file, key + " 必须为布尔值");
        }
        return b;
    }
}

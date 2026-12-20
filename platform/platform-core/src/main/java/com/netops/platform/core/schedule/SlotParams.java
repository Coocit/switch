package com.netops.platform.core.schedule;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 各交易档位下的采集参数（对应 {@code trade_policy.slot_params} JSON）。
 * 缺省字段回退到默认值；JSON 非法或取值越界时抛出 {@link IllegalArgumentException}。
 */
public record SlotParams(Trading trading, Phase postClose, Phase standard, Phase night) {

    /**
     * 交易时段（强保护）参数。
     * 交易时段一律禁止整表采集（见 {@link #allowFullWalk(TimeSlot)}），因此不提供开关。
     */
    public record Trading(int criticalIntervalSec, int normalIntervalSec, int maxConcurrentDevices,
                          int minRequestIntervalMs) {
        public Trading {
            if (criticalIntervalSec <= 0 || normalIntervalSec <= 0) {
                throw new IllegalArgumentException("交易时段采集周期必须大于 0");
            }
            if (maxConcurrentDevices <= 0) {
                throw new IllegalArgumentException("交易时段最大并发设备数必须大于 0");
            }
            if (minRequestIntervalMs < 0) {
                throw new IllegalArgumentException("交易时段最小请求间隔不能为负");
            }
        }
    }

    /** 非强保护档位参数。 */
    public record Phase(int intervalSec, boolean allowFullWalk) {
        public Phase {
            if (intervalSec <= 0) {
                throw new IllegalArgumentException("采集周期必须大于 0");
            }
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    public SlotParams {
        if (trading == null || postClose == null || standard == null || night == null) {
            throw new IllegalArgumentException("时段参数不能为空");
        }
    }

    /** 默认参数：交易时段核心设备 120 秒 / 其余 300 秒、并发 4、最小间隔 200 ms；其余档位 60 秒全量。 */
    public static SlotParams defaults() {
        return new SlotParams(
                new Trading(120, 300, 4, 200),
                new Phase(60, true),
                new Phase(60, true),
                new Phase(60, true));
    }

    /** 解析 slot_params JSON；空值返回默认值，缺失字段回退默认值。 */
    public static SlotParams fromJson(String json) {
        if (json == null || json.isBlank()) {
            return defaults();
        }
        final JsonNode root;
        try {
            root = MAPPER.readTree(json);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("slot_params 不是合法 JSON：" + e.getOriginalMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("slot_params 必须为 JSON 对象");
        }
        SlotParams d = defaults();
        JsonNode t = root.path("trading");
        Trading trading = new Trading(
                intField(t, "criticalIntervalSec", d.trading().criticalIntervalSec()),
                intField(t, "normalIntervalSec", d.trading().normalIntervalSec()),
                intField(t, "maxConcurrentDevices", d.trading().maxConcurrentDevices()),
                intField(t, "minRequestIntervalMs", d.trading().minRequestIntervalMs()));
        return new SlotParams(
                trading,
                phase(root.path("postClose"), d.postClose()),
                phase(root.path("standard"), d.standard()),
                phase(root.path("night"), d.night()));
    }

    /** 指定档位、指定设备重要级别下的采集周期（秒）。 */
    public int intervalFor(TimeSlot slot, boolean criticalDevice) {
        return switch (slot) {
            case TRADING -> criticalDevice ? trading.criticalIntervalSec() : trading.normalIntervalSec();
            case POST_CLOSE -> postClose.intervalSec();
            case STANDARD -> standard.intervalSec();
            case NIGHT -> night.intervalSec();
        };
    }

    /** 指定档位是否允许整表采集（接口表 table 作业）。交易时段恒为禁止，不受策略配置影响。 */
    public boolean allowFullWalk(TimeSlot slot) {
        return switch (slot) {
            case TRADING -> false;
            case POST_CLOSE -> postClose.allowFullWalk();
            case STANDARD -> standard.allowFullWalk();
            case NIGHT -> night.allowFullWalk();
        };
    }

    /** 每站点最大并发设备数；0 表示不额外限制（非交易档位）。 */
    public int maxConcurrentDevices(TimeSlot slot) {
        return slot == TimeSlot.TRADING ? trading.maxConcurrentDevices() : 0;
    }

    /** 每请求最小间隔（毫秒）；0 表示不额外限制（非交易档位）。 */
    public int minRequestIntervalMs(TimeSlot slot) {
        return slot == TimeSlot.TRADING ? trading.minRequestIntervalMs() : 0;
    }

    private static Phase phase(JsonNode node, Phase fallback) {
        return new Phase(intField(node, "intervalSec", fallback.intervalSec()),
                boolField(node, "allowFullWalk", fallback.allowFullWalk()));
    }

    private static int intField(JsonNode node, String field, int fallback) {
        if (node == null || !node.isObject()) {
            return fallback;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return fallback;
        }
        if (!v.isIntegralNumber()) {
            throw new IllegalArgumentException("slot_params." + field + " 必须为整数");
        }
        return v.intValue();
    }

    private static boolean boolField(JsonNode node, String field, boolean fallback) {
        if (node == null || !node.isObject()) {
            return fallback;
        }
        JsonNode v = node.get(field);
        if (v == null || v.isNull()) {
            return fallback;
        }
        if (!v.isBoolean()) {
            throw new IllegalArgumentException("slot_params." + field + " 必须为布尔值");
        }
        return v.booleanValue();
    }
}

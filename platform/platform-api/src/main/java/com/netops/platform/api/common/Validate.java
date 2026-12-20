package com.netops.platform.api.common;

import com.netops.platform.core.common.ApiException;

/** 请求参数校验工具：失败统一抛出 400（NOP-1001）。 */
public final class Validate {

    private Validate() {
    }

    /** 必填文本：去除首尾空白后非空且不超过 maxLen。 */
    public static String text(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            throw ApiException.validation(field + " 不能为空");
        }
        String s = value.trim();
        if (s.length() > maxLen) {
            throw ApiException.validation(field + " 长度不能超过 " + maxLen);
        }
        return s;
    }

    /** 可选文本：空白归一为 null；非空时去除首尾空白并校验长度。 */
    public static String optional(String value, String field, int maxLen) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String s = value.trim();
        if (s.length() > maxLen) {
            throw ApiException.validation(field + " 长度不能超过 " + maxLen);
        }
        return s;
    }

    /** 可选整数：null 取默认值，否则校验范围。 */
    public static int intRange(Integer value, String field, int min, int max, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value < min || value > max) {
            throw ApiException.validation(field + " 取值范围为 " + min + "–" + max);
        }
        return value;
    }

    /** 分页页码（从 1 起）。 */
    public static int page(Integer page) {
        if (page == null) {
            return 1;
        }
        if (page < 1) {
            throw ApiException.validation("page 必须大于等于 1");
        }
        return page;
    }

    /** 分页大小（1–200）。 */
    public static int size(Integer size) {
        return intRange(size, "size", 1, 200, 20);
    }

    /** 枚举值校验。 */
    public static String oneOf(String value, String field, java.util.Set<String> allowed) {
        if (value == null || !allowed.contains(value)) {
            throw ApiException.validation(field + " 取值无效：" + value + "（可选：" + String.join("、", allowed) + "）");
        }
        return value;
    }
}

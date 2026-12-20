package com.netops.platform.core.common;

import java.util.List;

/**
 * 统一分页响应体：{@code { items, total, page, size }}（见 06 接口设计 1.1 节）。
 */
public record PageResult<T>(List<T> items, long total, int page, int size) {

    public PageResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}

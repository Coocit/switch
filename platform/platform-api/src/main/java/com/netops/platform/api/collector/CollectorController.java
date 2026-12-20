package com.netops.platform.api.collector;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.collector.CollectorInfo;
import com.netops.platform.core.collector.CollectorService;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.common.PageResult;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 采集器列表：状态、版本、能力、队列积压、最近心跳；按当前用户站点范围过滤，可按站点与状态筛选。 */
@RestController
@RequestMapping("/api/v1/collectors")
public class CollectorController {

    private final CollectorService collectors;

    public CollectorController(CollectorService collectors) {
        this.collectors = collectors;
    }

    @GetMapping
    public ApiResponse<PageResult<CollectorInfo>> list(@RequestParam(required = false) String siteId,
                                                        @RequestParam(required = false) String status,
                                                        @RequestParam(required = false) Integer page,
                                                        @RequestParam(required = false) Integer size) {
        AuthContext.requirePermission(Permissions.DEVICE_READ);
        int p = Validate.page(page);
        int s = Validate.size(size);
        String siteFilter = Validate.optional(siteId, "siteId", 64);
        List<String> allowed;
        if (siteFilter != null) {
            AuthContext.requireSite(siteFilter);
            allowed = List.of(siteFilter);
        } else {
            allowed = AuthContext.siteFilter();
        }
        String st = Validate.optional(status, "status", 16);
        if (st != null && !CollectorInfo.STATUS_ONLINE.equals(st) && !CollectorInfo.STATUS_OFFLINE.equals(st)) {
            throw ApiException.validation("status 取值无效：" + st + "（可选：online、offline）");
        }
        return ApiResponse.ok(collectors.list(allowed, siteFilter, st, p, s));
    }
}

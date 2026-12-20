package com.netops.platform.api.record;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.Validate;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditEntry;
import com.netops.platform.core.audit.AuditFilter;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 记录检索（{@code /api/v1/records/{type}}）。M0 仅实现 {@code audit}（需 audit:read 权限）；
 * 其余类型（alarm / syslog / trap / task / report / login / system）随 M1 提供。
 */
@RestController
@RequestMapping("/api/v1/records")
public class RecordController {

    private final AuditService audit;

    public RecordController(AuditService audit) {
        this.audit = audit;
    }

    @GetMapping("/{type}")
    public ApiResponse<Map<String, Object>> records(@PathVariable String type,
                                                    @RequestParam(required = false) String siteId,
                                                    @RequestParam(required = false) String userId,
                                                    @RequestParam(required = false) String action,
                                                    @RequestParam(required = false) String objectType,
                                                    @RequestParam(required = false) String objectId,
                                                    @RequestParam(required = false) Long from,
                                                    @RequestParam(required = false) Long to,
                                                    @RequestParam(required = false) Integer limit,
                                                    @RequestParam(required = false) Integer offset) {
        if (!"audit".equals(type)) {
            throw ApiException.validation("暂不支持的记录类型：" + type + "（M0 仅支持 audit）");
        }
        AuthContext.requirePermission(Permissions.AUDIT_READ);
        String siteFilter = Validate.optional(siteId, "siteId", 64);
        if (siteFilter != null) {
            AuthContext.requireSite(siteFilter);
        }
        AuditFilter filter = new AuditFilter(siteFilter, Validate.optional(userId, "userId", 64),
                Validate.optional(action, "action", 100), Validate.optional(objectType, "objectType", 64),
                Validate.optional(objectId, "objectId", 128), from, to, limit, offset);
        List<AuditEntry> items = audit.search(filter);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("items", items);
        data.put("count", items.size());
        data.put("limit", filter.limit());
        data.put("offset", filter.offset());
        return ApiResponse.ok(data);
    }
}

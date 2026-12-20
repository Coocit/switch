package com.netops.platform.api.secret;

import com.netops.platform.api.common.ApiResponse;
import com.netops.platform.api.common.ClientIp;
import com.netops.platform.api.common.TraceContext;
import com.netops.platform.api.security.AuthContext;
import com.netops.platform.api.security.AuthPrincipal;
import com.netops.platform.api.security.Permissions;
import com.netops.platform.core.audit.AuditService;
import com.netops.platform.core.common.ApiException;
import com.netops.platform.core.security.SecretStore;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 中心密钥管理（需 setting:manage 权限）：保存隧道 SSH 私钥、站点令牌等以 {@code secret://<键>} 引用的凭据。
 *
 * <p>写入后明文不再返回；列表只给出引用、KEK 版本与更新时间；审计只记录引用，不记录明文。
 */
@RestController
@RequestMapping("/api/v1/secrets")
public class SecretController {

    private final SecretStore secrets;
    private final AuditService audit;

    public SecretController(SecretStore secrets, AuditService audit) {
        this.secrets = secrets;
        this.audit = audit;
    }

    public record PutSecretRequest(String ref, String value) {
    }

    @GetMapping
    public ApiResponse<List<SecretStore.SecretInfo>> list() {
        AuthContext.requirePermission(Permissions.SETTING_MANAGE);
        return ApiResponse.ok(secrets.list());
    }

    @PutMapping
    public ApiResponse<SecretStore.SecretInfo> put(@RequestBody(required = false) PutSecretRequest request, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SETTING_MANAGE);
        if (request == null) {
            throw ApiException.validation("请求体不能为空");
        }
        boolean existed = request.ref() != null && secrets.exists(request.ref().trim());
        SecretStore.SecretInfo info = secrets.put(request.ref(), request.value());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("ref", info.ref());
        after.put("kekVersion", info.kekVersion());
        after.put("operation", existed ? "update" : "create");
        audit.record(null, principal.actorId(), existed ? "secret.update" : "secret.create", "secret", info.ref(), null, after,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(info);
    }

    @DeleteMapping
    public ApiResponse<Void> delete(@RequestParam(required = false) String ref, HttpServletRequest http) {
        AuthPrincipal principal = AuthContext.requirePermission(Permissions.SETTING_MANAGE);
        if (ref == null || ref.isBlank()) {
            throw ApiException.validation("缺少 ref 参数");
        }
        String normalized = SecretStore.normalizeRef(ref);
        if (!secrets.delete(normalized)) {
            throw ApiException.notFound("密钥不存在：" + normalized);
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("ref", normalized);
        audit.record(null, principal.actorId(), "secret.delete", "secret", normalized, before, null,
                ClientIp.of(http), TraceContext.traceId());
        return ApiResponse.ok(null);
    }
}

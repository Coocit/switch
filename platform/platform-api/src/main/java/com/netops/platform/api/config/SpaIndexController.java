package com.netops.platform.api.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 前端首页入口：仅当配置了 {@code netops.web.dir}（中心托管前端）时生效，
 * 把根路径 {@code /} 转发到静态资源 {@code index.html}（由 {@link WebStaticConfig} 提供）。
 *
 * <p>Spring MVC 的静态资源映射（含 {@code /**}）在部分版本下不匹配根路径，因此单独登记此转发。
 */
@Controller
@ConditionalOnExpression("!'${netops.web.dir:}'.isEmpty()")
public class SpaIndexController {

    @GetMapping("/")
    public String index() {
        return "forward:/index.html";
    }
}

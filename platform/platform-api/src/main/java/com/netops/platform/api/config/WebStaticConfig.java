package com.netops.platform.api.config;

import java.io.IOException;
import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.PathResourceResolver;

/**
 * 前端静态资源托管：配置 {@code netops.web.dir}（环境变量 {@code NETOPS_WEB_DIR}，指向 {@code web/dist}）后，
 * 由中心服务在同一端口同时提供 Web 前端页面与 API，实现“一条命令起后端 + 前端”。
 *
 * <p>SPA 路由回退：非接口路径中不带扩展名且文件不存在的请求返回 {@code index.html}，由前端路由接管；
 * {@code /api}、{@code /internal}、{@code /ws} 等接口路径永不回退，避免把接口 404 误返回页面。
 * 未配置或目录不存在时不注册任何静态映射，服务仅提供 API。
 */
@Configuration
public class WebStaticConfig implements WebMvcConfigurer {

    private static final Logger log = LoggerFactory.getLogger(WebStaticConfig.class);

    private final String webDir;

    public WebStaticConfig(@Value("${netops.web.dir:}") String webDir) {
        this.webDir = webDir;
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        if (webDir == null || webDir.isBlank()) {
            return;
        }
        Path root = Paths.get(webDir.trim()).toAbsolutePath().normalize();
        if (!Files.isDirectory(root) || !Files.isRegularFile(root.resolve("index.html"))) {
            log.warn("netops.web.dir 指向的目录不存在或缺少 index.html：{}，本次仅提供 API（不托管前端）", root);
            return;
        }
        log.info("已启用前端静态资源托管：{}", root);
        // "/" 单独登记：部分 Spring MVC 版本下 /** 不匹配根路径
        registry.addResourceHandler("/", "/**")
                .addResourceLocations(root.toUri().toString())
                .resourceChain(true)
                .addResolver(new SpaResourceResolver(root));
    }

    /** 是否属于后端接口路径（这些路径不参与 SPA 回退）。 */
    static boolean isApiPath(String path) {
        String p = path.startsWith("/") ? path : "/" + path;
        return p.equals("/api") || p.startsWith("/api/")
                || p.equals("/internal") || p.startsWith("/internal/")
                || p.equals("/ws") || p.startsWith("/ws/")
                || p.equals("/swagger-ui") || p.startsWith("/swagger-ui/")
                || p.startsWith("/swagger-ui.html")
                || p.startsWith("/v3/api-docs")
                || p.equals("/error");
    }

    /** SPA 资源解析器：优先返回真实文件，前端路由路径回退到 index.html，缺失的静态资源返回 404。 */
    static final class SpaResourceResolver extends PathResourceResolver {

        private final Path root;

        SpaResourceResolver(Path root) {
            this.root = root;
        }

        private static boolean isDirectory(Resource resource) {
            try {
                return resource.getFile().isDirectory();
            } catch (IOException e) {
                // 非文件系统资源视为普通资源
                return false;
            }
        }

        @Override
        protected Resource getResource(String resourcePath, Resource location) throws IOException {
            Resource direct = resourcePath.isEmpty() || resourcePath.endsWith("/") ? null : super.getResource(resourcePath, location);
            if (direct != null && direct.exists() && direct.isReadable() && !isDirectory(direct)) {
                return direct;
            }
            if (isApiPath(resourcePath)) {
                return null;
            }
            String clean = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;
            // 带扩展名的路径视为静态资源（缺失即 404），其余视为前端路由并回退到 index.html
            int slash = clean.lastIndexOf('/');
            String last = slash >= 0 ? clean.substring(slash + 1) : clean;
            if (!clean.isEmpty() && last.contains(".")) {
                return null;
            }
            Path index = root.resolve("index.html");
            if (!Files.isRegularFile(index)) {
                return null;
            }
            try {
                return new org.springframework.core.io.UrlResource(index.toUri().toURL());
            } catch (MalformedURLException e) {
                return null;
            }
        }
    }
}

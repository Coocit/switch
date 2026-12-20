package com.netops.platform.api.config;

import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.Components;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** OpenAPI 文档配置（springdoc，访问路径见 application.yml）。 */
@Configuration
public class OpenApiConfig {

    @Bean
    public OpenAPI netopsOpenApi() {
        return new OpenAPI()
                .info(new Info()
                        .title("NetOps 网络监控平台 API")
                        .version("v1")
                        .description("NOP 对外接口（/api/v1）与内部采集接口（/internal/v1），见《06 接口设计说明书》"))
                .components(new Components().addSecuritySchemes("bearer",
                        new SecurityScheme().type(SecurityScheme.Type.HTTP).scheme("bearer").bearerFormat("JWT 或 nop_ 令牌")));
    }
}

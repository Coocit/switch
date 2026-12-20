package com.netops.platform.api;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * NetOps 平台中心服务入口：对外提供 {@code /api/v1}、内部采集接口 {@code /internal/v1} 与 WebSocket {@code /ws}。
 * 领域服务全部位于 {@code platform-core}，本模块只负责接口层与运行时装配。
 */
@SpringBootApplication(scanBasePackages = "com.netops.platform")
@EnableScheduling
public class PlatformApplication {

    public static void main(String[] args) {
        SpringApplication.run(PlatformApplication.class, args);
    }
}

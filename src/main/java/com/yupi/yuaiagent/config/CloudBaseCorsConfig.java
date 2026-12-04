package com.yupi.yuaiagent.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * cloudbase profile 下的跨域配置。
 *
 * <p>个人版环境没有可自定义路由的网关域名，前端静态托管在 *.tcloudbaseapp.com，
 * 后端云托管在 *.run.tcloudbase.com，两者不同源。前端通过 VITE_API_BASE_URL
 * 指向后端绝对地址，因此后端需要放开 CORS（普通请求与 EventSource/SSE 都适用）。
 */
@Configuration
@Profile("cloudbase")
public class CloudBaseCorsConfig implements WebMvcConfigurer {

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/**")
                .allowedOriginPatterns(
                        "https://*.tcloudbaseapp.com",
                        "https://*.app.tcloudbase.com",
                        "https://*.run.tcloudbase.com",
                        "http://localhost:*",
                        "http://127.0.0.1:*")
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .exposedHeaders("Content-Type", "Cache-Control")
                .maxAge(3600);
    }
}

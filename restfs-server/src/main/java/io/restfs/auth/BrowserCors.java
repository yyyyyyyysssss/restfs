package io.restfs.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.filter.CorsFilter;

import java.util.List;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(BrowserCors.Settings.class)
class BrowserCors {
    @ConfigurationProperties("restfs.cors")
    record Settings(boolean enabled, List<String> allowedOrigins) {}

    @Bean
    FilterRegistrationBean<CorsFilter> browserRequests(Settings settings) {
        var config = new CorsConfiguration();
        if (settings.enabled()) {
            var origins = settings.allowedOrigins();
            if (origins == null || origins.isEmpty() || origins.stream().anyMatch(o -> o.isBlank() || o.contains("*")))
                throw new IllegalArgumentException("Set explicit restfs.cors.allowed-origins");
            config.setAllowedOrigins(origins);
        }
        config.setAllowedMethods(List.of("GET", "HEAD", "POST", "PUT", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("Authorization", "Content-Type", "Idempotency-Key", "X-Checksum-SHA256",
                "X-Part-SHA256", "Range", "If-Range", "If-None-Match", "If-Modified-Since"));
        config.setExposedHeaders(List.of("ETag", "Content-Length", "Content-Range", "Accept-Ranges",
                "Content-Disposition", "Location", "Retry-After", "X-Request-Id"));
        config.setMaxAge(600L);
        var bean = new FilterRegistrationBean<>(new CorsFilter(request -> config));
        bean.addUrlPatterns("/api/v1/files/*", "/api/v1/uploads/*", "/api/v1/signed/*",
                "/api/v1/upload-capabilities", "/api/v1/storages");
        bean.setOrder(-110);
        bean.setEnabled(settings.enabled());
        return bean;
    }
}

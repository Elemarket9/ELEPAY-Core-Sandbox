package com.elepay.operations;

import java.time.Duration;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.CacheControl;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/** Only existing content-addressed Vite JS, CSS and font files receive immutable caching. */
@Configuration(proxyBeanMethods = false)
class ViteAssetCaching implements WebMvcConfigurer {
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/assets/{name:[A-Za-z0-9._-]+-[A-Za-z0-9_-]{8}\\.(?:js|css|woff2)}")
                .addResourceLocations("classpath:/static/assets/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable());
    }
}

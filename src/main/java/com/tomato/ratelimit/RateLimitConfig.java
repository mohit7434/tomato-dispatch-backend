package com.tomato.ratelimit;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfig implements WebMvcConfigurer {

    private final RateLimitProperties props;
    private final RedisTokenBucket bucket;

    public RateLimitConfig(RateLimitProperties props, RedisTokenBucket bucket) {
        this.props = props;
        this.bucket = bucket;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new RateLimitInterceptor(props, bucket)).addPathPatterns("/api/**");
    }
}

package com.tomato.ratelimit;

import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.Locale;

/**
 * Runs after Spring Security, so the user is known: authenticated routes are counted per user id,
 * auth routes (and anything anonymous) per client IP. Over the limit: RateLimitedException -> 429.
 */
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimitProperties props;
    private final RedisTokenBucket bucket;

    public RateLimitInterceptor(RateLimitProperties props, RedisTokenBucket bucket) {
        this.props = props;
        this.bucket = bucket;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        // Count each request once: SSE completion and error pages come back as other dispatch types.
        if (!props.enabled() || request.getDispatcherType() != DispatcherType.REQUEST) {
            return true;
        }
        RateLimitGroup group = RateLimitGroup.of(request.getMethod(), request.getRequestURI());
        if (group == null) {
            return true;
        }
        String key = "ratelimit:" + group.name().toLowerCase(Locale.ROOT) + ":" + subject(group, request);
        RedisTokenBucket.Decision d = bucket.tryConsume(key, props.perMinute(group));
        if (!d.allowed()) {
            throw new RateLimitedException(d.retryAfterSeconds());
        }
        return true;
    }

    private String subject(RateLimitGroup group, HttpServletRequest request) {
        if (!group.keyedByIp()) {
            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !(auth instanceof AnonymousAuthenticationToken)) {
                return "user:" + auth.getName();
            }
        }
        return "ip:" + clientIp(request);
    }

    private String clientIp(HttpServletRequest request) {
        if (props.trustForwardedFor()) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                return forwarded.split(",")[0].trim();
            }
        }
        return request.getRemoteAddr();
    }
}

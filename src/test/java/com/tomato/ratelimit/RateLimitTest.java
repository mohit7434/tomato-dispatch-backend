package com.tomato.ratelimit;

import com.tomato.common.error.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Pure rules, fail-open and the 429 shape. No Redis needed. */
class RateLimitTest {

    // ---------------- which group ----------------

    @Test
    void authRoutesAreCountedPerIp() {
        assertThat(RateLimitGroup.of("POST", "/api/auth/login")).isEqualTo(RateLimitGroup.AUTH);
        assertThat(RateLimitGroup.of("POST", "/api/auth/register")).isEqualTo(RateLimitGroup.AUTH);
        assertThat(RateLimitGroup.of("POST", "/api/auth/refresh")).isEqualTo(RateLimitGroup.AUTH);
        assertThat(RateLimitGroup.AUTH.keyedByIp()).isTrue();
        assertThat(RateLimitGroup.ORDERS.keyedByIp()).isFalse();
    }

    @Test
    void specificGroups() {
        assertThat(RateLimitGroup.of("POST", "/api/orders")).isEqualTo(RateLimitGroup.ORDERS);
        assertThat(RateLimitGroup.of("POST", "/api/riders/6f1c/location")).isEqualTo(RateLimitGroup.LOCATION);
        assertThat(RateLimitGroup.of("POST", "/api/support/ask")).isEqualTo(RateLimitGroup.SUPPORT);
        assertThat(RateLimitGroup.of("GET", "/api/orders/6f1c/track")).isEqualTo(RateLimitGroup.TRACK);
    }

    @Test
    void everythingElseUnderApiIsGeneral() {
        assertThat(RateLimitGroup.of("GET", "/api/orders/6f1c")).isEqualTo(RateLimitGroup.GENERAL);
        assertThat(RateLimitGroup.of("POST", "/api/orders/6f1c/accept")).isEqualTo(RateLimitGroup.GENERAL);
        assertThat(RateLimitGroup.of("GET", "/api/orders")).isEqualTo(RateLimitGroup.GENERAL);
        assertThat(RateLimitGroup.of("GET", "/api/riders/6f1c/location")).isEqualTo(RateLimitGroup.GENERAL);
    }

    @Test
    void exemptRoutesAreNeverLimited() {
        assertThat(RateLimitGroup.of("POST", "/api/payments/webhook")).isNull();
        assertThat(RateLimitGroup.of("POST", "/api/eval/actors")).isNull();
        assertThat(RateLimitGroup.of("GET", "/docs")).isNull();
        assertThat(RateLimitGroup.of("GET", "/v3/api-docs")).isNull();
        assertThat(RateLimitGroup.of("GET", "/actuator/health")).isNull();
    }

    @Test
    void eachGroupHasItsOwnLimit() {
        RateLimitProperties p = new RateLimitProperties(true, false, 10, 20, 30, 11, 21, 300);
        assertThat(p.perMinute(RateLimitGroup.AUTH)).isEqualTo(10);
        assertThat(p.perMinute(RateLimitGroup.ORDERS)).isEqualTo(20);
        assertThat(p.perMinute(RateLimitGroup.LOCATION)).isEqualTo(30);
        assertThat(p.perMinute(RateLimitGroup.SUPPORT)).isEqualTo(11);
        assertThat(p.perMinute(RateLimitGroup.TRACK)).isEqualTo(21);
        assertThat(p.perMinute(RateLimitGroup.GENERAL)).isEqualTo(300);
    }

    // ---------------- fail open ----------------

    @Test
    void redisDownAllowsTheRequest() {
        StringRedisTemplate broken = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new RedisConnectionFailureException("Redis is down");
            }
        };
        RedisTokenBucket.Decision d = new RedisTokenBucket(broken).tryConsume("ratelimit:test:x", 1);
        assertThat(d.allowed()).isTrue();
    }

    @Test
    void zeroLimitMeansNoLimit() {
        StringRedisTemplate untouched = new StringRedisTemplate() {
            @Override
            public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
                throw new AssertionError("Redis must not be called");
            }
        };
        assertThat(new RedisTokenBucket(untouched).tryConsume("k", 0).allowed()).isTrue();
    }

    // ---------------- 429 shape ----------------

    @Test
    void rateLimitedIs429WithRetryAfterInTheStandardShape() {
        ResponseEntity<ProblemDetail> r = new GlobalExceptionHandler().handleRateLimited(new RateLimitedException(7));

        assertThat(r.getStatusCode().value()).isEqualTo(429);
        assertThat(r.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).isEqualTo("7");
        ProblemDetail body = r.getBody();
        assertThat(body).isNotNull();
        assertThat(body.getTitle()).isEqualTo("Too Many Requests");
        assertThat(body.getDetail()).contains("7 s");
        assertThat(body.getProperties()).containsEntry("code", "RATE_LIMITED").containsEntry("errors", List.of());
    }
}

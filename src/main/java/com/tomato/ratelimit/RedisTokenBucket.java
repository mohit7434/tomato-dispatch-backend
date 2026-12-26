package com.tomato.ratelimit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Token bucket in Redis, one atomic Lua script per request, so the limit holds across app instances.
 * Uses Redis's own clock (TIME), so instances with drifting clocks still agree.
 * If Redis fails, the request is allowed (fail open) and a WARN is logged at most once a minute:
 * a broken limiter must never take the app down.
 */
@Component
public class RedisTokenBucket {

    private static final Logger log = LoggerFactory.getLogger(RedisTokenBucket.class);

    /** KEYS[1] bucket; ARGV[1] capacity, ARGV[2] refill tokens per ms. Returns {allowed 0/1, retryAfterMs}. */
    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>("""
            local cap = tonumber(ARGV[1])
            local rate = tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local d = redis.call('HMGET', KEYS[1], 'tokens', 'ts')
            local tokens = tonumber(d[1])
            local ts = tonumber(d[2])
            if tokens == nil or ts == nil then
              tokens = cap
              ts = now
            end
            tokens = math.min(cap, tokens + math.max(0, now - ts) * rate)
            local allowed = 0
            local retry = 0
            if tokens >= 1 then
              tokens = tokens - 1
              allowed = 1
            else
              retry = math.ceil((1 - tokens) / rate)
            end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'ts', tostring(now))
            redis.call('PEXPIRE', KEYS[1], math.ceil(cap / rate) + 1000)
            return {allowed, retry}
            """, List.class);

    public record Decision(boolean allowed, long retryAfterSeconds) {
        static final Decision ALLOW = new Decision(true, 0);
    }

    private final StringRedisTemplate redis;
    private final AtomicLong lastWarnMs = new AtomicLong();

    public RedisTokenBucket(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /** Takes one token from the bucket. perMinute is both the burst size and the refill per minute. */
    public Decision tryConsume(String key, int perMinute) {
        if (perMinute <= 0) {
            return Decision.ALLOW; // 0 or less means "no limit" for that group
        }
        try {
            List<?> r = redis.execute(SCRIPT, List.of(key),
                    String.valueOf(perMinute), String.valueOf(perMinute / 60_000.0));
            if (r == null || r.size() < 2) {
                return Decision.ALLOW;
            }
            boolean allowed = ((Number) r.get(0)).longValue() == 1;
            long retryMs = ((Number) r.get(1)).longValue();
            return allowed ? Decision.ALLOW : new Decision(false, Math.max(1, (retryMs + 999) / 1000));
        } catch (RuntimeException e) {
            long now = System.currentTimeMillis();
            long last = lastWarnMs.get();
            if (now - last > 60_000 && lastWarnMs.compareAndSet(last, now)) {
                log.warn("Rate limiter unavailable ({}); allowing requests", e.getClass().getSimpleName());
            }
            return Decision.ALLOW;
        }
    }
}

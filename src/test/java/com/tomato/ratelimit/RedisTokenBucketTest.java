package com.tomato.ratelimit;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** The Lua token bucket against a real Redis. Needs Docker. Skip with: mvn test -DexcludedGroups=race,docker */
@Tag("docker")
class RedisTokenBucketTest {

    static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:8"))
            .withExposedPorts(6379)
            .waitingFor(Wait.forListeningPort());

    static LettuceConnectionFactory factory;
    static RedisTokenBucket bucket;

    @BeforeAll
    static void start() {
        REDIS.start();
        factory = new LettuceConnectionFactory(REDIS.getHost(), REDIS.getMappedPort(6379));
        factory.afterPropertiesSet();
        factory.start();
        bucket = new RedisTokenBucket(new StringRedisTemplate(factory));
    }

    @AfterAll
    static void stop() {
        factory.destroy();
        REDIS.stop();
    }

    private static String key() {
        return "ratelimit:test:" + UUID.randomUUID();
    }

    @Test
    void allowsUpToTheLimitThenRefuses() {
        String k = key();
        assertThat(bucket.tryConsume(k, 3).allowed()).isTrue();
        assertThat(bucket.tryConsume(k, 3).allowed()).isTrue();
        assertThat(bucket.tryConsume(k, 3).allowed()).isTrue();

        RedisTokenBucket.Decision refused = bucket.tryConsume(k, 3);
        assertThat(refused.allowed()).isFalse();
        // 3 per minute = one token every 20 s.
        assertThat(refused.retryAfterSeconds()).isBetween(1L, 20L);
    }

    @Test
    void bucketsAreIndependent() {
        String a = key();
        String b = key();
        assertThat(bucket.tryConsume(a, 1).allowed()).isTrue();
        assertThat(bucket.tryConsume(a, 1).allowed()).isFalse();
        assertThat(bucket.tryConsume(b, 1).allowed()).isTrue();
    }

    @Test
    void tokensRefillOverTime() throws InterruptedException {
        String k = key();
        // 120 per minute = 2 per second.
        assertThat(bucket.tryConsume(k, 120).allowed()).isTrue();
        for (int i = 0; i < 119; i++) {
            bucket.tryConsume(k, 120);
        }
        assertThat(bucket.tryConsume(k, 120).allowed()).isFalse();

        Thread.sleep(700);
        assertThat(bucket.tryConsume(k, 120).allowed()).isTrue();
    }
}

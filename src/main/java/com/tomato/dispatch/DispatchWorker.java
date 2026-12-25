package com.tomato.dispatch;

import com.tomato.rider.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.stream.StreamMessageListenerContainer;
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamMessageListenerContainerOptions;
import org.springframework.data.redis.stream.StreamMessageListenerContainer.StreamReadRequest;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

/**
 * Consumer side of dispatch: a Redis Stream consumer group, so several workers (and several app
 * instances) share the queue and each job goes to one of them.
 *
 * <p>Every job is acknowledged after one attempt, success or not. A failed attempt is not lost:
 * the order stays READY with no rider, and the reconciler (step 6.3) enqueues it again.
 */
@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final RedisConnectionFactory connectionFactory;
    private final StringRedisTemplate redis;
    private final DispatchService dispatch;
    private final int workers;
    private final String instanceId = UUID.randomUUID().toString().substring(0, 8);
    private StreamMessageListenerContainer<String, MapRecord<String, String, String>> container;

    public DispatchWorker(RedisConnectionFactory connectionFactory, StringRedisTemplate redis,
                          DispatchService dispatch, @Value("${tomato.dispatch.workers:2}") int workers) {
        this.connectionFactory = connectionFactory;
        this.redis = redis;
        this.dispatch = dispatch;
        this.workers = workers;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        createGroupIfMissing();

        StreamMessageListenerContainerOptions<String, MapRecord<String, String, String>> options =
                StreamMessageListenerContainerOptions.builder()
                        .pollTimeout(Duration.ofSeconds(2))
                        .batchSize(10)
                        .build();
        container = StreamMessageListenerContainer.create(connectionFactory, options);

        for (int i = 0; i < workers; i++) {
            Consumer consumer = Consumer.from(RedisKeys.DISPATCH_GROUP, "worker-" + instanceId + "-" + i);
            container.register(
                    StreamReadRequest.builder(StreamOffset.create(RedisKeys.DISPATCH_QUEUE, ReadOffset.lastConsumed()))
                            .consumer(consumer)
                            .autoAcknowledge(false)
                            .cancelOnError(e -> false)  // keep consuming after an error
                            .errorHandler(e -> log.warn("Dispatch stream read failed; retrying", e))
                            .build(),
                    this::onJob);
        }
        container.start();
        log.info("Dispatch worker started with {} consumer(s)", workers);
    }

    private void onJob(MapRecord<String, String, String> record) {
        try {
            String raw = record.getValue().get("order_id");
            if (raw != null) {
                dispatch.dispatch(UUID.fromString(raw));
            }
        } catch (RuntimeException e) {
            log.warn("Dispatch attempt failed for job {}; the reconciler will retry", record.getId(), e);
        } finally {
            redis.opsForStream().acknowledge(RedisKeys.DISPATCH_QUEUE, RedisKeys.DISPATCH_GROUP, record.getId());
        }
    }

    /** XGROUP CREATE dispatch:queue dispatchers 0 MKSTREAM, ignoring "group already exists". */
    private void createGroupIfMissing() {
        try {
            redis.execute((RedisCallback<Object>) c -> {
                c.streamCommands().xGroupCreate(RedisKeys.DISPATCH_QUEUE.getBytes(StandardCharsets.UTF_8),
                        RedisKeys.DISPATCH_GROUP, ReadOffset.from("0"), true);
                return null;
            });
        } catch (RuntimeException e) {
            if (!String.valueOf(rootMessage(e)).contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage();
    }

    @PreDestroy
    public void stop() {
        if (container != null) {
            container.stop();
        }
    }
}

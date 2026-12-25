package com.tomato.dispatch;

import com.tomato.rider.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisStreamCommands.XAddOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.Map;
import java.util.UUID;

/**
 * Producer side of dispatch. A job only means "look for a rider for this order"; the worker
 * re-checks everything in Postgres, so a duplicate or stale job is harmless.
 */
@Component
public class DispatchQueue {

    private static final Logger log = LoggerFactory.getLogger(DispatchQueue.class);
    /** Old entries are trimmed so the stream can't grow forever. */
    private static final long MAX_LEN = 100_000;

    private final StringRedisTemplate redis;

    public DispatchQueue(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * Enqueue once the current transaction commits, so the worker never sees a job for a change
     * that was rolled back. Outside a transaction, enqueues immediately.
     */
    public void enqueueAfterCommit(UUID orderId) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    enqueue(orderId);
                }
            });
        } else {
            enqueue(orderId);
        }
    }

    public void enqueue(UUID orderId) {
        try {
            redis.opsForStream().add(
                    StreamRecords.string(Map.of("order_id", orderId.toString())).withStreamKey(RedisKeys.DISPATCH_QUEUE),
                    XAddOptions.maxlen(MAX_LEN).approximateTrimming(true));
        } catch (RuntimeException e) {
            // Redis being down must never fail the order change. The reconciler (step 6.3)
            // finds READY orders with no rider and no open offer and enqueues them again.
            log.warn("Could not enqueue dispatch job for order {}; the reconciler will retry", orderId, e);
        }
    }
}

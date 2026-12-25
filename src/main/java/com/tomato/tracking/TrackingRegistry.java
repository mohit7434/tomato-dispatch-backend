package com.tomato.tracking;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The open tracking streams in THIS app instance, by order. Redis pub/sub delivers every event to
 * every instance; each instance forwards it only to its own streams, so any instance can serve any stream.
 */
@Component
public class TrackingRegistry {

    private static final Logger log = LoggerFactory.getLogger(TrackingRegistry.class);

    private final Map<UUID, Set<TrackingSink>> byOrder = new ConcurrentHashMap<>();

    public void register(UUID orderId, TrackingSink sink) {
        byOrder.computeIfAbsent(orderId, id -> ConcurrentHashMap.newKeySet()).add(sink);
    }

    /** Called when a client disconnects or its stream times out. */
    public void unregister(UUID orderId, TrackingSink sink) {
        byOrder.computeIfPresent(orderId, (id, sinks) -> {
            sinks.remove(sink);
            return sinks.isEmpty() ? null : sinks;
        });
    }

    /** Sends to every stream of the order. Dead streams are dropped; a terminal event closes all of them. */
    public void deliver(TrackingEvent event) {
        Set<TrackingSink> sinks = byOrder.get(event.orderId());
        if (sinks == null) {
            return;
        }
        for (TrackingSink sink : sinks) {
            try {
                sink.send(event);
            } catch (IOException | RuntimeException e) {
                log.debug("Tracking stream for order {} is gone; dropping it", event.orderId());
                unregister(event.orderId(), sink);
                continue;
            }
            if (event.terminal()) {
                sink.close();
                unregister(event.orderId(), sink);
            }
        }
    }

    public int openStreams(UUID orderId) {
        Set<TrackingSink> sinks = byOrder.get(orderId);
        return sinks == null ? 0 : sinks.size();
    }
}

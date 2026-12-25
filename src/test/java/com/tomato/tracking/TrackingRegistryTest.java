package com.tomato.tracking;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class TrackingRegistryTest {

    private final TrackingRegistry registry = new TrackingRegistry();
    private final UUID order = UUID.randomUUID();
    private final UUID otherOrder = UUID.randomUUID();

    /** Collects what it receives. */
    static class ListSink implements TrackingSink {
        final List<TrackingEvent> received = new ArrayList<>();
        boolean closed;
        boolean broken;

        @Override
        public void send(TrackingEvent event) throws IOException {
            if (broken) {
                throw new IOException("client gone");
            }
            received.add(event);
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private TrackingEvent event(UUID orderId, String status, boolean terminal) {
        return new TrackingEvent(TrackingEvent.STATUS, orderId, status, null, null, null, null,
                null, null, terminal, Instant.now());
    }

    @Test
    void deliversOnlyToStreamsOfThatOrder() {
        ListSink a = new ListSink();
        ListSink b = new ListSink();
        registry.register(order, a);
        registry.register(otherOrder, b);

        registry.deliver(event(order, "READY", false));

        assertThat(a.received).hasSize(1);
        assertThat(b.received).isEmpty();
    }

    @Test
    void deliversToEveryStreamOfTheOrder() {
        ListSink a = new ListSink();
        ListSink b = new ListSink();
        registry.register(order, a);
        registry.register(order, b);

        registry.deliver(event(order, "PICKED_UP", false));

        assertThat(a.received).hasSize(1);
        assertThat(b.received).hasSize(1);
    }

    @Test
    void brokenStreamIsDroppedAndOthersStillReceive() {
        ListSink broken = new ListSink();
        broken.broken = true;
        ListSink ok = new ListSink();
        registry.register(order, broken);
        registry.register(order, ok);

        registry.deliver(event(order, "READY", false));

        assertThat(ok.received).hasSize(1);
        assertThat(registry.openStreams(order)).isEqualTo(1);
    }

    @Test
    void terminalEventIsSentThenStreamsClose() {
        ListSink a = new ListSink();
        registry.register(order, a);

        registry.deliver(event(order, "DELIVERED", true));

        assertThat(a.received).extracting(TrackingEvent::status).containsExactly("DELIVERED");
        assertThat(a.closed).isTrue();
        assertThat(registry.openStreams(order)).isZero();
    }

    @Test
    void unregisterRemovesTheStream() {
        ListSink a = new ListSink();
        registry.register(order, a);
        registry.unregister(order, a);

        registry.deliver(event(order, "READY", false));

        assertThat(a.received).isEmpty();
        assertThat(registry.openStreams(order)).isZero();
    }

    @Test
    void eventForOrderWithNoStreamsIsIgnored() {
        registry.deliver(event(order, "READY", false)); // no exception
        assertThat(registry.openStreams(order)).isZero();
    }
}

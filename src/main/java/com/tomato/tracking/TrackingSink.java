package com.tomato.tracking;

import java.io.IOException;

/** Somewhere tracking events are written to: an SSE stream in production, a list in tests. */
public interface TrackingSink {

    /** Sends one event. Throws if the client is gone. */
    void send(TrackingEvent event) throws IOException;

    /** Keeps an idle connection open through proxies. Throws if the client is gone. */
    default void heartbeat() throws IOException {
    }

    /** Ends the stream. */
    void close();
}

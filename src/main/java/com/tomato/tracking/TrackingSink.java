package com.tomato.tracking;

import java.io.IOException;

/** Somewhere tracking events are written to: an SSE stream in production, a list in tests. */
public interface TrackingSink {

    /** Sends one event. Throws if the client is gone. */
    void send(TrackingEvent event) throws IOException;

    /** Ends the stream. */
    void close();
}

package com.tomato.tracking;

import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/** A TrackingSink backed by one SSE connection. The event's type is the SSE event name. */
class SseTrackingSink implements TrackingSink {

    private final SseEmitter emitter;
    private final ObjectMapper mapper;

    SseTrackingSink(SseEmitter emitter, ObjectMapper mapper) {
        this.emitter = emitter;
        this.mapper = mapper;
    }

    @Override
    public void send(TrackingEvent event) throws IOException {
        emitter.send(SseEmitter.event()
                .name(event.type())
                .data(mapper.writeValueAsString(event), MediaType.APPLICATION_JSON));
    }

    @Override
    public void heartbeat() throws IOException {
        emitter.send(SseEmitter.event().comment("heartbeat"));
    }

    @Override
    public void close() {
        emitter.complete();
    }
}

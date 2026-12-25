package com.tomato.rider;

import java.util.UUID;

/** Every Redis key in one place. Redis holds only fast state that can be rebuilt from Postgres. */
public final class RedisKeys {

    private RedisKeys() {
    }

    /** GEO set of online riders' positions. Also written by the eval hook. */
    public static final String RIDERS_GEO = "riders:geo";

    /** ZSET: rider id -> last ping time (epoch millis). Absent = offline. Also written by the eval hook. */
    public static final String RIDERS_HEARTBEAT = "riders:heartbeat";

    /** Last known position, kept after the rider leaves riders:geo, so tracking can still show it. */
    public static String riderLastPos(UUID riderId) {
        return "rider:" + riderId + ":last_pos";
    }
}

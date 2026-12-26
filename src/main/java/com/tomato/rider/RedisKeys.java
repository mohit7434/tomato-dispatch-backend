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

    /** Redis Stream of dispatch jobs, one entry per "find a rider for this order". */
    public static final String DISPATCH_QUEUE = "dispatch:queue";

    /** Consumer group reading DISPATCH_QUEUE. */
    public static final String DISPATCH_GROUP = "dispatchers";

    /** ZSET: offer id -> expiry time (epoch millis). The 30-second timers. */
    public static final String OFFER_TIMEOUTS = "dispatch:offer-timeouts";

    /** ZSET: order id -> when to try again (epoch millis), for orders with no rider free. */
    public static final String DISPATCH_RETRY = "dispatch:retry";

    /** HASH: order id -> how many times dispatch found no rider (for back-off). */
    public static final String DISPATCH_ATTEMPTS = "dispatch:attempts";

    /** SET of a rider's active order ids, for sending their pings to the right trackers. Rebuildable from Postgres. */
    public static String riderOrders(UUID riderId) {
        return "rider:" + riderId + ":orders";
    }

    /** Pub/sub channel carrying one order's tracking events. */
    public static String trackingChannel(UUID orderId) {
        return "tracking:order:" + orderId;
    }

    /** HASH: order id -> last ETA (seconds) sent to that order's customers, for the ETA throttle. */
    public static final String TRACKING_LAST_ETA = "tracking:last_eta";

    /** Pattern each app instance subscribes to, to receive every order's tracking events. */
    public static final String TRACKING_PATTERN = "tracking:order:*";

    /** HASH: geohash cell -> "LEVEL|demand|supply|computedAtMillis", replaced every 30 s, expires on its own. */
    public static final String SURGE_CELLS = "surge:cells";

    /** Last known position, kept after the rider leaves riders:geo, so tracking can still show it. */
    public static String riderLastPos(UUID riderId) {
        return "rider:" + riderId + ":last_pos";
    }
}

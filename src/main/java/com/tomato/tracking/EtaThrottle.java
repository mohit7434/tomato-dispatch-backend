package com.tomato.tracking;

/**
 * Decides whether a new ETA is worth sending. Pure rule, unit-tested.
 * A rider ping arrives every 5 s; sending an "eta" event each time would flicker the customer's
 * screen by a few seconds. We send only when the ETA moved by at least the threshold.
 */
public final class EtaThrottle {

    private EtaThrottle() {
    }

    /**
     * @param lastSent        the ETA last sent to this order's customers, or null if none yet
     * @param current         the ETA now, or null if none can be given
     * @param minChangeSeconds smallest change worth sending (30 by default)
     */
    public static boolean shouldSend(Long lastSent, Long current, long minChangeSeconds) {
        if (current == null) {
            return false;            // nothing honest to send
        }
        if (lastSent == null) {
            return true;             // first ETA for this order
        }
        return Math.abs(current - lastSent) >= minChangeSeconds;
    }
}

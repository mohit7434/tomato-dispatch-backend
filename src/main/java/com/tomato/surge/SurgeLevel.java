package com.tomato.surge;

public enum SurgeLevel {
    NORMAL,
    HIGH,
    SEVERE;

    /**
     * The rule, kept pure for unit tests:
     * fewer than minWaitingOrders waiting -> NORMAL (one or two orders are not a surge);
     * no free rider at all -> SEVERE (no division by zero);
     * demand / supply >= severeRatio -> SEVERE, >= highRatio -> HIGH, else NORMAL.
     */
    public static SurgeLevel of(int demand, int supply, SurgeProperties p) {
        if (demand < p.minWaitingOrders()) {
            return NORMAL;
        }
        if (supply <= 0) {
            return SEVERE;
        }
        double ratio = (double) demand / supply;
        if (ratio >= p.severeRatio()) {
            return SEVERE;
        }
        return ratio >= p.highRatio() ? HIGH : NORMAL;
    }
}

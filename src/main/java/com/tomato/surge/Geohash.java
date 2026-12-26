package com.tomato.surge;

/**
 * Geohash: turns a latitude/longitude into a short code for a grid square. Points in the same
 * square share the code, so it is a cheap way to group orders and riders by area.
 * Precision 5 gives squares of about 4.9 km x 4.9 km (less east-west away from the equator).
 */
public final class Geohash {

    private static final char[] BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz".toCharArray();
    private static final int[] BITS = {16, 8, 4, 2, 1};

    private Geohash() {
    }

    public static String encode(double lat, double lng, int precision) {
        if (precision < 1 || precision > 12) {
            throw new IllegalArgumentException("precision must be 1..12");
        }
        double[] latRange = {-90.0, 90.0};
        double[] lngRange = {-180.0, 180.0};
        StringBuilder hash = new StringBuilder(precision);
        boolean evenBit = true; // bits alternate: longitude first, then latitude
        int bit = 0;
        int ch = 0;
        while (hash.length() < precision) {
            double[] range = evenBit ? lngRange : latRange;
            double value = evenBit ? lng : lat;
            double mid = (range[0] + range[1]) / 2;
            if (value >= mid) {
                ch |= BITS[bit];
                range[0] = mid;
            } else {
                range[1] = mid;
            }
            evenBit = !evenBit;
            if (bit < 4) {
                bit++;
            } else {
                hash.append(BASE32[ch]);
                bit = 0;
                ch = 0;
            }
        }
        return hash.toString();
    }

    /** The centre of a geohash square, as {lat, lng}. */
    public static double[] center(String hash) {
        double[] latRange = {-90.0, 90.0};
        double[] lngRange = {-180.0, 180.0};
        boolean evenBit = true;
        for (char c : hash.toCharArray()) {
            int idx = indexOf(c);
            for (int mask : BITS) {
                double[] range = evenBit ? lngRange : latRange;
                double mid = (range[0] + range[1]) / 2;
                if ((idx & mask) != 0) {
                    range[0] = mid;
                } else {
                    range[1] = mid;
                }
                evenBit = !evenBit;
            }
        }
        return new double[]{(latRange[0] + latRange[1]) / 2, (lngRange[0] + lngRange[1]) / 2};
    }

    private static int indexOf(char c) {
        for (int i = 0; i < BASE32.length; i++) {
            if (BASE32[i] == c) {
                return i;
            }
        }
        throw new IllegalArgumentException("Not a geohash character: " + c);
    }
}

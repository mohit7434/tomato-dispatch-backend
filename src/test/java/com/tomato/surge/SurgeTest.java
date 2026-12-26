package com.tomato.surge;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

class SurgeTest {

    private final SurgeProperties p = SurgeProperties.defaults();

    // ---------------- geohash ----------------

    @Test
    void encodesKnownGeohashes() {
        // Reference value from the original geohash definition.
        assertThat(Geohash.encode(57.64911, 10.40744, 11)).isEqualTo("u4pruydqqvj");
        assertThat(Geohash.encode(18.5204, 73.8567, 5)).isEqualTo("tek92");   // Pune
        assertThat(Geohash.encode(-33.8688, 151.2093, 5)).isEqualTo("r3gx2"); // Sydney
    }

    @Test
    void nearbyPointsShareACellAndFarPointsDont() {
        // ~1.1 km apart, same 5 km square.
        assertThat(Geohash.encode(18.5304, 73.8567, 5)).isEqualTo(Geohash.encode(18.5204, 73.8567, 5));
        // ~13 km away.
        assertThat(Geohash.encode(18.60, 73.95, 5)).isNotEqualTo("tek92");
    }

    @Test
    void centerIsInsideTheCell() {
        double[] c = Geohash.center("tek92");
        assertThat(c[0]).isCloseTo(18.5229, within(0.0001));
        assertThat(c[1]).isCloseTo(73.8501, within(0.0001));
        assertThat(Geohash.encode(c[0], c[1], 5)).isEqualTo("tek92");
    }

    @Test
    void rejectsBadInput() {
        assertThatThrownBy(() -> Geohash.encode(0, 0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Geohash.center("tek9a")).isInstanceOf(IllegalArgumentException.class); // 'a' is not used
    }

    // ---------------- levels ----------------

    @Test
    void fewWaitingOrdersAreNeverASurge() {
        assertThat(SurgeLevel.of(2, 0, p)).isEqualTo(SurgeLevel.NORMAL);
        assertThat(SurgeLevel.of(0, 0, p)).isEqualTo(SurgeLevel.NORMAL);
    }

    @Test
    void noFreeRiderIsSevereWithoutDividingByZero() {
        assertThat(SurgeLevel.of(3, 0, p)).isEqualTo(SurgeLevel.SEVERE);
    }

    @Test
    void ratioDecidesTheLevel() {
        assertThat(SurgeLevel.of(4, 4, p)).isEqualTo(SurgeLevel.NORMAL);  // 1.0
        assertThat(SurgeLevel.of(5, 4, p)).isEqualTo(SurgeLevel.NORMAL);  // 1.25
        assertThat(SurgeLevel.of(6, 4, p)).isEqualTo(SurgeLevel.HIGH);    // 1.5 exactly
        assertThat(SurgeLevel.of(11, 4, p)).isEqualTo(SurgeLevel.HIGH);   // 2.75
        assertThat(SurgeLevel.of(12, 4, p)).isEqualTo(SurgeLevel.SEVERE); // 3.0 exactly
    }

    @Test
    void thresholdsAreConfigurable() {
        SurgeProperties strict = new SurgeProperties(true, 30_000, 5, 1, 1.0, 2.0, 5, 8);
        assertThat(SurgeLevel.of(1, 1, strict)).isEqualTo(SurgeLevel.HIGH);
        assertThat(SurgeLevel.of(2, 1, strict)).isEqualTo(SurgeLevel.SEVERE);
    }
}

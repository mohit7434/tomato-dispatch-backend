package com.tomato.tracking;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EtaThrottleTest {

    @Test
    void firstEtaIsAlwaysSent() {
        assertThat(EtaThrottle.shouldSend(null, 600L, 30)).isTrue();
    }

    @Test
    void noEtaIsNeverSent() {
        assertThat(EtaThrottle.shouldSend(null, null, 30)).isFalse();
        assertThat(EtaThrottle.shouldSend(600L, null, 30)).isFalse();
    }

    @Test
    void smallChangesAreSkipped() {
        assertThat(EtaThrottle.shouldSend(600L, 600L, 30)).isFalse();
        assertThat(EtaThrottle.shouldSend(600L, 580L, 30)).isFalse();
        assertThat(EtaThrottle.shouldSend(600L, 629L, 30)).isFalse();
    }

    @Test
    void changesOfThirtySecondsOrMoreAreSent() {
        assertThat(EtaThrottle.shouldSend(600L, 570L, 30)).isTrue();  // 30 s sooner
        assertThat(EtaThrottle.shouldSend(600L, 630L, 30)).isTrue();  // 30 s later
        assertThat(EtaThrottle.shouldSend(600L, 300L, 30)).isTrue();
    }

    @Test
    void thresholdIsConfigurable() {
        assertThat(EtaThrottle.shouldSend(600L, 590L, 10)).isTrue();
        assertThat(EtaThrottle.shouldSend(600L, 590L, 60)).isFalse();
    }
}

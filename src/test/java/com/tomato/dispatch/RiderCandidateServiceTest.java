package com.tomato.dispatch;

import com.tomato.dispatch.RiderCandidateService.Candidate;
import com.tomato.dispatch.RiderGeoIndex.Nearby;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RiderCandidateServiceTest {

    private static final double LAT = 18.52;
    private static final double LNG = 73.85;
    private final UUID order = UUID.randomUUID();
    private final UUID near = UUID.randomUUID();
    private final UUID mid = UUID.randomUUID();
    private final UUID far = UUID.randomUUID();

    private final RiderGeoIndex geo = mock(RiderGeoIndex.class);
    private final RiderEligibilityRepository eligibility = mock(RiderEligibilityRepository.class);
    private final RiderCandidateService service =
            new RiderCandidateService(geo, eligibility, new double[]{8, 3, 5}, 50);

    @Test
    void returnsEligibleRidersNearestFirstFromFirstRadius() {
        when(geo.within(LAT, LNG, 3, 50)).thenReturn(List.of(new Nearby(near, 0.5), new Nearby(mid, 1.2)));
        // Postgres returns a set, in no particular order; the result must keep Redis' order.
        when(eligibility.eligible(eq(order), any())).thenReturn(Set.of(mid, near));

        List<Candidate> result = service.find(order, LAT, LNG);

        assertThat(result).extracting(Candidate::riderId).containsExactly(near, mid);
        assertThat(result).allMatch(c -> c.radiusKm() == 3);
        verify(geo, never()).within(anyDouble(), anyDouble(), eq(5.0), anyInt());
    }

    @Test
    void skipsIneligibleRiders() {
        when(geo.within(LAT, LNG, 3, 50)).thenReturn(List.of(new Nearby(near, 0.5), new Nearby(mid, 1.2)));
        when(eligibility.eligible(eq(order), any())).thenReturn(Set.of(mid));

        assertThat(service.find(order, LAT, LNG)).extracting(Candidate::riderId).containsExactly(mid);
    }

    @Test
    void widensTo5WhenNobodyEligibleWithin3() {
        when(geo.within(LAT, LNG, 3, 50)).thenReturn(List.of(new Nearby(near, 0.5)));
        when(geo.within(LAT, LNG, 5, 50)).thenReturn(List.of(new Nearby(near, 0.5), new Nearby(mid, 4.1)));
        when(eligibility.eligible(eq(order), eq(List.of(near)))).thenReturn(Set.of());
        when(eligibility.eligible(eq(order), eq(List.of(near, mid)))).thenReturn(Set.of(mid));

        List<Candidate> result = service.find(order, LAT, LNG);

        assertThat(result).extracting(Candidate::riderId).containsExactly(mid);
        assertThat(result.getFirst().radiusKm()).isEqualTo(5);
    }

    @Test
    void widensTo8() {
        when(geo.within(LAT, LNG, 3, 50)).thenReturn(List.of());
        when(geo.within(LAT, LNG, 5, 50)).thenReturn(List.of());
        when(geo.within(LAT, LNG, 8, 50)).thenReturn(List.of(new Nearby(far, 7.4)));
        when(eligibility.eligible(eq(order), eq(List.of(far)))).thenReturn(Set.of(far));

        List<Candidate> result = service.find(order, LAT, LNG);

        assertThat(result).extracting(Candidate::riderId).containsExactly(far);
        assertThat(result.getFirst().radiusKm()).isEqualTo(8);
    }

    @Test
    void emptyWhenNobodyEligibleWithin8() {
        when(geo.within(anyDouble(), anyDouble(), anyDouble(), anyInt())).thenReturn(List.of(new Nearby(near, 0.5)));
        when(eligibility.eligible(eq(order), any())).thenReturn(Set.of());

        assertThat(service.find(order, LAT, LNG)).isEmpty();
    }

    @Test
    void doesNotQueryPostgresWhenRedisFindsNobody() {
        when(geo.within(anyDouble(), anyDouble(), anyDouble(), anyInt())).thenReturn(List.of());

        assertThat(service.find(order, LAT, LNG)).isEmpty();
        verify(eligibility, never()).eligible(any(), any());
    }

    @Test
    void surgeStartRadiusSkipsSmallerRadii() {
        when(geo.within(anyDouble(), anyDouble(), anyDouble(), anyInt())).thenReturn(List.of());
        service.find(order, LAT, LNG, 5);

        verify(geo, never()).within(LAT, LNG, 3, 50);
        var inOrder = org.mockito.Mockito.inOrder(geo);
        inOrder.verify(geo).within(LAT, LNG, 5, 50);
        inOrder.verify(geo).within(LAT, LNG, 8, 50);
    }

    @Test
    void startRadiusBeyondTheLargestStillSearchesTheLargest() {
        when(geo.within(LAT, LNG, 8, 50)).thenReturn(List.of(new Nearby(far, 7.4)));
        when(eligibility.eligible(eq(order), eq(List.of(far)))).thenReturn(Set.of(far));

        assertThat(service.find(order, LAT, LNG, 12)).extracting(Candidate::riderId).containsExactly(far);
        verify(geo, never()).within(LAT, LNG, 3, 50);
        verify(geo, never()).within(LAT, LNG, 5, 50);
    }

    @Test
    void radiiAreUsedSmallestFirstWhateverTheConfigOrder() {
        when(geo.within(anyDouble(), anyDouble(), anyDouble(), anyInt())).thenReturn(List.of());
        service.find(order, LAT, LNG);

        var inOrder = org.mockito.Mockito.inOrder(geo);
        inOrder.verify(geo).within(LAT, LNG, 3, 50);
        inOrder.verify(geo).within(LAT, LNG, 5, 50);
        inOrder.verify(geo).within(LAT, LNG, 8, 50);
    }
}

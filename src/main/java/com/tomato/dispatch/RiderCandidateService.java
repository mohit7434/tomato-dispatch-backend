package com.tomato.dispatch;

import com.tomato.dispatch.RiderGeoIndex.Nearby;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Finds riders to offer an order to: nearest first, widening the radius (3 km, then 5, then 8)
 * until at least one eligible rider is found.
 */
@Service
public class RiderCandidateService {

    public record Candidate(UUID riderId, double distanceKm, double radiusKm) {
    }

    private final RiderGeoIndex geo;
    private final RiderEligibilityRepository eligibility;
    private final double[] radiiKm;
    private final int perRadiusLimit;

    public RiderCandidateService(RiderGeoIndex geo, RiderEligibilityRepository eligibility,
                                 @Value("${tomato.dispatch.radii-km:3,5,8}") double[] radiiKm,
                                 @Value("${tomato.dispatch.candidates-per-radius:50}") int perRadiusLimit) {
        this.geo = geo;
        this.eligibility = eligibility;
        this.radiiKm = Arrays.copyOf(radiiKm, radiiKm.length);
        Arrays.sort(this.radiiKm);
        this.perRadiusLimit = perRadiusLimit;
    }

    /**
     * Eligible riders near the pickup point, nearest first, from the smallest radius that has any.
     * Empty if nobody eligible is within the largest radius.
     */
    public List<Candidate> find(UUID orderId, double pickupLat, double pickupLng) {
        return find(orderId, pickupLat, pickupLng, 0);
    }

    /**
     * Same, but radii smaller than startRadiusKm are skipped (surge: a busy area starts wider).
     * If startRadiusKm is above every configured radius, only the largest is searched.
     */
    public List<Candidate> find(UUID orderId, double pickupLat, double pickupLng, double startRadiusKm) {
        double largest = radiiKm[radiiKm.length - 1];
        double start = Math.min(startRadiusKm, largest);
        for (double radius : radiiKm) {
            if (radius < start) {
                continue;
            }
            List<Nearby> nearby = geo.within(pickupLat, pickupLng, radius, perRadiusLimit);
            if (nearby.isEmpty()) {
                continue;
            }
            Set<UUID> ok = eligibility.eligible(orderId, nearby.stream().map(Nearby::riderId).toList());
            List<Candidate> candidates = nearby.stream()
                    .filter(n -> ok.contains(n.riderId()))   // keeps Redis' nearest-first order
                    .map(n -> new Candidate(n.riderId(), n.distanceKm(), radius))
                    .toList();
            if (!candidates.isEmpty()) {
                return candidates;
            }
        }
        return List.of();
    }
}

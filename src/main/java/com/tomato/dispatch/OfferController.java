package com.tomato.dispatch;

import com.tomato.common.error.ApiException;
import com.tomato.dispatch.OfferService.DeclineResult;
import com.tomato.order.OrderDtos.OrderView;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/** PDF contract routes for offers. {riderId} must be the caller; an admin may also read offers. */
@RestController
@RequestMapping("/api/riders/{riderId}/offers")
public class OfferController {

    private final OfferService offers;

    public OfferController(OfferService offers) {
        this.offers = offers;
    }

    public record OfferItem(UUID offerId, UUID orderId) {
    }

    /** Exactly {"offers": [{"offer_id", "order_id"}]}: open offers that can still be accepted. */
    public record OffersResponse(List<OfferItem> offers) {
    }

    @GetMapping
    public OffersResponse list(Authentication auth, @PathVariable UUID riderId) {
        if (!isAdmin(auth)) {
            requireSelf(auth, riderId);
        }
        return new OffersResponse(offers.activeOffers(riderId).stream()
                .map(o -> new OfferItem(o.offerId(), o.orderId()))
                .toList());
    }

    @PostMapping("/{offerId}/accept")
    public OrderView accept(Authentication auth, @PathVariable UUID riderId, @PathVariable UUID offerId) {
        requireSelf(auth, riderId);
        return offers.accept(riderId, offerId);
    }

    @PostMapping("/{offerId}/decline")
    public DeclineResult decline(Authentication auth, @PathVariable UUID riderId, @PathVariable UUID offerId) {
        requireSelf(auth, riderId);
        return offers.decline(riderId, offerId);
    }

    private static boolean isAdmin(Authentication auth) {
        return auth.getAuthorities().stream().map(GrantedAuthority::getAuthority).anyMatch("ROLE_ADMIN"::equals);
    }

    private static void requireSelf(Authentication auth, UUID riderId) {
        if (!riderId.toString().equals(auth.getName())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You can only act as yourself");
        }
    }
}

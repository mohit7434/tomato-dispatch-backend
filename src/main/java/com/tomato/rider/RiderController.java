package com.tomato.rider;

import com.tomato.common.error.ApiException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

    private final RiderLocationService locations;

    public RiderController(RiderLocationService locations) {
        this.locations = locations;
    }

    public record LocationPing(
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    /** PDF contract: a ping every 5 seconds. Stored in Redis and acknowledged with 202. */
    @PostMapping("/{id}/location")
    public ResponseEntity<Void> location(Authentication auth, @PathVariable UUID id,
                                         @Valid @RequestBody LocationPing ping) {
        requireSelf(auth, id);
        locations.recordPing(id, ping.lat(), ping.lng());
        return ResponseEntity.accepted().build();
    }

    /** A rider can only act as themself: {id} in the path must be the rider in the token. */
    static void requireSelf(Authentication auth, UUID id) {
        if (!id.toString().equals(auth.getName())) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "You can only act as yourself");
        }
    }
}

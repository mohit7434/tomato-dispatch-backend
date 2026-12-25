package com.tomato.customer;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class CustomerDtos {

    private CustomerDtos() {
    }

    public record ProfileView(UUID id, String email, String name, String phone,
                              String addressText, double lat, double lng) {
    }

    /** Full replace of the profile and the single delivery address. Email and password are not changed here. */
    public record UpdateProfileRequest(
            @NotBlank @Size(max = 100) String name,
            @NotBlank @Pattern(regexp = "^[0-9+()\\- ]{7,20}$", message = "must be a valid phone number") String phone,
            @NotBlank @Size(max = 300) String addressText,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    /** History row. Full details, including items, come from GET /api/orders/{id}. */
    public record OrderSummary(UUID id, UUID restaurantId, UUID riderId, String status,
                               String paymentStatus, long total, Instant createdAt) {
    }

    public record Page<T>(List<T> items, int limit, int offset) {
    }
}

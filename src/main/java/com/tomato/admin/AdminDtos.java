package com.tomato.admin;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AdminDtos {

    private AdminDtos() {
    }

    public record CreateRestaurantRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 72) String password,
            @NotBlank @Size(max = 100) String name,
            @NotNull @DecimalMin("-90") @DecimalMax("90") Double lat,
            @NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
    }

    public record CreateRiderRequest(
            @NotBlank @Email @Size(max = 254) String email,
            @NotBlank @Size(min = 8, max = 72) String password,
            @NotNull @Min(1) @Max(10) Integer capacity) {
    }

    public record RestaurantCreated(
            UUID id, String email, String name, double lat, double lng,
            @JsonProperty("is_open") boolean isOpen) {
    }

    public record RiderCreated(UUID id, String email, int capacity, String status) {
    }

    /** Admin list row: enough to find an order and act on it, without its items. */
    public record OrderSummary(
            UUID id, UUID customerId, UUID restaurantId, UUID riderId,
            String status, String paymentStatus, long total, Instant createdAt) {
    }

    public record PaymentSummary(
            UUID id, UUID orderId, long amountCents, String currency, String paymentMethod,
            String status, String transactionId, String note, Instant createdAt, Instant updatedAt) {
    }

    public record Page<T>(List<T> items, int limit, int offset) {
    }
}

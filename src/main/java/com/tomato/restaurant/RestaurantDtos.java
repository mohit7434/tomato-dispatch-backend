package com.tomato.restaurant;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class RestaurantDtos {

    private RestaurantDtos() {
    }

    public record RestaurantView(UUID id, String name, @JsonProperty("is_open") boolean isOpen,
                                 double lat, double lng) {
    }

    public record RestaurantProfileView(UUID id, String email, String name,
                                        @JsonProperty("is_open") boolean isOpen, double lat, double lng) {
    }

    public record OpenRequest(@JsonProperty("is_open") @NotNull Boolean isOpen) {
    }

    /** price in paise: 1 to 10,00,000 (Rs 0.01 to Rs 10,000). */
    public record MenuItemRequest(
            @NotBlank @Size(max = 100) String name,
            @NotNull @Min(1) @Max(1_000_000) Long price,
            Boolean available) {
    }

    public record MenuItemView(UUID id, String name, long price, boolean available) {
    }

    public record MenuView(UUID restaurantId, @JsonProperty("is_open") boolean isOpen, List<MenuItemView> items) {
    }

    public record OrderSummary(UUID id, UUID customerId, UUID riderId, String status,
                               String paymentStatus, long total, Instant createdAt) {
    }

    public record Page<T>(List<T> items, int limit, int offset) {
    }
}

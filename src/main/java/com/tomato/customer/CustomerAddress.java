package com.tomato.customer;

import java.util.UUID;

public record CustomerAddress(UUID customerId, String addressText, double lat, double lng) {
}

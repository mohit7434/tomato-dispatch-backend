package com.tomato.rider;

import java.util.UUID;

public record Rider(UUID id, String status, int capacity, int active) {
}

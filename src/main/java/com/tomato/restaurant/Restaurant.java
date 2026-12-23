package com.tomato.restaurant;

import java.util.UUID;

public record Restaurant(UUID id, String name, boolean open, double lat, double lng) {
}

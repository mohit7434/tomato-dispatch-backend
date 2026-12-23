package com.tomato.auth;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "tomato.jwt")
public record JwtProperties(String secret, Duration accessTtl, Duration refreshTtl) {
}

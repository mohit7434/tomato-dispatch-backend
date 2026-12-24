package com.tomato.payment;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;

@Configuration
@EnableConfigurationProperties(WebhookProperties.class)
public class PaymentConfig {

    /** A replaceable clock, so tests can check the replay window without waiting. */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}

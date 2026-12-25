package com.tomato.common.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Turns on @Scheduled background jobs (sweepers, reconciler). */
@Configuration
@EnableScheduling
public class SchedulingConfig {
}

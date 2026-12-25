package com.tomato.tracking;

import com.tomato.rider.RedisKeys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.PatternTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import tools.jackson.databind.ObjectMapper;

/**
 * One Redis subscription per app instance (PSUBSCRIBE tracking:order:*). Each event is handed to
 * this instance's TrackingRegistry, which forwards it to the open streams for that order, if any.
 */
@Configuration
public class TrackingSubscriberConfig {

    private static final Logger log = LoggerFactory.getLogger(TrackingSubscriberConfig.class);

    @Bean
    public RedisMessageListenerContainer trackingListenerContainer(RedisConnectionFactory connectionFactory,
                                                                   TrackingRegistry registry, ObjectMapper mapper) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener((message, pattern) -> {
            try {
                TrackingEvent event = mapper.readValue(message.getBody(), TrackingEvent.class);
                registry.deliver(event);
            } catch (RuntimeException e) {
                log.warn("Ignoring unreadable tracking message", e);
            }
        }, new PatternTopic(RedisKeys.TRACKING_PATTERN));
        return container;
    }
}

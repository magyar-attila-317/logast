package com.example.orders;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
@EnableConfigurationProperties(OrderEventPublisher.EventTopics.class)
public class OrderEventPublisher {
    enum EventKind { SHIPPED, RETURNED }

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final EventTopics eventTopics;

    OrderEventPublisher(KafkaTemplate<String, String> kafkaTemplate, EventTopics eventTopics) {
        this.kafkaTemplate = kafkaTemplate;
        this.eventTopics = eventTopics;
    }

    public void publish(EventKind kind, String payload) {
        publishToTopic(resolveTopic(kind), payload);
    }

    public void publishToTopic(String topic, String payload) {
        kafkaTemplate.send(topic, payload);
    }

    private String resolveTopic(EventKind kind) {
        return switch (kind) {
            case SHIPPED -> eventTopics.shipped();
            case RETURNED -> eventTopics.returned();
        };
    }

    @ConfigurationProperties(prefix = "orders.events")
    public record EventTopics(String shipped, String returned, String cancelled) {
    }
}

package com.example.orders;

import java.util.function.Consumer;
import org.springframework.stereotype.Service;

@Service
class OrderCancellation {
    private final OrderEventPublisher publisher;
    private final OrderEventPublisher.EventTopics eventTopics;

    OrderCancellation(OrderEventPublisher publisher, OrderEventPublisher.EventTopics eventTopics) {
        this.publisher = publisher;
        this.eventTopics = eventTopics;
    }

    Consumer<String> canceller() {
        return payload -> publisher.publishToTopic(eventTopics.cancelled(), payload);
    }
}

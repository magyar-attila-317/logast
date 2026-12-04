package com.example.shipping;

import org.springframework.kafka.core.KafkaTemplate;

abstract class AbstractEventProducer<E> {
    private final KafkaTemplate<String, String> kafkaTemplate;

    protected AbstractEventProducer(KafkaTemplate<String, String> kafkaTemplate) {
        this.kafkaTemplate = kafkaTemplate;
    }

    protected abstract String resolveTopic(E event);

    public void send(E event) {
        String topic = resolveTopic(event);
        kafkaTemplate.send(topic, String.valueOf(event));
    }
}

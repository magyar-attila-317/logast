package com.example.shipping;

import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

@Service
class DispatchEventProducer extends AbstractEventProducer<String> {
    private final String topic;

    DispatchEventProducer(@Qualifier("dispatchKafkaTemplate") KafkaTemplate<String, String> kafkaTemplate,
                          StreamProperties streamProperties) {
        super(kafkaTemplate);
        StreamProperties.Stream dispatch = streamProperties.dispatch();
        this.topic = dispatch.topics().mainInbound();
    }

    @Override
    protected String resolveTopic(String event) {
        return topic;
    }
}

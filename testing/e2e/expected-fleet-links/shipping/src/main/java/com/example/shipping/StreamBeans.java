package com.example.shipping;

import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

@Configuration
@EnableConfigurationProperties(StreamProperties.class)
class StreamBeans {
    @Bean
    KafkaTemplate<String, String> dispatchKafkaTemplate(StreamProperties streamProperties) {
        return kafkaTemplate(streamProperties.dispatch().producer());
    }

    private KafkaTemplate<String, String> kafkaTemplate(StreamProperties.Producer producer) {
        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(producerConfig(producer)));
    }

    private Map<String, Object> producerConfig(StreamProperties.Producer producer) {
        Map<String, Object> config = new HashMap<>();
        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, producer.bootstrapServers());
        config.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return config;
    }
}

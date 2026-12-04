package dev.logast.export;

import dev.logast.Fixtures;
import dev.logast.Logast;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #374: Kafka brokers a service configures itself ({@code put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, x)} in a factory
 * of its own), {@code x} followed to its {@code @ConfigurationProperties} key, are the service's {@code kafkaBootstrap}.
 */
class KafkaBootstrapTest {
    @TempDir
    Path tmp;

    @Test
    void brokersPutIntoAProducerConfigAreFollowedToTheirKey() throws IOException {
        Path root = tmp.resolve("gateway");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/gateway"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("StreamProperties.java"), """
                package com.example.gateway;

                import org.springframework.boot.context.properties.ConfigurationProperties;

                @ConfigurationProperties(prefix = "streams")
                public record StreamProperties(Stream orders) {
                    public record Stream(Producer producer) {
                    }

                    public record Producer(String bootstrapServers) {
                    }
                }
                """);
        Files.writeString(src.resolve("StreamBeans.java"), """
                package com.example.gateway;

                import java.util.HashMap;
                import java.util.Map;
                import org.apache.kafka.clients.producer.ProducerConfig;
                import org.springframework.boot.context.properties.EnableConfigurationProperties;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.kafka.core.DefaultKafkaProducerFactory;
                import org.springframework.kafka.core.KafkaTemplate;

                @Configuration
                @EnableConfigurationProperties(StreamProperties.class)
                class StreamBeans {
                    @Bean
                    KafkaTemplate<String, String> ordersKafkaTemplate(StreamProperties streamProperties) {
                        return kafkaTemplate(streamProperties.orders().producer());
                    }

                    private KafkaTemplate<String, String> kafkaTemplate(StreamProperties.Producer producer) {
                        return new KafkaTemplate<>(new DefaultKafkaProducerFactory<>(config(producer, 0)));
                    }

                    // calls itself: following the producer must not run in circles
                    private Map<String, Object> config(StreamProperties.Producer producer, int attempt) {
                        if (attempt > 0) {
                            return config(producer, attempt - 1);
                        }
                        Map<String, Object> config = new HashMap<>();
                        config.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, producer.bootstrapServers());
                        return config;
                    }
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                streams:
                  orders:
                    producer:
                      bootstrapServers: ${ORDERS_BROKERS:kafka.example.net:9092}
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "gateway", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"kafkaBootstrap\":[\"${streams.orders.producer.bootstrapServers}\"]")
                .as("the key's chain, for the deployment to resolve").contains("\"streams.orders.producer.bootstrapServers\":{\"base\":\"${ORDERS_BROKERS:kafka.example.net:9092}\"}");
    }
}

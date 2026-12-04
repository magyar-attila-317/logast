package com.example.shipping;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "streams")
public record StreamProperties(Stream dispatch) {
    public record Stream(Topics topics, Producer producer) {
    }

    public record Topics(String mainInbound) {
    }

    public record Producer(String bootstrapServers) {
    }
}

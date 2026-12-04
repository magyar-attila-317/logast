package com.example.billing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
class OrderPlacedAudit {
    private static final Logger log = LoggerFactory.getLogger(OrderPlacedAudit.class);

    @KafkaListener(topics = "orders.placed", groupId = "billing")
    void onPlaced(String orderId) {
        log.info("Order placement noted [orderId={}]", orderId);
    }

    // #368: one property, split into several topics by SpEL
    @KafkaListener(topics = "#{'${billing.topics.audited:orders.placed,orders.cancelled,orders.shipped,shipments.dispatched}'.split(',')}", groupId = "billing-audit")
    void onAudited(String orderId) {
        log.info("Order audit noted [orderId={}]", orderId);
    }
}

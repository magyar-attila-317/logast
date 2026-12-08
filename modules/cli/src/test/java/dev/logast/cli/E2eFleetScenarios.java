package dev.logast.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #397: e2e scenarios: fleets: the overview, the report, fleet repos, adding repos read-only. */
abstract class E2eFleetScenarios extends E2ePackScenarios {

    /**
     * #113: fleet compares services. orders calls four services and sends a Kafka record:
     * <ul>
     *   <li>GET /shipments/{id} on shipping through a RestClient from the injected builder, its baseUrl from
     *   {@code ${shipping.url:http://shipping:8080}}: confirmed by the host (#128), the trace goes on;</li>
     *   <li>POST http://billing/invoices through RestClient.create() (HTTP_CLIENT_UNTRACED): breaks at orders, the caller.
     *   invoicing has POST /invoices too: the host decides for billing (#128);</li>
     *   <li>ledger.url + "/entries/" + id through a RestTemplate: ledger.url is set only in application-local.yml
     *   (localhost, left out) and application-k8s.yml (ledger.finance.svc.cluster.local): confirmed, ledger (#128);</li>
     *   <li>the same path on {@code ${archive.url:http://archive-service}}: a host that names no service of the fleet, listed
     *   under "Same path, other host" and not as a link to ledger (#128);</li>
     *   <li>GET /receipts/{id} without a base URL, which billing and invoicing both have: one ambiguous row (#128);</li>
     *   <li>OpenFeign {@code @FeignClient(name = "invoice-api")} POST /invoices: invoicing's spring.application.name,
     *   confirmed for invoicing (#128);</li>
     *   <li>topic orders.placed (sender and shipping's listener name it through a property set in application.yml),
     *   template observed: shipping's listener is observed (goes on), billing's is not (breaks at billing, the callee:
     *   KAFKA_OBSERVATION_DISABLED).</li>
     * </ul>
     * "Order shipped" is counted as orders.shipped in orders and as shipment.completed in shipping (a field counter):
     * reported as one outcome under two names. "Invoice sent" is invoices.sent in orders and billing: not reported.
     * Snapshot: the services, the fleet output and the comparison from the JSON snapshot (e2e/expected-fleet-links).
     */
    @Test
    void fleetFindsTraceBreaksBetweenServicesAndOneOutcomeUnderSeveralMetricNames() throws IOException {
        Path orders = tmp.resolve("orders");
        Path shipping = tmp.resolve("shipping");
        Path billing = tmp.resolve("billing");
        Path ledger = tmp.resolve("ledger");
        Path invoicing = tmp.resolve("invoicing");
        writeSource(orders, "com/example/orders/ShippingClient.java", """
                package com.example.orders;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                class ShippingClient {
                    private final RestClient restClient;

                    ShippingClient(RestClient.Builder builder, @Value("${shipping.url:http://shipping:8080}") String url) {
                        this.restClient = builder.baseUrl(url).build();
                    }

                    String status(long id) {
                        return restClient.get().uri("/shipments/{id}", id).retrieve().body(String.class);
                    }
                }
                """);
        writeSource(orders, "com/example/orders/InvoiceClient.java", """
                package com.example.orders;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                class InvoiceClient {
                    private final RestClient restClient = RestClient.create();

                    void request(String orderId) {
                        restClient.post().uri("http://billing/invoices").body(orderId).retrieve().toBodilessEntity();
                    }
                }
                """);
        writeSource(orders, "com/example/orders/LedgerClient.java", """
                package com.example.orders;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.boot.restclient.RestTemplateBuilder;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestTemplate;

                @Component
                class LedgerClient {
                    private final RestTemplate restTemplate;
                    private final String ledgerUrl;

                    LedgerClient(RestTemplateBuilder builder, @Value("${ledger.url}") String ledgerUrl) {
                        this.restTemplate = builder.build();
                        this.ledgerUrl = ledgerUrl;
                    }

                    String entry(long id) {
                        return restTemplate.getForObject(ledgerUrl + "/entries/" + id, String.class);
                    }
                }
                """);
        writeSource(orders, "com/example/orders/ArchiveClient.java", """
                package com.example.orders;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.boot.restclient.RestTemplateBuilder;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestTemplate;

                @Component
                class ArchiveClient {
                    private final RestTemplate restTemplate;
                    private final String archiveUrl;

                    ArchiveClient(RestTemplateBuilder builder, @Value("${archive.url:http://archive-service}") String archiveUrl) {
                        this.restTemplate = builder.build();
                        this.archiveUrl = archiveUrl;
                    }

                    String archived(long id) {
                        return restTemplate.getForObject(archiveUrl + "/entries/" + id, String.class);
                    }
                }
                """);
        writeSource(orders, "com/example/orders/ReceiptClient.java", """
                package com.example.orders;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                class ReceiptClient {
                    private final RestClient restClient;

                    ReceiptClient(RestClient.Builder builder) {
                        this.restClient = builder.build();
                    }

                    String receipt(long id) {
                        return restClient.get().uri("/receipts/{id}", id).retrieve().body(String.class);
                    }
                }
                """);
        writeSource(orders, "com/example/orders/InvoiceApi.java", """
                package com.example.orders;

                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;

                @FeignClient(name = "invoice-api")
                interface InvoiceApi {
                    @PostMapping("/invoices")
                    void create(@RequestBody String orderId);
                }
                """);
        // #137: clients named after the client, not a service: one without a url (the path decides), one whose url
        // the configuration sets (the host decides)
        writeSource(orders, "com/example/orders/ShipmentStatusApi.java", """
                package com.example.orders;

                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;

                @FeignClient(name = "shipmentStatusClient")
                interface ShipmentStatusApi {
                    @GetMapping("/shipments/{id}")
                    String status(@PathVariable String id);
                }
                """);
        writeSource(orders, "com/example/orders/LedgerApi.java", """
                package com.example.orders;

                import org.springframework.cloud.openfeign.FeignClient;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;

                @FeignClient(name = "ledgerClient")
                interface LedgerApi {
                    @GetMapping("/entries/{entryId}")
                    String entry(@PathVariable long entryId);
                }
                """);
        writeSource(orders, "com/example/orders/OrderDispatch.java", """
                package com.example.orders;

                import io.micrometer.core.instrument.MeterRegistry;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.kafka.core.KafkaTemplate;
                import org.springframework.stereotype.Service;

                @Service
                class OrderDispatch {
                    private static final Logger log = LoggerFactory.getLogger(OrderDispatch.class);
                    private final KafkaTemplate<String, String> kafkaTemplate;
                    private final MeterRegistry registry;
                    private final String placedTopic;

                    OrderDispatch(KafkaTemplate<String, String> kafkaTemplate, MeterRegistry registry,
                                  @Value("${app.topics.placed}") String placedTopic) {
                        this.kafkaTemplate = kafkaTemplate;
                        this.registry = registry;
                        this.placedTopic = placedTopic;
                    }

                    void place(String orderId) {
                        kafkaTemplate.send(placedTopic, orderId);
                    }

                    void ship(String orderId) {
                        log.info("Order shipped [orderId={}]", orderId);
                        registry.counter("orders.shipped").increment();
                    }

                    void invoice(String orderId) {
                        log.info("Invoice sent [orderId={}]", orderId);
                        registry.counter("invoices.sent").increment();
                    }
                }
                """);
        // #369: the topic reaches send(…) as a parameter: a switch over a properties record, and an accessor in a lambda
        writeSource(orders, "com/example/orders/OrderEventPublisher.java", """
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
                """);
        writeSource(orders, "com/example/orders/OrderCancellation.java", """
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
                """);
        Files.createDirectories(orders.resolve("src/main/resources"));
        Files.writeString(orders.resolve("src/main/resources/application.yml"), """
                spring:
                  application:
                    name: orders
                  kafka:
                    template:
                      observation-enabled: true
                  cloud:
                    openfeign:
                      client:
                        config:
                          ledgerClient:
                            url: ${ledger.feign-url:http://ledger:8080}
                app:
                  topics:
                    placed: orders.placed
                orders:
                  events:
                    shipped: ${ORDERS_SHIPPED_TOPIC:orders.shipped}
                    returned: orders.returned
                    cancelled: orders.cancelled
                """);
        // ledger.url only in profile files: the local one is left out, the Kubernetes one names ledger (#128)
        Files.writeString(orders.resolve("src/main/resources/application-local.yml"), """
                ledger:
                  url: http://localhost:8083
                """);
        Files.writeString(orders.resolve("src/main/resources/application-k8s.yml"), """
                ledger:
                  url: http://ledger.finance.svc.cluster.local:8080
                """);
        writeSource(shipping, "com/example/shipping/ShipmentController.java", """
                package com.example.shipping;

                import io.micrometer.core.instrument.Counter;
                import io.micrometer.core.instrument.MeterRegistry;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                @RequestMapping("/shipments")
                class ShipmentController {
                    private static final Logger log = LoggerFactory.getLogger(ShipmentController.class);
                    private final Counter completed;

                    ShipmentController(MeterRegistry registry) {
                        this.completed = Counter.builder("shipment.completed").register(registry);
                    }

                    @GetMapping("/{id}")
                    String status(@PathVariable long id) {
                        log.info("Shipment status read [shipmentId={}]", id);
                        return "sent";
                    }

                    void delivered(String orderId) {
                        log.info("Order shipped [orderId={}]", orderId);
                        completed.increment();
                    }
                }
                """);
        writeSource(shipping, "com/example/shipping/OrderPlacedListener.java", """
                package com.example.shipping;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.kafka.annotation.KafkaListener;
                import org.springframework.stereotype.Component;

                @Component
                class OrderPlacedListener {
                    private static final Logger log = LoggerFactory.getLogger(OrderPlacedListener.class);

                    @KafkaListener(topics = "${shipping.topics.placed}")
                    void onPlaced(String orderId) {
                        log.info("Shipment planned [orderId={}]", orderId);
                    }
                }
                """);
        Files.createDirectories(shipping.resolve("src/main/resources"));
        // #374: a producer per stream, built by the service itself: an abstract producer sends to resolveTopic(event),
        // a subclass's constructor sets the topic from a nested properties record, a @Bean puts the brokers
        writeSource(shipping, "com/example/shipping/StreamProperties.java", """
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
                """);
        writeSource(shipping, "com/example/shipping/StreamBeans.java", """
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
                """);
        writeSource(shipping, "com/example/shipping/AbstractEventProducer.java", """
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
                """);
        writeSource(shipping, "com/example/shipping/DispatchEventProducer.java", """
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
                """);
        Files.writeString(shipping.resolve("src/main/resources/application.yml"), """
                spring:
                  application:
                    name: shipping
                  kafka:
                    listener:
                      observation-enabled: true
                shipping:
                  topics:
                    placed: orders.placed
                streams:
                  dispatch:
                    topics:
                      mainInbound: ${DISPATCH_TOPIC:shipments.dispatched}
                    producer:
                      bootstrapServers: ${DISPATCH_BROKERS:kafka.example.net:9092}
                """);
        writeSource(billing, "com/example/billing/InvoiceController.java", """
                package com.example.billing;

                import io.micrometer.core.instrument.MeterRegistry;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class InvoiceController {
                    private static final Logger log = LoggerFactory.getLogger(InvoiceController.class);
                    private final MeterRegistry registry;

                    InvoiceController(MeterRegistry registry) {
                        this.registry = registry;
                    }

                    @PostMapping("/invoices")
                    void create(@RequestBody String orderId) {
                        log.info("Invoice sent [orderId={}]", orderId);
                        registry.counter("invoices.sent").increment();
                    }
                }
                """);
        writeSource(billing, "com/example/billing/OrderPlacedAudit.java", """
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
                """);
        writeSource(billing, "com/example/billing/ReceiptController.java", """
                package com.example.billing;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class ReceiptController {
                    @GetMapping("/receipts/{receiptId}")
                    String receipt(@PathVariable long receiptId) {
                        return "receipt";
                    }
                }
                """);
        writeSource(invoicing, "com/example/invoicing/InvoiceController.java", """
                package com.example.invoicing;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class InvoiceController {
                    @PostMapping("/invoices")
                    void create(@RequestBody String orderId) {
                    }

                    @GetMapping("/receipts/{id}")
                    String receipt(@PathVariable long id) {
                        return "receipt";
                    }
                }
                """);
        Files.createDirectories(invoicing.resolve("src/main/resources"));
        Files.writeString(invoicing.resolve("src/main/resources/application.yml"), """
                spring:
                  application:
                    name: invoice-api
                """);
        writeSource(ledger, "com/example/ledger/EntryController.java", """
                package com.example.ledger;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class EntryController {
                    @GetMapping("/entries/{entryId}")
                    String entry(@PathVariable long entryId) {
                        return "entry";
                    }
                }
                """);
        Path report = tmp.resolve("report");
        String out = run(tmp, "fleet", "--out", report.toString(), "--classpath-file", CLASSPATH,
                orders.toString(), shipping.toString(), billing.toString(), ledger.toString(), invoicing.toString());
        assertThat(out).as("the untraced client: the caller's side, with its order")
                .contains("orders -> billing  POST /invoices", "breaks at the caller (orders): RestClient in a field initializer")
                .as("the unobserved listener: the callee's side")
                .contains("orders -> billing  topic orders.placed", "breaks at the callee (billing)", "(KAFKA_OBSERVATION_DISABLED) in billing")
                .as("traced client to an observed endpoint, observed template to an observed listener: no finding")
                .contains("orders -> shipping  GET /shipments/{id}", "orders -> shipping  topic orders.placed")
                .doesNotContain("breaks at the callee (shipping)")
                .as("#128: the host decides between services with the same path: a literal base URL")
                .contains("confirmed: host billing (invoicing has this path too)")
                .as("the client's baseUrl from a @Value constructor parameter's default")
                .containsPattern("orders -> shipping  GET /shipments/\\{id}  \\(.*\\)  confirmed: host shipping\\n")
                .as("a base URL only in profile files (the local one left out): a Kubernetes service name")
                .containsPattern("orders -> ledger  GET /entries/\\{\\?}  \\(.*\\)  confirmed: host ledger.finance.svc.cluster.local\\n")
                .as("OpenFeign's name: invoicing's spring.application.name")
                .contains("confirmed: host invoice-api (spring.application.name of invoicing) (billing has this path too)")
                .as("#137: an OpenFeign client named after the client, without a url: the path decides")
                .containsPattern("call   src/main/java/com/example/orders/ShipmentStatusApi.java:\\d+  OpenFeign, ShipmentStatusApi.status\\n"
                        + "(?:.*\\n){1,4}?    path only: client name shipmentstatusclient names no service\\n")
                .doesNotContain("orders -> lb://", "different host: shipmentstatusclient")
                .as("#137: the client's url from spring.cloud.openfeign.client.config.<name>.url: the host decides")
                .containsPattern("call   src/main/java/com/example/orders/LedgerApi.java:\\d+  OpenFeign, LedgerApi.entry\\n"
                        + "(?:.*\\n){1,4}?    confirmed: host ledger\\n")
                .as("no base URL, two services with the path: one row with both candidates")
                .containsPattern("orders -> billing or invoicing  GET /receipts/\\{id}  \\(.*\\)  ambiguous: billing or invoicing have this path")
                .doesNotContain("orders -> billing  GET /receipts", "orders -> invoicing  GET /receipts")
                .as("a host that names no service of the fleet: not a link, listed apart")
                .contains("Same path, other host: 1 call", "orders -> http://archive-service  GET /entries/{?}",
                        "different host: archive-service names no service of the fleet; ledger has this path")
                .doesNotContain("orders -> ledger  GET /entries/{?}  (src/main/java/com/example/orders/ArchiveClient")
                .as("one outcome under two names: reported with both places")
                .contains("\"Order shipped\" counted as orders.shipped (orders), shipment.completed (shipping)")
                .as("the same name in two services is no candidate").doesNotContain("invoices.sent (");
        String html = Files.readString(report.resolve("fleet.html"));
        assertThat(html).contains("<h2>Trace across services</h2>", "breaks at billing", "<h2>One outcome, several metric names</h2>",
                "<code>shipment.completed</code> shipping")
                .as("#128: the match in words, the candidates of an ambiguous call, the other-host list")
                .contains("confirmed: host billing", "ambiguous: billing or invoicing have this path", "<b>invoicing</b>? <code>GET /receipts/{id}</code>",
                        "<h2>Same path, other host</h2>", "different host: archive-service names no service of the fleet")
                .as("#140: the links as a diagram, one arrow per pair, red where the trace breaks")
                .contains("<h2>Connections</h2>", "<svg class=graph",
                        "<path class='edge confirmed broken' data-from='orders' data-to='billing'",
                        "<path class='edge confirmed broken' data-from='orders' data-to='invoicing'",
                        "orders → shipping: the trace breaks on 1 of 3 calls",
                        "data-from='orders' data-to='shipping'", "data-from='orders' data-to='ledger'")
                .as("a call to another host is no link").doesNotContain("data-to='archive");
        Path json;
        try (Stream<Path> s = Files.list(report)) {
            json = s.filter(p -> p.getFileName().toString().matches("fleet-.*\\.json")).findFirst().orElseThrow();
        }
        var mapper = dev.logast.orders.OrderJson.MAPPER;
        String links = mapper.writerWithDefaultPrettyPrinter().writeValueAsString(mapper.readTree(json.toFile()).get("links")) + "\n";

        Map<String, String> snapshot = new TreeMap<>();
        files(tmp).forEach((k, v) -> {
            if (!k.contains("/.logast/") && !k.startsWith("report/")) {
                snapshot.put(k, v);
            }
        });
        // the per-service score lines move with every rule change: not this scenario's subject (#110)
        snapshot.put("COMMANDS.txt", "=== logast fleet --out <tmp>/report orders shipping billing ledger invoicing\n"
                + out.replace(tmp.toString(), "<tmp>").replace("<app>", "<tmp>").replaceAll("(?m)^\\S+\\s+score .*\\R", ""));
        snapshot.put("fleet-links.json", links);
        golden(EXPECTED.resolveSibling("expected-fleet-links"), snapshot);
    }

    /**
     * #124: a named fleet in a temp home (never the real one). checkout and payments join payments-fleet: their
     * logast.yaml gets {@code fleet: payments-fleet} and (#133) {@code extends: [fleet:payments-fleet]} with the
     * resolved path as a comment. Each scan leaves a snapshot in the fleet folder, and
     * {@code logast fleet payments-fleet} compares them without rescanning: checkout's RestClient.create() drops the
     * trace to payments' POST /payments, and paymentId (checkout) / payment_id (payments) is a vocabulary conflict.
     * Deciding it in the fleet's worksheet regenerates company.yaml, and payments' next scan uses it through the
     * fleet's name (MDC_KEY_ALIAS on payment_id), with nothing added to its logast.yaml. #133: company.yaml is layered
     * once with both lines; the overview lists what `fleet tidy` would remove, tidy removes it per member (refusing
     * an uncommitted logast.yaml), and join tidies too (an own override stays unless --follow-company).
     */
    @Test
    void servicesJoinANamedFleetAndItsOverviewComparesTheirSnapshots() throws IOException {
        Path home = tmp.resolve("home");
        Path checkout = tmp.resolve("checkout");
        Path payments = tmp.resolve("payments");
        writeSource(checkout, "com/example/checkout/Payment.java", """
                package com.example.checkout;

                public record Payment(Long id, String currency) {
                }
                """);
        writeSource(checkout, "com/example/checkout/PaymentClient.java", """
                package com.example.checkout;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                class PaymentClient {
                    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);
                    private final RestClient restClient = RestClient.create();

                    void pay(Payment payment) {
                        MDC.put("paymentId", String.valueOf(payment.id()));
                        restClient.post().uri("http://payments/payments").body(payment).retrieve().toBodilessEntity();
                        log.info("Payment requested");
                        MDC.remove("paymentId");
                    }
                }
                """);
        writeSource(payments, "com/example/payments/Payment.java", """
                package com.example.payments;

                public record Payment(Long id, String currency) {
                }
                """);
        writeSource(payments, "com/example/payments/PaymentController.java", """
                package com.example.payments;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class PaymentController {
                    private static final Logger log = LoggerFactory.getLogger(PaymentController.class);

                    @PostMapping("/payments")
                    void pay(@RequestBody Payment payment) {
                        MDC.put("payment_id", String.valueOf(payment.id()));
                        log.info("Payment booked");
                        MDC.remove("payment_id");
                    }
                }
                """);
        System.setProperty(dev.logast.policy.FleetHome.HOME_PROPERTY, home.toString());
        try {
            String created = run(tmp, "fleet", "create", "payments-fleet");
            Path fleet = home.resolve(".local/share/logast/fleets/payments-fleet");
            String shown = "<app>/home/.local/share/logast/fleets/payments-fleet";   // run() shows tmp as <app>
            assertThat(created).as("the default folder under the (temp) home").contains("fleet payments-fleet: " + shown);
            // #129: the fleet's company.yaml comes with it: the settings a company decides, all commented out
            Path company = fleet.resolve("company.yaml");
            String initial = Files.readString(company);
            assertThat(initial).contains("# packs: [logging, tracing, metrics, resilience, errors, audit]   # the rule packs",
                            "# logging:\n#   structuredFormat: logstash   # the JSON", "#   keyStyle: camel   # how MDC keys",
                            "# support:\n#   mode: vendor   #", "#   repository: ", "# >>> logast suggestions", "# >>> logast: generated")
                    .as("nothing decided yet").doesNotContainPattern("(?m)^(packs|logging|support):");
            String joinedYaml = "fleet: payments-fleet\nextends:\n  - fleet:payments-fleet    # = " + company + " on this machine\n";
            for (Path svc : List.of(checkout, payments)) {
                assertThat(run(svc, "fleet", "join", "payments-fleet", svc.toString())).contains(" joined fleet payments-fleet",
                        "(extends the fleet's company.yaml)");
                // #133: the inheritance shows under extends:, by the fleet's name; the machine path only as a comment
                assertThat(Files.readString(svc.resolve("logast.yaml"))).as("the fleet's name, in extends: too")
                        .isEqualTo(joinedYaml);
            }
            assertThat(run(checkout, "fleet", "join", "payments-fleet", checkout.toString())).contains(" joined fleet payments-fleet");
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).as("a second join adds nothing").isEqualTo(joinedYaml);
            assertThat(run(tmp, "fleet", "list")).contains("payments-fleet  " + shown + "  2 members: checkout, payments");
            String before = run(tmp, "fleet", "payments-fleet");
            assertThat(before).contains("no snapshot yet: run `logast scan` in");

            for (Path svc : List.of(checkout, payments)) {
                run(svc, "scan", svc.toString(), "--classpath-file", CLASSPATH);
                assertThat(fleet.resolve("services/" + svc.getFileName() + ".json")).as("the scan's snapshot").exists();
            }
            // #141: the members' scans wrote the fleet's page, both members on it, without any fleet command
            Path page = fleet.resolve("report/fleet.html");
            String byScans = Files.readString(page);
            assertThat(byScans).contains("<tr class=svc data-name='checkout'", "<tr class=svc data-name='payments'",
                            "data-from='checkout' data-to='payments'")
                    .as("#142: a rule id in words, its finding and fix as data for the tooltip")
                    .contains("<span class=rule data-rule='HTTP_CLIENT_UNTRACED'><code>HTTP_CLIENT_UNTRACED</code> <span class=lbl>",
                            "\"HTTP_CLIENT_UNTRACED\":{\"rule\":\"HTTP_CLIENT_UNTRACED\",\"label\":")
                    .as("#143: tables scroll, #144: the drawer and its data")
                    .contains("<div class='wrap scroll'>", "<aside id=drawer", "<script type=application/json id=fleet-data>",
                            "\"links\":[{\"caller\":\"checkout\",\"callees\":[\"payments\"]");
            try (Stream<Path> history = Files.list(fleet.resolve("report"))) {
                assertThat(history.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".json")))
                        .as("one history file per day, however many scans").hasSize(1);
            }
            assertThat(run(payments, "policy", payments.toString())).as("nothing decided yet: no company.yaml term")
                    .doesNotContain("payment_id");
            // #129: the snapshots record each member's settings; company.yaml suggests what they agree on, commented
            String suggested = Files.readString(company);
            assertThat(suggested).as("counted over both members")
                    .contains("\n# packs: [logging, tracing, metrics, resilience, errors, audit]   # 2 of 2 members use it: "
                                    + "uncomment to make it the company's\n",
                            "\n#   structuredFormat: logstash   # 2 of 2 members use it", "\n#   keyStyle: camel   # 2 of 2 members use it",
                            "\n#   mode: vendor   # 2 of 2 members use it")
                    .as("comments only: no setting decided for the members").doesNotContainPattern("(?m)^(packs|logging|support):")
                    .as("the rest of the file as created").startsWith(initial.substring(0, initial.indexOf("# >>> logast suggestions")));
            String overview = run(tmp, "fleet", "payments-fleet");
            assertThat(overview).as("both members from their snapshots").containsPattern("checkout\\s+joined\\s+score ")
                    .containsPattern("payments\\s+joined\\s+score ").contains("snapshot just now").doesNotContain("no snapshot")
                    .as("the trace break between them")
                    .contains("checkout -> payments  POST /payments", "breaks at the caller (checkout)")
                    .as("#128: the host names the member").contains("confirmed: host payments\n")
                    .as("the vocabulary conflict").contains("Vocabulary: 1 conflict", "paymentId ~ payment_id: same type Long")
                    .as("#129").contains("4 settings all members agree on aren't company policy yet → " + shown + "/company.yaml");
            assertThat(overview).as("#149: what to do next, each with its command or file")
                    .contains("━━ next ━", "\n  1. Make 4 settings every member uses company policy (packs: [",
                            "): uncomment them in `" + shown + "/company.yaml`",
                            "Decide 1 vocabulary conflict: `logast fleet payments-fleet --vocabulary` writes the worksheet",
                            "Close 1 trace break between services: `logast apply .` in checkout",
                            "`logast apply .` in checkout (3), payments (1), lowest score first");
            assertThat(Files.readString(fleet.resolve("report/fleet.html"))).as("#149: the same on top of the page")
                    .contains("<div class=next><b>Next steps</b><ol>", "<li>Close 1 trace break between services: <code>logast apply .</code> in checkout");
            String json = run(tmp, "fleet", "payments-fleet", "--json");
            assertThat(dev.logast.orders.OrderJson.MAPPER.readTree(json).path("services")).hasSize(2);

            // the fleet's worksheet: decided once, company.yaml follows, every member takes it by the fleet's name
            run(tmp, "fleet", "payments-fleet", "--vocabulary");
            Path worksheet = fleet.resolve("vocabulary-worksheet.yaml");
            // #139: the worksheet names the fleet's own command and has its schema; deciding = uncommenting a line, and
            // the plain overview publishes it (no --vocabulary, no --central)
            String sheet = Files.readString(worksheet);
            assertThat(sheet).startsWith("# $schema: schemas/vocabulary-worksheet.schema.json\n").contains("#     `logast fleet payments-fleet`\n")
                    .doesNotContain("--central");
            assertThat(fleet.resolve("schemas/vocabulary-worksheet.schema.json")).isRegularFile();
            String termLine = sheet.lines().filter(l -> l.startsWith("    # term: payment ")).findFirst().orElseThrow();
            Files.writeString(worksheet, sheet.replaceFirst(java.util.regex.Pattern.quote(termLine), "    term: payment")
                    .replace("  payment_id:\n", "  payment_id:\n    same_as: paymentId\n"));
            String decided = run(tmp, "fleet", "payments-fleet");
            assertThat(decided).contains("Vocabulary: 0 conflicts", "(1 term, generated; every member extends it)");
            assertThat(Files.readString(fleet.resolve("company.yaml"))).contains("key: paymentId", "aliases: [payment_id]");
            // (the scan's own finding cannot tell: keyStyle camel renames payment_id to paymentId anyway)
            assertThat(run(payments, "policy", payments.toString())).as("company.yaml reached by the fleet's name")
                    .containsPattern("payment:\\s+mdc:\\s+key: \"paymentId\"\\s+aliases:\\s+- \"payment_id\"");
            STDERR.setLength(0);
            run(payments, "scan", payments.toString(), "--classpath-file", CLASSPATH);
            assertThat(STDERR.toString()).doesNotContain("is not known on this machine", "no snapshot written");
            assertThat(run(tmp, "fleet", "payments-fleet")).as("the new snapshot: nothing left to decide").contains("Vocabulary: 0 conflicts");
            assertThat(Files.readString(payments.resolve("logast.yaml"))).as("the scan left the file as join wrote it").isEqualTo(joinedYaml);
            // #133: the comment follows where the fleet resolves on this machine; scan refreshes only that comment
            Files.writeString(payments.resolve("logast.yaml"), joinedYaml.replace(company.toString(), "/elsewhere/company.yaml"));
            run(payments, "scan", payments.toString(), "--classpath-file", CLASSPATH);
            assertThat(Files.readString(payments.resolve("logast.yaml"))).as("the comment refreshed").isEqualTo(joinedYaml);
            assertThat(run(tmp, "fleet", "payments-fleet", "--html")).contains("report: file://" + shown + "/report/fleet.html");

            // apply reports too: the snapshot is the code after the changes
            var mapper = dev.logast.orders.OrderJson.MAPPER;
            Path checkoutSnapshot = fleet.resolve("services/checkout.json");
            double scoreBefore = mapper.readTree(checkoutSnapshot.toFile()).path("report").path("score").asDouble();
            // a fleet's company.yaml can carry policy besides the vocabulary: the key style, uncommented by hand (#129)
            String handLines = "\nlogging:\n#   structuredFormat: logstash   # the JSON";
            Files.writeString(company, Files.readString(company).replaceFirst("\n# logging:\n#   structuredFormat: logstash   # the JSON",
                    handLines).replaceFirst("\n#   keyStyle: camel   # how MDC keys", "\n  keyStyle: camel   # how MDC keys"));
            // the member's effective policy has it: an own setting overrides the company's value
            Files.writeString(payments.resolve("logast.yaml"), "fleet: payments-fleet\nlogging:\n  keyStyle: snake\n");
            assertThat(run(payments, "explain", "policy", payments.toString()))
                    .as("the company's value under the member's own").contains("logast.yaml overrides logging.keyStyle (was \\\"camel\\\" from company.yaml)");
            // #133: with `fleet:` and `extends: [fleet:…]` both, company.yaml is one layer: its override shows once
            String companyNow = Files.readString(company);
            Files.writeString(company, "reporting:\n  override: true\n  sourceComments: false\n" + companyNow);
            Files.writeString(payments.resolve("logast.yaml"), joinedYaml + "logging:\n  keyStyle: snake\n");
            assertThat(run(payments, "explain", "policy", payments.toString())).as("company.yaml layered once")
                    .containsOnlyOnce("company.yaml overrides reporting")
                    .containsOnlyOnce("logast.yaml overrides logging.keyStyle (was \\\"camel\\\" from company.yaml)");
            Files.writeString(company, companyNow);
            // a logast.yaml from before #133 (only `fleet:`) still extends company.yaml
            Files.writeString(payments.resolve("logast.yaml"), "fleet: payments-fleet\n");
            STDERR.setLength(0);
            String applied = run(checkout, "apply", checkout.toString(), "--classpath-file", CLASSPATH);
            assertThat(mapper.readTree(checkoutSnapshot.toFile()).path("report").path("score").asDouble())
                    .as("apply's snapshot\n" + STDERR).isGreaterThan(scoreBefore);
            // only `fleet:` is not set up yet: apply writes the starter choices as the service's own layer, under the fleet
            String ownPolicy = Files.readString(checkout.resolve("logast.yaml"));
            assertThat(applied).contains("Set up: logast.yaml written (");
            assertThat(ownPolicy).as("the fleet line kept").containsOnlyOnce("\nfleet: payments-fleet\n")
                    .as("the starter choices").contains("packs: [logging, tracing, metrics, resilience, errors, audit]",
                            "\n  rewriteExistingMessages: true\n", "\n  structuredFormat: logstash\n")
                    .as("what company.yaml decides stays its decision")
                    .contains("\n  # keyStyle: camel   # decided by fleet payments-fleet's company.yaml\n")
                    .doesNotContainPattern("(?m)^  keyStyle:");
            run(checkout, "apply", checkout.toString(), "--classpath-file", CLASSPATH);
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).as("set up once").isEqualTo(ownPolicy);
            // #129: apply's snapshot refreshed the suggestions: the hand-written lines stay, the key style is no suggestion
            String refreshed = Files.readString(company);
            assertThat(refreshed).contains(handLines, "\n  keyStyle: camel   # how MDC keys")
                    .contains("\n#   structuredFormat: logstash   # 2 of 2 members use it")
                    .doesNotContain("keyStyle: camel   # 2 of 2")
                    .as("the uncommented logging: is not offered twice")
                    .contains("# logging:   # set above already: put the line you want under that logging: instead");
            assertThat(run(tmp, "fleet", "payments-fleet")).contains("3 settings all members agree on aren't company policy yet");
            run(tmp, "fleet", "payments-fleet", "--vocabulary");
            assertThat(Files.readString(company)).as("regenerating the vocabulary keeps the fleet's own policy and the suggestions")
                    .contains(handLines, "\n  keyStyle: camel   # how MDC keys", "\n#   structuredFormat: logstash   # 2 of 2 members use it")
                    .contains("key: paymentId", "# <<< logast: end of the generated part");

            // #133: what a tidy would remove shows in the overview; `fleet tidy` removes it, member by member
            assertThat(ownPolicy).as("apply's setup keeps the fleet entry in extends:")
                    .contains("\nextends:\n  - fleet:payments-fleet    # = " + company + " on this machine\n");
            Files.writeString(checkout.resolve("logast.yaml"), ownPolicy.replace(
                    "  # keyStyle: camel   # decided by fleet payments-fleet's company.yaml\n", "  keyStyle: camel   # as the company\n"));
            String paymentsOwn = joinedYaml + "# payments' own choices\nlogging:\n  keyStyle: snake   # ours\n";
            Files.writeString(payments.resolve("logast.yaml"), paymentsOwn);
            for (Path repo : List.of(checkout, payments)) {
                git(repo, "init", "--quiet");
                git(repo, "add", "logast.yaml");
                git(repo, "commit", "--quiet", "-m", "before");
            }
            String checkoutOwn = Files.readString(checkout.resolve("logast.yaml"));
            String withTidy = run(tmp, "fleet", "payments-fleet", "--refresh", "--classpath-file", CLASSPATH);
            assertThat(withTidy).contains("Own settings next to company.yaml:\n",
                    "  checkout: 1 setting company.yaml already sets (logging.keyStyle) → `logast fleet tidy payments-fleet`\n",
                    "  payments: 1 own override (logging.keyStyle: snake) → `logast fleet tidy payments-fleet`\n");
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).as("--refresh is read-only on the repos").isEqualTo(checkoutOwn);
            assertThat(Files.readString(payments.resolve("logast.yaml"))).isEqualTo(paymentsOwn);
            Files.writeString(payments.resolve("logast.yaml"), paymentsOwn + "# not committed yet\n");
            STDERR.setLength(0);
            assertThat(run(tmp, "fleet", "tidy", "payments-fleet", "--service", "checkout")).as("--service: only that member")
                    .contains("checkout:\n  checkout: removed logging.keyStyle: camel (company.yaml sets the same)\n")
                    .doesNotContain("payments");
            assertThat(STDERR.toString()).as("payments is not looked at").doesNotContain("payments");
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).as("that line only")
                    .isEqualTo(checkoutOwn.replace("  keyStyle: camel   # as the company\n", ""));
            git(checkout, "commit", "--quiet", "-am", "tidied");
            STDERR.setLength(0);
            String tidyAll = run(tmp, "fleet", "tidy", "payments-fleet", "--follow-company");
            assertThat(tidyAll).contains("checkout: nothing to tidy")
                    .as("logast.yaml is logast's own file: its uncommitted changes don't block the tidy, they are named")
                    .contains("payments:\n  payments: removed logging.keyStyle: snake (company: camel)\n",
                            "  (logast.yaml had uncommitted changes already: `git diff logast.yaml` shows them together with the tidy)");
            assertThat(LAST_EXIT).isZero();
            assertThat(STDERR.toString()).doesNotContain("commit them first");
            assertThat(Files.readString(payments.resolve("logast.yaml"))).as("the emptied logging: goes, the comments stay")
                    .isEqualTo(joinedYaml + "# payments' own choices\n# not committed yet\n");
            Files.writeString(checkout.resolve("logast.yaml"), ownPolicy);

            assertThat(run(checkout, "fleet", "leave", checkout.toString())).contains("checkout left fleet payments-fleet");
            String left = Files.readString(checkout.resolve("logast.yaml"));
            assertThat(left).doesNotContain("fleet: payments-fleet", "belongs to", "decided by fleet", "fleet:payments-fleet")
                    .doesNotContainPattern("(?m)^extends:").contains("\n  # keyStyle: camel\n");
            assertThat(fleet.resolve("services/checkout.json")).doesNotExist();
            // #133: join tidies against company.yaml: an own override stays and is listed, --follow-company drops it
            Files.writeString(checkout.resolve("logast.yaml"), left.replace("\n  # keyStyle: camel\n", "\n  keyStyle: snake\n"));
            assertThat(run(checkout, "fleet", "join", "payments-fleet", checkout.toString())).contains("  checkout keeps its own "
                    + "logging.keyStyle: snake (company: camel); `logast fleet join payments-fleet --follow-company` drops it");
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).contains("\n  keyStyle: snake\n");
            assertThat(run(checkout, "fleet", "join", "payments-fleet", checkout.toString(), "--follow-company"))
                    .contains("  checkout: removed logging.keyStyle: snake (company: camel)");
            assertThat(Files.readString(checkout.resolve("logast.yaml"))).doesNotContain("keyStyle: snake")
                    .containsOnlyOnce("  - fleet:payments-fleet    # = ");
        } finally {
            System.clearProperty(dev.logast.policy.FleetHome.HOME_PROPERTY);
        }
    }

    /**
     * #147: a fleet kept in its own git repo. {@code fleet init} scaffolds it (repos.yaml, README, workflow, .gitignore);
     * repos.yaml lists two service repos by URL (file:// here, https or ssh in real life); {@code fleet <path> --refresh}
     * clones them shallow into .cache/repos, scans them read-only and writes the page with their link; a new commit in a
     * member is picked up by the next refresh. What logast generates stays out of the fleet repo's git status.
     */
    @Test
    void aFleetRepoListsItsMembersByUrlAndRefreshesFromTheirNewestCommits() throws IOException {
        Path home = tmp.resolve("home");
        Path orders = tmp.resolve("remote/orders");
        Path stock = tmp.resolve("remote/stock");
        writeSource(stock, "com/example/stock/StockController.java", """
                package com.example.stock;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class StockController {
                    private static final Logger log = LoggerFactory.getLogger(StockController.class);

                    @PostMapping("/reservations/{id}")
                    void reserve(@PathVariable Long id) {
                        log.info("Stock reserved");
                    }
                }
                """);
        writeSource(orders, "com/example/orders/StockClient.java", """
                package com.example.orders;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                class StockClient {
                    private final RestClient restClient;

                    StockClient(RestClient.Builder builder) {
                        this.restClient = builder.baseUrl("http://stock").build();
                    }

                    void reserve(Long id) {
                        restClient.post().uri("/reservations/{id}", id).retrieve().toBodilessEntity();
                    }
                }
                """);
        // a service has an entry point (a repo without one is a library, which connects to no server)
        writeSource(orders, "com/example/orders/OrdersApplication.java", """
                package com.example.orders;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class OrdersApplication {
                }
                """);
        // #370: the servers orders connects to, for the Connections graph
        Files.createDirectories(orders.resolve("src/main/resources"));
        Files.writeString(orders.resolve("src/main/resources/application.yml"), """
                spring:
                  datasource:
                    url: jdbc:postgresql://${ORDERS_DB_HOST:orders-db.example.net}:5432/orders
                  kafka:
                    bootstrap-servers: kafka-1.example.net:9092,kafka-2.example.net:9092
                """);
        for (Path repo : List.of(orders, stock)) {
            Path gradlew = repo.resolve("gradlew");
            Files.writeString(gradlew, "#!/bin/sh\nout=.logast\nfor a in \"$@\"; do case \"$a\" in -Plogast.outputDir=*) "
                    + "out=\"${a#-Plogast.outputDir=}\";; esac; done\nmkdir -p \"$out\"\ncp '" + CLASSPATH + "' \"$out/classpath-root.txt\"\n");
            assertThat(gradlew.toFile().setExecutable(true)).isTrue();
            git(repo, "init", "--quiet");
            git(repo, "add", "-A");
            git(repo, "commit", "--quiet", "-m", "first");
        }
        Path fleetRepo = tmp.resolve("my-company-logast");
        Files.createDirectories(fleetRepo);
        git(fleetRepo, "init", "--quiet");
        System.setProperty(dev.logast.policy.FleetHome.HOME_PROPERTY, home.toString());
        try {
            String init = run(fleetRepo, "fleet", "init", "acme", "--dir", fleetRepo.toString());
            assertThat(init).as(init + STDERR).contains("fleet acme: ", "repos.yaml     the members by repo URL",
                    "workflow       .github/workflows/logast-fleet.yml: refreshes the report on push; Pages stays off");
            assertThat(Files.readString(fleetRepo.resolve("README.md"))).contains("# acme: the logast fleet",
                    "logast fleet create acme --dir ~/logast-fleets/acme", "logast fleet join acme",
                    "Check who can see it first", "LOGAST_REPOS_TOKEN");
            assertThat(Files.readString(fleetRepo.resolve(".github/workflows/logast-fleet.yml")))
                    .containsPattern("LOGAST_REF: \\S+").contains("logast fleet . --refresh --kb --no-builds --classpath-file .cache/classpath.txt", "$GITHUB_STEP_SUMMARY",
                            "gradle --quiet -p classpath writeClasspath", "secrets.LOGAST_REPOS_TOKEN",
                            "  pages:\n    # only when the repository variable LOGAST_PAGES is 'true'", "if: vars.LOGAST_PAGES == 'true'");
            assertThat(run(fleetRepo, "fleet", "init", "acme", "--dir", fleetRepo.toString())).as("a second init keeps the files")
                    .contains("README.md      (kept: it existed)");

            Path repos = fleetRepo.resolve("repos.yaml");
            Files.writeString(repos, Files.readString(repos).replace("repos:\n", "repos:\n  - " + orders.toUri()
                    + "\n  - url: " + stock.toUri() + "\n    name: stock\n"));
            STDERR.setLength(0);
            String survey = run(tmp, "fleet", fleetRepo.toString(), "--refresh", "--no-builds");
            assertThat(survey).as(survey + STDERR).containsPattern("orders\\s+added\\s+score ").containsPattern("stock\\s+added\\s+score ");
            assertThat(STDERR.toString()).as("--no-builds: the members' Gradle never ran").contains("survey quality")
                    .doesNotContain("running Gradle in");
            // as the workflow: the fleet repo's own classpath/build.gradle.kts gives the libraries (here: the test's)
            Files.copy(Path.of(CLASSPATH), fleetRepo.resolve(".cache/classpath.txt"));
            STDERR.setLength(0);
            String first = run(tmp, "fleet", fleetRepo.toString(), "--refresh", "--no-builds", "--classpath-file",
                    fleetRepo.resolve(".cache/classpath.txt").toString());
            assertThat(STDERR.toString()).doesNotContain("running Gradle in");
            // without --kb, the line under each repo says what it holds; counts come with its facts
            assertThat(STDERR.toString()).as(STDERR.toString()).containsPattern("└ Java\\R");
            assertThat(first).as(first + STDERR).containsPattern("orders\\s+added\\s+score ").containsPattern("stock\\s+added\\s+score ")
                    .contains("orders -> stock  POST /reservations/{id}", "confirmed: host stock");
            assertThat(fleetRepo.resolve(".cache/repos/orders/src/main/java/com/example/orders/StockClient.java")).isRegularFile();
            assertThat(git(fleetRepo.resolve(".cache/repos/stock"), "rev-list", "--count", "HEAD").strip()).as("shallow").isEqualTo("1");
            assertThat(Files.readString(fleetRepo.resolve("report/fleet.html"))).contains("data-from='orders' data-to='stock'");
            for (Path repo : List.of(orders, stock)) {
                assertThat(git(repo, "status", "--porcelain", "--untracked-files=all")).as("nothing written into the repo").isEmpty();
            }

            // a new commit in a member: the next refresh scans it
            writeSource(stock, "com/example/stock/StockController.java", Files.readString(
                    stock.resolve("src/main/java/com/example/stock/StockController.java")).replace("/reservations/{id}", "/holds/{id}"));
            git(stock, "commit", "--quiet", "-am", "renamed");
            // as a fresh checkout in CI: members.yaml (this machine's paths) is not committed, repos.yaml makes the fleet
            Files.delete(fleetRepo.resolve("members.yaml"));
            String second = run(tmp, "fleet", fleetRepo.toString(), "--refresh");
            assertThat(second).as(second + STDERR).doesNotContain("orders -> stock  POST /reservations")
;
            assertThat(Files.readString(fleetRepo.resolve("report/fleet.html"))).as("the call no longer reaches stock")
                    .doesNotContain("data-from='orders' data-to='stock'");
            assertThat(git(fleetRepo.resolve(".cache/repos/stock"), "rev-parse", "HEAD")).isEqualTo(git(stock, "rev-parse", "HEAD"));

            assertThat(git(fleetRepo, "status", "--porcelain", "--untracked-files=all").lines().map(l -> l.substring(3)).toList())
                    .as("only what the owner edits and commits; clones, snapshots, report and members.yaml are ignored")
                    .containsExactlyInAnyOrder(".github/workflows/logast-fleet.yml", ".gitignore", "README.md", "company.yaml", "repos.yaml",
                            "classpath/build.gradle.kts", "classpath/settings.gradle.kts", "kb/knowledge.yml", "kb/mappings/README.md",
                            "schemas/logast.schema.json", "schemas/repos.schema.json",   // #321: their schemas, committed with them
                            "schemas/vocabulary-worksheet.schema.json", "kb/schemas/knowledge.schema.json",
                            "kb/schemas/mapping.schema.json");   // #357: every schema a fleet's files use

            // #182: the fleet's knowledge base: every member's facts in kb/<member>/, the fleet's mappings applied
            assertThat(Files.readString(fleetRepo.resolve(".github/workflows/logast-fleet.yml"))).contains("--refresh --kb", "Commit the knowledge base");
            Files.writeString(fleetRepo.resolve("kb/mappings/owners.yaml"), """
                    mappings:
                      - name: owners
                        match: {kind: endpoint}
                        edges:
                          - {from: "team:platform", kind: owns, to: "{_id}"}
                    """);
            String kbRun = run(tmp, "fleet", fleetRepo.toString(), "--kb", "--no-builds", "--classpath-file",
                    fleetRepo.resolve(".cache/classpath.txt").toString());
            assertThat(STDERR.toString()).as(kbRun + STDERR).containsPattern(line("orders", "knowledge base: 1 facts file(s)")).containsPattern(line("stock", "knowledge base: 1 facts file(s)")).contains("mapping owners: ", "logast mcp config --kb");
            // under each repo's line, what it holds, counted from the facts just exported
            assertThat(STDERR.toString()).as(STDERR.toString()).containsPattern("└ Java: \\d+ endpoints?\\b");
            assertThat(Files.readString(fleetRepo.resolve("kb/orders/repo.jsonl"))).contains("call:orders:http POST http://stock/reservations/{id}");
            assertThat(Files.readString(fleetRepo.resolve("kb/stock/repo.jsonl"))).contains("endpoint:stock:POST /holds/{id}");
            assertThat(Files.readString(fleetRepo.resolve("kb/mapped/owners.jsonl"))).contains("\"from\":\"team:platform\",\"kind\":\"owns\",\"to\":\"endpoint:stock:POST /holds/{id}\"");
            dev.logast.kb.KnowledgeBase kb = dev.logast.kb.KnowledgeBase.load(List.of(fleetRepo.resolve("kb")));
            assertThat(kb.problems()).isEmpty();
            assertThat(kb.repos()).contains("orders", "stock", "mapped");
            // #370: the page's Connections graph has the servers orders connects to (no deployment: from its configuration)
            assertThat(Files.readString(fleetRepo.resolve("report/fleet.html"))).contains("<h2>Connections</h2>",
                    "<li data-servers='postgres:orders-db.example.net:5432'",
                    "data-servers='kafka:kafka-1.example.net:9092,kafka-2.example.net:9092|postgres:orders-db.example.net:5432'",
                    "database: orders", "from spring.datasource.url (its configuration)").doesNotContain("<select class=env-pick");
            // #382: --report-only writes the page from what is stored: nothing rescanned, also after a logast upgrade
            Path ordersSnapshot = fleetRepo.resolve("services/orders.json");
            Files.writeString(ordersSnapshot, Files.readString(ordersSnapshot).replaceFirst("\"logast\"\\s*:\\s*\"[^\"]*\"", "\"logast\":\"0.0.1 (older)\""));
            Files.delete(fleetRepo.resolve("report/fleet.html"));
            String reportOnly = run(tmp, "fleet", fleetRepo.toString(), "--report-only");
            assertThat(reportOnly + STDERR).as(reportOnly + STDERR).doesNotContain("rescan");
            assertThat(Files.readString(fleetRepo.resolve("report/fleet.html"))).contains("<h2>Connections</h2>", "<div class=servers>");
            run(tmp, "fleet", fleetRepo.toString(), "--report-only", "--kb");
            assertThat(STDERR.toString()).as("not with --kb").contains("does not go with --refresh or --kb");
            assertThat(git(fleetRepo, "status", "--porcelain", "--untracked-files=all").lines().map(l -> l.substring(3)).toList())
                    .as("kb/ is committed; its classpath cache is not").contains("kb/orders/repo.jsonl", "kb/mapped/owners.jsonl")
                    .noneMatch(f -> f.contains("kb-classpath"));

            // #184: unchanged members are kept; a new commit is exported during the refresh that scans it; --kb-full redoes all
            String cpFile = fleetRepo.resolve(".cache/classpath.txt").toString();
            STDERR.setLength(0);
            run(tmp, "fleet", fleetRepo.toString(), "--kb", "--no-builds", "--classpath-file", cpFile);
            assertThat(STDERR.toString()).containsPattern(line("orders", "knowledge base unchanged since its last export")).containsPattern(line("stock", "knowledge base unchanged since its last export"))
                    .doesNotContain("facts file(s)");
            writeSource(stock, "com/example/stock/StockController.java", Files.readString(
                    stock.resolve("src/main/java/com/example/stock/StockController.java")).replace("/holds/{id}", "/blocks/{id}"));
            git(stock, "commit", "--quiet", "-am", "renamed again");
            STDERR.setLength(0);
            // #226: two repos scanned at a time, each exported with its own analysis
            run(tmp, "fleet", fleetRepo.toString(), "--refresh", "--kb", "--no-builds", "--classpath-file", cpFile, "--threads", "2");
            assertThat(STDERR.toString()).as(STDERR.toString()).contains("2 at a time")
                    .containsPattern(line("orders", "knowledge base unchanged since its last export")).containsPattern(line("stock", "knowledge base: 1 facts file(s)"));
            assertThat(STDERR.toString()).containsPattern(line("stock", "scanned · knowledge base: 1 facts file(s)"));   // exported right after its scan, with that analysis
            assertThat(Files.readString(fleetRepo.resolve("kb/stock/repo.jsonl"))).contains("endpoint:stock:POST /blocks/{id}");
            STDERR.setLength(0);
            run(tmp, "fleet", fleetRepo.toString(), "--kb-full", "--no-builds", "--classpath-file", cpFile);   // #191: --kb and --flyway implied
            assertThat(Files.readString(fleetRepo.resolve("kb/orders/.export.json"))).as("the options of a full export").contains("flyway");
            assertThat(STDERR.toString()).containsPattern(line("orders", "knowledge base: 1 facts file(s)")).containsPattern(line("stock", "knowledge base: 1 facts file(s)"));
            // #187: a new logast build (same version until a release) re-exports, the members' code unchanged
            Path stamp = fleetRepo.resolve("kb/orders/.export.json");
            Files.writeString(stamp, Files.readString(stamp).replaceFirst("\\(([^)]*)\\)", "(an-older-build)"));
            STDERR.setLength(0);
            run(tmp, "fleet", fleetRepo.toString(), "--kb", "--flyway", "--no-builds", "--classpath-file", cpFile);   // the full export's options
            assertThat(STDERR.toString()).containsPattern(line("orders", "knowledge base: 1 facts file(s)")).containsPattern(line("stock", "knowledge base unchanged since its last export"));
            // #187: an export with problems is not recorded as done: the next run exports it again
            Files.createDirectories(stock.resolve(".github/workflows"));
            Files.writeString(stock.resolve(".github/workflows/broken.yml"), "on: [push\njobs: {\n");
            git(stock, "add", ".");
            git(stock, "commit", "--quiet", "-m", "a broken workflow");
            STDERR.setLength(0);
            run(tmp, "fleet", fleetRepo.toString(), "--refresh", "--kb", "--no-builds", "--classpath-file", cpFile);
            assertThat(STDERR.toString()).as(STDERR.toString()).containsPattern(line("stock", "1 problem(s), so it is exported again next run"));
            assertThat(fleetRepo.resolve("kb/stock/.export.json")).doesNotExist();
            STDERR.setLength(0);
            run(tmp, "fleet", fleetRepo.toString(), "--kb", "--no-builds", "--classpath-file", cpFile);
            assertThat(STDERR.toString()).containsPattern(line("orders", "knowledge base unchanged since its last export")).containsPattern(line("stock", "knowledge base: 1 facts file(s)"));
        } finally {
            System.clearProperty(dev.logast.policy.FleetHome.HOME_PROPERTY);
        }
    }

    /**
     * #132: a fleet made from repos that know nothing of it. orders and stock are clean git repos without logast.yaml
     * (stock has its own, setting keyStyle camel); {@code fleet add --scan} registers and scans them with the fleet's
     * company.yaml (keyStyle snake). Their stand-in gradlew writes the classpath where logast asks
     * (-Plogast.outputDir), else into .logast. Every result lands in {@code <fleet>/services/<service>/}; both repos'
     * {@code git status --porcelain} stays empty and neither gets a .logast folder. orders takes the company's snake
     * style (its orderLane is an MDC_KEY_ALIAS finding), stock keeps its own camel. {@code --service} prints the stored
     * findings, the overview marks the members added, {@code fleet remove} takes one out with its results.
     */
    @Test
    void fleetAddScansReposReadOnlyWithTheFleetsCompanyPolicy() throws IOException {
        Path home = tmp.resolve("home");
        Path orders = tmp.resolve("repos/orders");
        Path stock = tmp.resolve("repos/stock");
        for (Path repo : List.of(orders, stock)) {
            String svc = repo.getFileName().toString();
            String type = svc.equals("orders") ? "Order" : "Item";
            writeSource(repo, "com/example/" + svc + "/" + type + "Handler.java", """
                    package com.example.%s;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class %sHandler {
                        private static final Logger log = LoggerFactory.getLogger(%sHandler.class);

                        @PostMapping("/%s/{id}")
                        void handle(@PathVariable Long id) {
                            MDC.put("%sLane", String.valueOf(id));
                            log.info("%s handled");
                            MDC.remove("%sLane");
                        }
                    }
                    """.formatted(svc, type, type, svc, type.toLowerCase(), type, type.toLowerCase()));
            Path gradlew = repo.resolve("gradlew");
            Files.writeString(gradlew, "#!/bin/sh\nout=.logast\nfor a in \"$@\"; do case \"$a\" in -Plogast.outputDir=*) "
                    + "out=\"${a#-Plogast.outputDir=}\";; esac; done\nmkdir -p \"$out\"\ncp '" + CLASSPATH + "' \"$out/classpath-root.txt\"\n");
            assertThat(gradlew.toFile().setExecutable(true)).isTrue();
        }
        Files.writeString(stock.resolve("logast.yaml"), "logging:\n  keyStyle: camel\n");
        for (Path repo : List.of(orders, stock)) {
            git(repo, "init", "--quiet");
            git(repo, "add", "-A");
            git(repo, "commit", "--quiet", "-m", "before");
        }
        Path list = tmp.resolve("repos.txt");
        Files.writeString(list, "# the fleet's repos\n" + stock + "\n");
        System.setProperty(dev.logast.policy.FleetHome.HOME_PROPERTY, home.toString());
        try {
            run(tmp, "fleet", "create", "shop");
            Path fleet = home.resolve(".local/share/logast/fleets/shop");
            Path company = fleet.resolve("company.yaml");
            // the company decides the key style (uncommented by hand, as #129 suggests)
            Files.writeString(company, Files.readString(company).replaceFirst("\n# logging:\n", "\nlogging:\n")
                    .replaceFirst("\n#   keyStyle: camel   # how MDC keys", "\n  keyStyle: snake   # how MDC keys"));

            String added = run(tmp, "fleet", "add", "shop", orders.toString(), "--from", list.toString(), "--scan");
            assertThat(added).as(added + STDERR).contains("orders added to fleet shop", "stock added to fleet shop",
                    "nothing is written into the repos", "orders: scanned, results in <app>/home/.local/share/logast/fleets/shop/services/orders");
            assertThat(LAST_EXIT).isZero();
            for (Path repo : List.of(orders, stock)) {
                assertThat(git(repo, "status", "--porcelain", "--untracked-files=all")).as(repo.getFileName() + ": the repo as it was").isEmpty();
                assertThat(repo.resolve(".logast")).as("no .logast in " + repo.getFileName()).doesNotExist();
                Path out = fleet.resolve("services/" + repo.getFileName());
                for (String f : List.of("classpath-root.txt", "reports/orders.json", "reports/coverage.txt", "reports/metrics.md",
                        "reports/queries.md", "reports/lifecycle.txt")) {
                    assertThat(out.resolve(f)).as("the scan's " + f + " in the fleet folder").isRegularFile();
                }
                assertThat(fleet.resolve("services/" + repo.getFileName() + ".json")).as("the snapshot").isRegularFile();
            }
            assertThat(Files.readString(fleet.resolve("members.yaml"))).contains("\nmembers: {}\n", "\nadded:\n  orders: \"" + orders
                    + "\"\n  stock: \"" + stock + "\"\n");

            // the policy: defaults → company.yaml → the repo's own logast.yaml, if any
            var mapper = dev.logast.orders.OrderJson.MAPPER;
            assertThat(mapper.readTree(fleet.resolve("services/orders.json").toFile()).path("settings").path("keyStyle").asText())
                    .as("company.yaml reaches a repo without logast.yaml").isEqualTo("snake");
            assertThat(mapper.readTree(fleet.resolve("services/stock.json").toFile()).path("settings").path("keyStyle").asText())
                    .as("a repo's own logast.yaml overrides the company's value").isEqualTo("camel");
            // and the findings follow it: orders' orderLane is renamed to the company's snake style, stock's itemLane kept
            assertThat(mapper.readTree(fleet.resolve("services/orders/reports/orders.json").toFile()).path("orders").toString())
                    .as("MDC_KEY_ALIAS folded into the MDC fix of orders").contains("\"MDC_KEY_ALIAS\"", "order_lane");
            assertThat(mapper.readTree(fleet.resolve("services/stock/reports/orders.json").toFile()).path("orders").toString())
                    .as("camel is stock's own style").doesNotContain("\"MDC_KEY_ALIAS\"", "item_lane");

            String ordersFindings = run(tmp, "fleet", "shop", "--service", "orders");
            assertThat(ordersFindings).as("what `logast scan` printed in orders, from the stored results")
                    .startsWith("orders  <app>/repos/orders  added, snapshot just now, ")
                    .contains("logast · 1 files · 1 entrypoint", "6 findings: 3 logast fixes", "logging support library 1", "MDC.put never removed 1",
                            "error responses not ProblemDetail  PROBLEM_DETAILS_DISABLED")
                    .contains("reports: <app>/home/.local/share/logast/fleets/shop/services/orders/reports/");
            run(tmp, "fleet", "shop", "--service", "nope");
            assertThat(LAST_EXIT).isEqualTo(2);

            String overview = run(tmp, "fleet", "shop");
            assertThat(overview).as(overview).contains("(2 members)").containsPattern("orders\\s+added\\s+score .*snapshot just now")
                    .containsPattern("stock\\s+added\\s+score .*snapshot just now");
            assertThat(mapper.readTree(run(tmp, "fleet", "shop", "--json")).path("services").findValuesAsText("member"))
                    .containsExactly("added", "added");

            // --refresh scans the added members the same way: still read-only
            run(tmp, "fleet", "shop", "--refresh");
            for (Path repo : List.of(orders, stock)) {
                assertThat(git(repo, "status", "--porcelain", "--untracked-files=all")).isEmpty();
                assertThat(repo.resolve(".logast")).doesNotExist();
            }

            // #150: a member with new commits is rescanned by the plain overview: no --refresh to remember
            Files.writeString(stock.resolve("NOTES.md"), "stock notes\n");
            git(stock, "add", "-A");
            git(stock, "commit", "--quiet", "-m", "notes");
            String head = git(stock, "rev-parse", "--short", "HEAD").strip();
            STDERR.setLength(0);
            run(tmp, "fleet", "shop");
            assertThat(STDERR.toString()).contains("fleet: stock has new commits since its snapshot (", " → " + head + "): rescanning it")
                    .as("orders has no new commit").doesNotContain("fleet: orders has new commits");
            assertThat(mapper.readTree(fleet.resolve("services/stock.json").toFile()).path("commit").asText()).isEqualTo(head);
            STDERR.setLength(0);
            run(tmp, "fleet", "shop");
            assertThat(STDERR.toString()).as("up to date now: nothing rescanned").doesNotContain("rescanning");
            // #195: a snapshot another logast made is rescanned (its findings come from that logast's rules)
            assertThat(mapper.readTree(fleet.resolve("services/orders.json").toFile()).path("logast").asText()).isNotBlank();
            Path ordersSnap = fleet.resolve("services/orders.json");
            Files.writeString(ordersSnap, Files.readString(ordersSnap).replaceFirst("\"logast\"\\s*:\\s*\"[^\"]*\"", "\"logast\":\"0.0.1 (old)\""));
            STDERR.setLength(0);
            run(tmp, "fleet", "shop");
            assertThat(STDERR.toString()).contains("fleet: orders's snapshot was made by logast 0.0.1 (old), this is ")
                    .doesNotContain("fleet: stock's snapshot");
            assertThat(mapper.readTree(ordersSnap.toFile()).path("logast").asText()).isNotEqualTo("0.0.1 (old)");
            // #223: --service with --kb works on that member only: the other's older snapshot waits for its own run
            Path stockSnap = fleet.resolve("services/stock.json");
            for (Path snapFile : List.of(ordersSnap, stockSnap)) {
                Files.writeString(snapFile, Files.readString(snapFile).replaceFirst("\"logast\"\\s*:\\s*\"[^\"]*\"", "\"logast\":\"0.0.1 (old)\""));
            }
            STDERR.setLength(0);
            String one = run(tmp, "fleet", "shop", "--kb", "--service", "stock");
            assertThat(one + STDERR).as(one + STDERR).containsPattern(line("stock", "rescanned: snapshot was made by logast 0.0.1 (old)"))
                    .contains("rescan").doesNotContain("orders's snapshot").doesNotContain("no stored scan");
            assertThat(one + STDERR).as("#224: the rescan is a phase of the plan, like scan").containsPattern("\\d\\s+rescan\\s");
            assertThat(fleet.resolve("kb/stock")).isDirectory();
            assertThat(mapper.readTree(ordersSnap.toFile()).path("logast").asText()).isEqualTo("0.0.1 (old)");
            STDERR.setLength(0);
            run(tmp, "fleet", "shop");
            assertThat(STDERR.toString()).contains("fleet: orders's snapshot was made by");

            // #136: a member whose scan fails (orders, scanned first) is skipped with the reason; the others are still scanned
            Path ordersPolicy = orders.resolve("logast.yaml");
            Files.writeString(ordersPolicy, "logging: [unclosed\n");
            Files.delete(fleet.resolve("services/stock.json"));
            STDERR.setLength(0);
            String failing = run(tmp, "fleet", "shop", "--refresh");
            assertThat(failing + STDERR).as(failing + STDERR).containsPattern(line("orders", "scan failed: "));
            assertThat(fleet.resolve("services/stock.json")).as("stock still scanned after orders failed").isRegularFile();
            assertThat(fleet.resolve("services/orders.json")).as("orders' snapshot stays").isRegularFile();
            Files.delete(ordersPolicy);

            assertThat(run(tmp, "fleet", "remove", "shop", "stock")).contains("stock removed from fleet shop");
            assertThat(fleet.resolve("services/stock")).doesNotExist();
            assertThat(fleet.resolve("services/stock.json")).doesNotExist();
            assertThat(run(tmp, "fleet", "shop")).doesNotContain("stock").contains("(1 member)");
            assertThat(git(stock, "status", "--porcelain", "--untracked-files=all")).isEmpty();
        } finally {
            System.clearProperty(dev.logast.policy.FleetHome.HOME_PROPERTY);
        }
    }
}

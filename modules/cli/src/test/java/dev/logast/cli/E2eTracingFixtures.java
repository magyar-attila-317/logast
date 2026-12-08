package dev.logast.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eBase.*;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #398: the code and stubs the tracing and metrics scenarios write into a service. */
final class E2eTracingFixtures {
    private E2eTracingFixtures() {
    }

    /** #89: the shapes of the tracing pack's newer checks, in a stock service. */
    static final IoAction STOCK_TRACING = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/stock");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("StockPicked.java"), """
                package com.example.e2e.stock;

                public record StockPicked(String stockCode) {
                }
                """);
        // a startup listener (outside any trace) and a service method observed by annotation only (inactive: no property, no aspectjweaver)
        Files.writeString(dir.resolve("StockTracker.java"), """
                package com.example.e2e.stock;

                import io.micrometer.observation.annotation.Observed;
                import io.micrometer.tracing.annotation.NewSpan;
                import java.util.HashSet;
                import java.util.Set;
                import org.springframework.boot.context.event.ApplicationReadyEvent;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                class StockTracker {
                    private final Set<String> picked = new HashSet<>();

                    @EventListener(ApplicationReadyEvent.class)
                    @Observed(name = "stock.warm-up")
                    void warmUp() {
                        picked.clear();
                    }

                    @EventListener
                    void onPicked(StockPicked event) {
                        picked.add(event.stockCode());
                    }

                    @NewSpan("stock.count")
                    int count() {
                        return picked.size();
                    }
                }
                """);
        // spans and observations started by hand: left open, no error, no scope; one done right; one with observe()
        Files.writeString(dir.resolve("StockRouting.java"), """
                package com.example.e2e.stock;

                import io.micrometer.observation.Observation;
                import io.micrometer.observation.ObservationRegistry;
                import io.micrometer.tracing.Span;
                import io.micrometer.tracing.Tracer;
                import org.springframework.stereotype.Component;

                @Component
                class StockRouting {
                    private final ObservationRegistry registry;
                    private final Tracer tracer;

                    StockRouting(ObservationRegistry registry, Tracer tracer) {
                        this.registry = registry;
                        this.tracer = tracer;
                    }

                    String route(String stockCode) {
                        Observation observation = Observation.start("stock.route", registry);
                        String lane = "lane-" + stockCode;
                        observation.stop();
                        return lane;
                    }

                    String weigh(String stockCode) {
                        Observation observation = Observation.createNotStarted("stock.weigh", registry).start();
                        try (Observation.Scope scope = observation.openScope()) {
                            return "weight-" + stockCode;
                        } finally {
                            observation.stop();
                        }
                    }

                    String plan(String stockCode) {
                        Span span = tracer.nextSpan().name("stock.plan").start();
                        try (Tracer.SpanInScope ws = tracer.withSpan(span)) {
                            return "plan-" + stockCode;
                        } catch (RuntimeException e) {
                            span.error(e);
                            throw e;
                        } finally {
                            span.end();
                        }
                    }

                    String label(String stockCode) {
                        return Observation.createNotStarted("stock.label", registry).observe(() -> "label-" + stockCode);
                    }
                }
                """);
    };

    /** #89: observation and span names built from ids, ids as low-cardinality key values, a log pattern without the trace id. */
    static final IoAction DISPATCH_TRACING = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/dispatch");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("DispatchPlanner.java"), """
                package com.example.e2e.dispatch;

                import io.micrometer.observation.Observation;
                import io.micrometer.observation.ObservationRegistry;
                import io.micrometer.observation.annotation.Observed;
                import io.micrometer.tracing.Span;
                import io.micrometer.tracing.Tracer;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class DispatchPlanner {
                    private static final Logger log = LoggerFactory.getLogger(DispatchPlanner.class);
                    private final ObservationRegistry registry;
                    private final Tracer tracer;

                    DispatchPlanner(ObservationRegistry registry, Tracer tracer) {
                        this.registry = registry;
                        this.tracer = tracer;
                    }

                    @Observed(name = "dispatch.plan")
                    public void plan() {
                        log.info("Dispatch planning started");
                        log.info("Dispatch planning completed");
                    }

                    public String route(String dispatchId, String lane) {
                        return Observation.createNotStarted("dispatch.route." + dispatchId, registry)
                                .lowCardinalityKeyValue("dispatch.lane", lane)
                                .observe(() -> lane + "-" + dispatchId);
                    }

                    public String load(String orderId, String lane) {
                        return Observation.createNotStarted("dispatch.load", registry)
                                .highCardinalityKeyValue("dispatch.lane", lane)
                                .lowCardinalityKeyValue("order", orderId)
                                .observe(() -> "load-" + orderId);
                    }

                    public String pick(String dispatchId) {
                        Span span = tracer.nextSpan().name("dispatch.pick-%s".formatted(dispatchId)).start();
                        try (Tracer.SpanInScope ws = tracer.withSpan(span)) {
                            return "pick-" + dispatchId;
                        } catch (RuntimeException e) {
                            span.error(e);
                            throw e;
                        } finally {
                            span.end();
                        }
                    }

                    public String weigh(String dispatchId, String kind) {
                        return Observation.createNotStarted("dispatch.weigh." + kind, registry)
                                .highCardinalityKeyValue("dispatch.id", dispatchId)
                                .observe(() -> "weight-" + dispatchId);
                    }
                }
                """);
        // the console pattern drops the trace id; the file pattern keeps it
        Files.writeString(app.resolve("src/main/resources/logback-spring.xml"), """
                <configuration>
                    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
                        <encoder>
                            <pattern>%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n</pattern>
                        </encoder>
                    </appender>
                    <appender name="FILE" class="ch.qos.logback.core.FileAppender">
                        <file>dispatch.log</file>
                        <encoder>
                            <pattern>%d [%X{traceId:-},%X{spanId:-}] %-5level %logger - %msg%n</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="CONSOLE"/>
                        <appender-ref ref="FILE"/>
                    </root>
                </configuration>
                """);
    };

    static IoAction withPacks(IoAction prepare, String packs, String rules) {
        return app -> {
            prepare.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: " + packs) + rules);
        };
    }

    /**
     * #19: opting in to more spans is {@code @Observed} on the method. A service method below a controller and an
     * {@code @EventListener} running inside the publisher's flow, each {@code @Observed(name = ...)}; a listener for an
     * event published outside the sources with it, and one without it (which gets its business timer, as before).
     */
    static final IoAction BERTH_OPT_IN_SPANS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/berth");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("BerthReleased.java"), """
                package com.example.e2e.berth;

                public record BerthReleased(String berthCode) {
                }
                """);
        // published by code outside this service's sources (a message bridge): its listeners run in no observed flow
        Files.writeString(dir.resolve("BerthInspected.java"), """
                package com.example.e2e.berth;

                public record BerthInspected(String berthCode) {
                }
                """);
        Files.writeString(dir.resolve("BerthController.java"), """
                package com.example.e2e.berth;

                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class BerthController {
                    private final BerthService service;

                    BerthController(BerthService service) {
                        this.service = service;
                    }

                    @PostMapping("/berths/{berthCode}/release")
                    void release(@PathVariable String berthCode) {
                        service.release(berthCode);
                    }

                    @PostMapping("/berths/{berthCode}/assign")
                    void assign(@PathVariable String berthCode) {
                        service.assign(berthCode);
                    }
                }
                """);
        Files.writeString(dir.resolve("BerthService.java"), """
                package com.example.e2e.berth;

                import io.micrometer.observation.annotation.Observed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.stereotype.Service;

                @Service
                class BerthService {
                    private static final Logger log = LoggerFactory.getLogger(BerthService.class);
                    private final ApplicationEventPublisher events;

                    BerthService(ApplicationEventPublisher events) {
                        this.events = events;
                    }

                    @Observed(name = "berth.release")
                    public void release(String berthCode) {
                        log.info("Berth released");
                        events.publishEvent(new BerthReleased(berthCode));
                    }

                    public void assign(String berthCode) {
                        log.info("Berth assigned");
                    }
                }
                """);
        Files.writeString(dir.resolve("BerthLedger.java"), """
                package com.example.e2e.berth;

                import io.micrometer.observation.annotation.Observed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                class BerthLedger {
                    private static final Logger log = LoggerFactory.getLogger(BerthLedger.class);

                    @EventListener
                    @Observed(name = "berth.ledger-entry")
                    public void onReleased(BerthReleased event) {
                        log.info("Ledger sync started");
                        log.info("Ledger sync completed");
                    }

                    @EventListener
                    @Observed(name = "berth.inspection")
                    public void onInspected(BerthInspected event) {
                        log.info("Inspection sync started");
                        log.info("Inspection sync completed");
                    }

                    @EventListener
                    public void onInspectedNotify(BerthInspected event) {
                        log.info("Notice sync started");
                        log.info("Notice sync completed");
                    }
                }
                """);
    };

    /** #16: code of the service that hands a business id to the next service as baggage (written by a person, never by logast). */
    static final IoAction TENANT_BAGGAGE = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/tenant");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("TenantRelay.java"), """
                package com.example.e2e.tenant;

                import com.example.e2e.logging.BusinessBaggage;
                import org.springframework.stereotype.Component;

                @Component
                public class TenantRelay {
                    public void relay(String tenantId, Runnable downstreamCall) {
                        try (var baggage = BusinessBaggage.with("tenantId", tenantId)) {
                            downstreamCall.run();
                        }
                    }
                }
                """);
    };

    static String between(String text, String from, String to) {
        int start = text.indexOf(from);
        int end = text.indexOf(to, start);
        assertThat(start).as(from).isNotNegative();
        assertThat(end).as(to).isPositive();
        return text.substring(start, end);
    }

    /** #17: an SSE departure feed broadcasting to the emitters of its subscribers, and a STOMP inbound interceptor. */
    static final IoAction DEPARTURE_FEED = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/departure");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("DepartureFeed.java"), """
                package com.example.e2e.departure;

                import java.io.IOException;
                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.messaging.simp.SimpMessagingTemplate;
                import org.springframework.stereotype.Component;
                import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

                @Component
                public class DepartureFeed {
                    private static final Logger log = LoggerFactory.getLogger(DepartureFeed.class);
                    private final Map<String, SseEmitter> emitters = new ConcurrentHashMap<>();
                    private final SimpMessagingTemplate messaging;

                    public DepartureFeed(SimpMessagingTemplate messaging) {
                        this.messaging = messaging;
                    }

                    public SseEmitter subscribe(String subscriberId) {
                        SseEmitter emitter = new SseEmitter(0L);
                        emitters.put(subscriberId, emitter);
                        emitter.onCompletion(() -> emitters.remove(subscriberId));
                        return emitter;
                    }

                    public void publish(String departure) {
                        emitters.forEach((subscriberId, emitter) -> {
                            try {
                                emitter.send(departure);
                            } catch (IOException e) {
                                log.warn("Departure push failed", e);
                                emitters.remove(subscriberId);
                            }
                        });
                        messaging.convertAndSend("/topic/departures", departure);
                    }

                    public void delay(String departure) {
                        for (Map.Entry<String, SseEmitter> entry : emitters.entrySet()) {
                            try {
                                entry.getValue().send(departure);
                            } catch (IOException e) {
                                log.warn("Delay push to subscriber {} failed", entry.getKey(), e);
                            }
                        }
                    }

                    public void cancel(String departure) {
                        for (SseEmitter emitter : emitters.values()) {
                            try {
                                emitter.send(departure);
                            } catch (IOException e) {
                                log.warn("Cancellation push failed for {}", emitter, e);
                            }
                        }
                    }

                    public void heartbeat() throws IOException {
                        for (SseEmitter emitter : emitters.values()) {
                            emitter.send(SseEmitter.event().comment("ping"));
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("DepartureController.java"), """
                package com.example.e2e.departure;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

                @RestController
                public class DepartureController {
                    private final DepartureFeed feed;

                    public DepartureController(DepartureFeed feed) {
                        this.feed = feed;
                    }

                    @GetMapping("/departures/{subscriberId}/stream")
                    public SseEmitter stream(@PathVariable String subscriberId) {
                        return feed.subscribe(subscriberId);
                    }

                    @PostMapping("/departures")
                    public void announce(@RequestBody String departure) {
                        feed.publish(departure);
                    }

                    @PostMapping("/departures/delays")
                    public void delay(@RequestBody String departure) {
                        feed.delay(departure);
                    }

                    @PostMapping("/departures/cancellations")
                    public void cancel(@RequestBody String departure) {
                        feed.cancel(departure);
                    }
                }
                """);
        Files.writeString(dir.resolve("DepartureSocketConfig.java"), """
                package com.example.e2e.departure;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.messaging.simp.config.ChannelRegistration;
                import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
                import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

                @Configuration
                @EnableWebSocketMessageBroker
                public class DepartureSocketConfig implements WebSocketMessageBrokerConfigurer {
                    @Override
                    public void configureClientInboundChannel(ChannelRegistration registration) {
                        registration.interceptors(new StationInterceptor());
                    }
                }
                """);
        Files.writeString(dir.resolve("StationInterceptor.java"), """
                package com.example.e2e.departure;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.messaging.Message;
                import org.springframework.messaging.MessageChannel;
                import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
                import org.springframework.messaging.support.ChannelInterceptor;

                /** Runs on the WebSocket session's thread before the inbound channel hands the frame to its executor. */
                public class StationInterceptor implements ChannelInterceptor {
                    private static final Logger log = LoggerFactory.getLogger(StationInterceptor.class);

                    @Override
                    public Message<?> preSend(Message<?> message, MessageChannel channel) {
                        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
                        log.debug("Inbound frame {} for {}", accessor.getCommand(), accessor.getDestination());
                        return message;
                    }
                }
                """);
    };

    static final String DEPARTURE = "src/main/java/com/example/e2e/departure/";

    /** #95: business events measured only by {@code @Timed} / {@code @Counted}. */
    static final IoAction SHELF_METERS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/shelf");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ShelfKeeper.java"), """
                package com.example.e2e.shelf;

                import io.micrometer.core.annotation.Counted;
                import io.micrometer.core.annotation.Timed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ShelfKeeper {
                    private static final Logger log = LoggerFactory.getLogger(ShelfKeeper.class);

                    @Timed("shelf.restock")
                    public void restock(String shelfCode) {
                        log.info("Shelf restock started");
                        log.info("Shelf restock completed");
                    }

                    @Counted("shelf.inspection")
                    public void inspect(String shelfCode) {
                        log.info("Shelf inspection started");
                        log.info("Shelf inspection completed");
                    }
                }
                """);
    };
}

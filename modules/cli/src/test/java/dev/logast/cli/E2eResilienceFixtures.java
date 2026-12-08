package dev.logast.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eBase.*;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;

/** #398: the code and stubs the resilience scenarios (rollout, caches, retries) write into a service. */
final class E2eResilienceFixtures {
    private E2eResilienceFixtures() {
    }

    /** #90 items 2, 6, 7: the shapes of {@link #rolloutReadinessClientsAndCachesAreReported()}. */
    static final IoAction ROLLOUT_AND_CACHES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/depot"));
        // WebClient.create() gets no Spring Boot configuration; one with its own connector is configured
        Files.writeString(dir.resolve("DepotClient.java"), """
                package com.example.e2e.depot;

                import org.springframework.http.client.reactive.ClientHttpConnector;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                public class DepotClient {
                    private final WebClient depots;

                    public DepotClient(ClientHttpConnector connector) {
                        this.depots = WebClient.builder().clientConnector(connector).baseUrl("http://depots").build();
                    }

                    public String slot(String depotId) {
                        WebClient slots = WebClient.create("http://slots");
                        return slots.get().uri("/slots/{id}", depotId).retrieve().bodyToMono(String.class).block();
                    }

                    public String depot(String depotId) {
                        return depots.get().uri("/depots/{id}", depotId).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
        // Apache HttpClient: createDefault() has no response timeout; the one with a RequestConfig is configured
        Files.writeString(dir.resolve("DepotFeeds.java"), """
                package com.example.e2e.depot;

                import java.util.concurrent.TimeUnit;
                import org.apache.hc.client5.http.config.RequestConfig;
                import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
                import org.apache.hc.client5.http.impl.classic.HttpClients;
                import org.springframework.stereotype.Component;

                @Component
                public class DepotFeeds {
                    private final CloseableHttpClient feeds = HttpClients.createDefault();
                    private final CloseableHttpClient alerts = HttpClients.custom()
                            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(5, TimeUnit.SECONDS).build())
                            .build();

                    public boolean ready() {
                        return feeds != null && alerts != null;
                    }
                }
                """);
        // no cache library on the classpath: Spring Boot's simple provider never evicts
        Files.writeString(dir.resolve("DepotCacheConfig.java"), """
                package com.example.e2e.depot;

                import org.springframework.cache.annotation.EnableCaching;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                @EnableCaching
                public class DepotCacheConfig {
                }
                """);
        // graceful shutdown switched off, a shutdown phase shorter than a transaction, the database in liveness
        Path yml = app.resolve("src/main/resources/application.yml");
        String text = Files.readString(yml);
        String rollout = text.replaceFirst("(?m)^spring:\n", "spring:\n  lifecycle:\n    timeout-per-shutdown-phase: 20s\n"
                + "  transaction:\n    default-timeout: 60s\n")
                + "server:\n  shutdown: immediate\n"
                + "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n          include: livenessState,db\n";
        assertThat(rollout).as("the spring: block takes the lifecycle settings").contains("timeout-per-shutdown-phase");
        Files.writeString(yml, rollout);
    };

    /** #105: the shapes of {@link #idempotentCallsWithoutRetryAndNestedRetriesAreReported()}. */
    static final IoAction RATE_RETRIES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/rate"));
        Files.writeString(dir.resolve("RateConfig.java"), """
                package com.example.e2e.rate;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;

                @Configuration
                @EnableResilientMethods
                public class RateConfig {
                }
                """);
        // current: a GET a scheduled job reaches; history: a GET a request reaches; margin: a GET with @Retryable;
        // submit: a POST (a retry could book twice)
        Files.writeString(dir.resolve("RateClient.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateClient {
                    private final RestClient rest;

                    public RateClient(RestClient.Builder builder) {
                        this.rest = builder.baseUrl("http://rates").build();
                    }

                    public String current(String code) {
                        return rest.get().uri("/rates/{code}", code).retrieve().body(String.class);
                    }

                    public String history(String code) {
                        return rest.get().uri("/rates/{code}/history", code).retrieve().body(String.class);
                    }

                    @Retryable(maxRetries = 2)
                    public String margin(String code) {
                        return rest.get().uri("/margins/{code}", code).retrieve().body(String.class);
                    }

                    public void submit(String code) {
                        rest.post().uri("/quotes/{code}", code).retrieve().toBodilessEntity();
                    }
                }
                """);
        // a WebClient call with its own retry
        Files.writeString(dir.resolve("RateFeed.java"), """
                package com.example.e2e.rate;

                import java.time.Duration;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;
                import reactor.util.retry.Retry;

                @Component
                public class RateFeed {
                    private final WebClient client;

                    public RateFeed(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://feed").build();
                    }

                    public String latest(String code) {
                        return client.get().uri("/latest/{code}", code).retrieve().bodyToMono(String.class)
                                .retryWhen(Retry.backoff(2, Duration.ofMillis(200))).block();
                    }
                }
                """);
        // a retried method calling another retried method: the attempts multiply
        Files.writeString(dir.resolve("RateLedger.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Service;

                @Service
                public class RateLedger {
                    private final RateClient client;

                    public RateLedger(RateClient client) {
                        this.client = client;
                    }

                    @Retryable(maxRetries = 2)
                    public String record(String code) {
                        return client.margin(code);
                    }
                }
                """);
        Files.writeString(dir.resolve("RateSync.java"), """
                package com.example.e2e.rate;

                import org.springframework.scheduling.annotation.Scheduled;
                import org.springframework.stereotype.Component;

                @Component
                public class RateSync {
                    private final RateClient client;
                    private final RateFeed feed;

                    public RateSync(RateClient client, RateFeed feed) {
                        this.client = client;
                        this.feed = feed;
                    }

                    @Scheduled(fixedDelay = 60000)
                    public void refresh() {
                        System.out.println(client.current("EUR") + feed.latest("EUR"));
                    }
                }
                """);
        Files.writeString(dir.resolve("RateController.java"), """
                package com.example.e2e.rate;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class RateController {
                    private final RateClient client;
                    private final RateLedger ledger;

                    public RateController(RateClient client, RateLedger ledger) {
                        this.client = client;
                        this.ledger = ledger;
                    }

                    @GetMapping("/rates/{code}/history")
                    public String history(@PathVariable String code) {
                        return client.history(code);
                    }

                    @GetMapping("/rates/{code}/margin")
                    public String margin(@PathVariable String code) {
                        return ledger.record(code);
                    }

                    @PostMapping("/rates/{code}/quotes")
                    public void quote(@PathVariable String code) {
                        client.submit(code);
                    }

                    @GetMapping("/rates/{code}/archive")
                    public String archive(@PathVariable String code) {
                        return archive.archived(code) + spread.spread(code);
                    }
                }
                """.replace("    private final RateLedger ledger;\n", "    private final RateLedger ledger;\n    private final RateArchive archive;\n"
                + "    private final RateSpread spread;\n").replace("RateController(RateClient client, RateLedger ledger) {\n",
                "RateController(RateClient client, RateLedger ledger, RateArchive archive, RateSpread spread) {\n"
                + "        this.archive = archive;\n        this.spread = spread;\n"));
        // #109: a retry the proxy never sees (a private helper called on itself), and a call made through such a helper
        Files.writeString(dir.resolve("RateArchive.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateArchive {
                    private final RestClient rest = RestClient.create("http://rates");

                    public String archived(String code) {
                        return fetch(code);
                    }

                    @Retryable(maxRetries = 2)
                    private String fetch(String code) {
                        return rest.get().uri("/rates/{code}/archive", code).retrieve().body(String.class);
                    }
                }
                """);
        Files.writeString(dir.resolve("RateSpread.java"), """
                package com.example.e2e.rate;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateSpread {
                    private final RestClient rest = RestClient.create("http://rates");

                    public String spread(String code) {
                        return fetch(code);
                    }

                    private String fetch(String code) {
                        return rest.get().uri("/rates/{code}/spread", code).retrieve().body(String.class);
                    }
                }
                """);
    };

    /** #104: stand-ins for Spring Retry 2.x (not on the e2e classpath): the attributes the retry settings scenario uses. */
    static final Map<String, String> SPRING_RETRY_STUBS = Map.of(
            "org/springframework/retry/annotation/Retryable.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    @Target({ElementType.METHOD, ElementType.TYPE})
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Retryable {
                        Class<? extends Throwable>[] value() default {};

                        Class<? extends Throwable>[] retryFor() default {};

                        int maxAttempts() default 3;

                        String maxAttemptsExpression() default "";

                        Backoff backoff() default @Backoff();
                    }
                    """,
            "org/springframework/retry/annotation/Backoff.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Backoff {
                        long value() default 1000;

                        long delay() default 0;

                        long maxDelay() default 0;

                        double multiplier() default 0;

                        String delayExpression() default "";

                        String maxDelayExpression() default "";

                        String multiplierExpression() default "";

                        boolean random() default false;
                    }
                    """,
            "org/springframework/retry/annotation/EnableRetry.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    @Target(ElementType.TYPE)
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface EnableRetry {
                    }
                    """);

    /** #104: the shapes of {@link #retrySettingsMoveIntoConfiguration()}. */
    static final IoAction PARCEL_RETRIES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/parcel"));
        Files.writeString(dir.resolve("ParcelConfig.java"), """
                package com.example.e2e.parcel;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;
                import org.springframework.retry.annotation.EnableRetry;

                @Configuration
                @EnableResilientMethods
                @EnableRetry
                public class ParcelConfig {
                }
                """);
        // Spring Framework 7: two usages with the same settings share them, one with settings of its own (in seconds)
        // keeps them, one that already reads the team's own property is left alone
        Files.writeString(dir.resolve("ParcelClient.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import java.util.concurrent.TimeUnit;
                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelClient {
                    @Retryable(maxRetries = 2, delay = 500)
                    public String track(String parcelId) {
                        return "in transit";
                    }

                    @Retryable(maxRetries = 2, delay = 500)
                    public String quote(String parcelId) {
                        return "4.20";
                    }

                    @Retryable(value = IOException.class, maxRetries = 5, delay = 2, multiplier = 2.0, timeUnit = TimeUnit.SECONDS)
                    public String label(String parcelId) throws IOException {
                        return "label";
                    }

                    @Retryable(maxRetriesString = "${parcel.audit.retries:1}")
                    public String audit(String parcelId) {
                        return "audited";
                    }
                }
                """);
        // Spring Retry: a backoff with a multiplier, and a bare @Retryable on the library's defaults
        Files.writeString(dir.resolve("ParcelGateway.java"), """
                package com.example.e2e.parcel;

                import org.springframework.retry.annotation.Backoff;
                import org.springframework.retry.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelGateway {
                    @Retryable(retryFor = IllegalStateException.class, maxAttempts = 4, backoff = @Backoff(delay = 200, multiplier = 1.5))
                    public void send(String parcelId) {
                        System.out.println(parcelId);
                    }

                    @Retryable
                    public void cancel(String parcelId) {
                        System.out.println(parcelId);
                    }
                }
                """);
    };

    /** #90 item 5, the retry follow-up and the WebClient.Builder: the shapes of {@link #poisonMessagesNestedRetriesAndWebClientTimeouts()}. */
    static final IoAction STOCK = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/stock"));
        Files.writeString(dir.resolve("StockConfig.java"), """
                package com.example.e2e.stock;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;

                @Configuration
                @EnableResilientMethods
                public class StockConfig {
                }
                """);
        // reserve joins book's transaction: its retries run in a transaction already marked rollback-only; release has
        // a transaction of its own per attempt; restock is not called inside a transaction
        Files.writeString(dir.resolve("StockWriter.java"), """
                package com.example.e2e.stock;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.annotation.Propagation;
                import org.springframework.transaction.annotation.Transactional;

                @Component
                public class StockWriter {
                    @Retryable(maxRetries = 2)
                    @Transactional
                    public int reserve(String itemId, int quantity) {
                        return quantity;
                    }

                    @Retryable(maxRetries = 2)
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public int release(String itemId) {
                        return 0;
                    }

                    @Retryable(maxRetries = 2)
                    @Transactional
                    public int restock(String itemId) {
                        return 1;
                    }
                }
                """);
        Files.writeString(dir.resolve("StockLedger.java"), """
                package com.example.e2e.stock;

                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class StockLedger {
                    private final StockWriter writer;

                    public StockLedger(StockWriter writer) {
                        this.writer = writer;
                    }

                    @Transactional
                    public int book(String itemId, int quantity) {
                        return writer.reserve(itemId, quantity) + writer.release(itemId);
                    }

                    public int refill(String itemId) {
                        return writer.restock(itemId);
                    }
                }
                """);
        // onReturn is requeued forever when it throws; onAudit acknowledges itself; StockRejects rejects for good
        Files.writeString(dir.resolve("StockEvents.java"), """
                package com.example.e2e.stock;

                import org.springframework.amqp.rabbit.annotation.RabbitListener;
                import org.springframework.stereotype.Component;

                @Component
                public class StockEvents {
                    private final StockLedger ledger;

                    public StockEvents(StockLedger ledger) {
                        this.ledger = ledger;
                    }

                    @RabbitListener(queues = "stock-returns")
                    public void onReturn(String itemId) {
                        ledger.refill(itemId);
                    }

                    @RabbitListener(queues = "stock-audits", ackMode = "MANUAL")
                    public void onAudit(String itemId) {
                        ledger.refill(itemId);
                    }
                }
                """);
        Files.writeString(dir.resolve("StockRejects.java"), """
                package com.example.e2e.stock;

                import org.springframework.amqp.AmqpRejectAndDontRequeueException;
                import org.springframework.amqp.rabbit.annotation.RabbitListener;
                import org.springframework.stereotype.Component;

                @Component
                public class StockRejects {
                    @RabbitListener(queues = "stock-rejects")
                    public void onReject(String itemId) {
                        if (itemId.isBlank()) {
                            throw new AmqpRejectAndDontRequeueException("blank item id");
                        }
                    }
                }
                """);
        // a WebClient built from the builder Spring Boot injects: the timeout properties reach it
        Files.writeString(dir.resolve("StockFeed.java"), """
                package com.example.e2e.stock;

                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                public class StockFeed {
                    private final WebClient client;

                    public StockFeed(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://stock").build();
                    }

                    public String level(String itemId) {
                        return client.get().uri("/levels/{id}", itemId).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
    };

    /** The scenario's build declares Spring Boot {@code version}. */
    static IoAction bootVersion(String version) {
        return app -> {
            Path build = app.resolve("build.gradle.kts");
            String text = Files.readString(build);
            String declared = text.replace("plugins { java }", "plugins {\n    java\n    id(\"org.springframework.boot\") version \""
                    + version + "\"\n}");
            assertThat(declared).as("the scenario declares the target Spring Boot version").isNotEqualTo(text);
            Files.writeString(build, declared);
        };
    }
}

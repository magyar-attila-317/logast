package dev.logast.cli;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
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

/** #397: e2e scenarios: the packs beyond logging: errors, tracing, metrics, audit, the entrypoints logast sees. */
abstract class E2ePackScenarios extends E2eApplyScenarios {

    /**
     * #52: exceptions that do not come from {@code throw new X(…)} on the throw line. {@code orElseThrow} with a lambda
     * or a constructor reference and a factory method ({@code throw Errors.expired(id)}) still reach the client as a
     * 500 (UNMAPPED_EXCEPTION); a factory called in a catch without the caught exception drops its cause (CAUSE_DROPPED).
     */
    @Test
    void followsExceptionsNotThrownWithNew() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = app.resolve("src/main/java/com/example/e2e/voucher");
            Files.createDirectories(dir);
            for (String name : List.of("VoucherMissing", "VoucherUnknown", "VoucherExpired", "VoucherStoreFailure")) {
                Files.writeString(dir.resolve(name + ".java"), """
                        package com.example.e2e.voucher;

                        public class %s extends RuntimeException {
                            public %s() {
                                super();
                            }

                            public %s(String message) {
                                super(message);
                            }

                            public %s(String message, Throwable cause) {
                                super(message, cause);
                            }
                        }
                        """.formatted(name, name, name, name));
            }
            Files.writeString(dir.resolve("VoucherGone.java"), """
                    package com.example.e2e.voucher;

                    import org.springframework.http.HttpStatus;
                    import org.springframework.web.bind.annotation.ResponseStatus;

                    @ResponseStatus(HttpStatus.GONE)
                    public class VoucherGone extends RuntimeException {
                        public VoucherGone(String message) {
                            super(message);
                        }
                    }
                    """);
            Files.writeString(dir.resolve("VoucherErrors.java"), """
                    package com.example.e2e.voucher;

                    final class VoucherErrors {
                        private VoucherErrors() {
                        }

                        static VoucherExpired expired(String voucherId) {
                            return new VoucherExpired("voucher expired: " + voucherId);
                        }

                        static VoucherStoreFailure storeFailed(String voucherId) {
                            return new VoucherStoreFailure("voucher not stored: " + voucherId);
                        }

                        static VoucherStoreFailure storeFailed(String voucherId, Throwable cause) {
                            return new VoucherStoreFailure("voucher not stored: " + voucherId, cause);
                        }
                    }
                    """);
            Files.writeString(dir.resolve("VoucherStore.java"), """
                    package com.example.e2e.voucher;

                    import java.io.IOException;
                    import java.util.Optional;
                    import org.springframework.stereotype.Component;

                    @Component
                    class VoucherStore {
                        Optional<String> findById(String voucherId) {
                            return Optional.empty();
                        }

                        Optional<String> findCode(String voucherId) {
                            return Optional.empty();
                        }

                        boolean expired(String voucherId) {
                            return voucherId.isEmpty();
                        }

                        void write(String voucherId) throws IOException {
                        }
                    }
                    """);
            Files.writeString(dir.resolve("VoucherController.java"), """
                    package com.example.e2e.voucher;

                    import java.io.IOException;
                    import org.springframework.web.bind.annotation.GetMapping;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class VoucherController {
                        private final VoucherStore store;

                        VoucherController(VoucherStore store) {
                            this.store = store;
                        }

                        @GetMapping("/vouchers/{voucherId}")
                        String find(@PathVariable String voucherId) {
                            return store.findById(voucherId).orElseThrow(() -> new VoucherMissing(voucherId));
                        }

                        @GetMapping("/vouchers/{voucherId}/code")
                        String code(@PathVariable String voucherId) {
                            return store.findCode(voucherId).orElseThrow(VoucherUnknown::new);
                        }

                        @GetMapping("/vouchers/{voucherId}/archived")
                        String archived(@PathVariable String voucherId) {
                            return store.findById(voucherId).orElseThrow(() -> new VoucherGone(voucherId));
                        }

                        @PostMapping("/vouchers/{voucherId}/allot")
                        void allot(@PathVariable String voucherId) {
                            if (store.expired(voucherId)) {
                                throw VoucherErrors.expired(voucherId);
                            }
                        }

                        @PostMapping("/vouchers/{voucherId}/store")
                        void store(@PathVariable String voucherId) {
                            try {
                                store.write(voucherId);
                            } catch (IOException e) {
                                throw VoucherErrors.storeFailed(voucherId);
                            }
                        }

                        @PostMapping("/vouchers/{voucherId}/restore")
                        void restore(@PathVariable String voucherId) {
                            try {
                                store.write(voucherId);
                            } catch (IOException | RuntimeException e) {
                                throw VoucherErrors.storeFailed(voucherId, e);
                            }
                        }
                    }
                    """);
        });

        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("orElseThrow with a lambda")
                .contains("VoucherMissing is thrown on HTTP paths (1×) but no handler or @ResponseStatus maps it");
        assertThat(findings).as("orElseThrow with a constructor reference")
                .contains("VoucherUnknown is thrown on HTTP paths (1×) but no handler or @ResponseStatus maps it");
        assertThat(findings).as("a factory method on the throw line")
                .contains("VoucherExpired is thrown on HTTP paths (1×) but no handler or @ResponseStatus maps it");
        // restore's throw sits in a catch (RuntimeException) of its own try: thrown from the catch, so not caught there
        assertThat(findings).as("the factory in a catch, with and without the cause")
                .contains("VoucherStoreFailure is thrown on HTTP paths (2×) but no handler or @ResponseStatus maps it");
        assertThat(findings).as("@ResponseStatus maps it").doesNotContain("VoucherGone is thrown");
        assertThat(findings).as("a factory called without the caught exception drops the cause")
                .contains("catch (IOException e) throws VoucherErrors.storeFailed(voucherId) without e as its cause");
        assertThat(findings).as("the factory that gets the cause passes it on")
                .doesNotContain("VoucherErrors.storeFailed(voucherId, e) without");
        golden(EXPECTED.resolveSibling("expected-exceptions-not-thrown-with-new"), actual);
    }

    /**
     * #91: the errors pack's newer checks. A catch-all handler that logs nothing gets an ERROR line with the exception
     * (UNEXPECTED_ERROR_UNLOGGED, AUTO); handlers that answer 200 (a body object, ResponseEntity.ok) are reported, the
     * one with @ResponseStatus is not (ERROR_HANDLER_STATUS_OK); a RestClient call on an HTTP path that no handler
     * maps is reported as a downstream failure answered 500, the call its caller catches is not counted
     * (UNMAPPED_EXCEPTION); a @Transactional method throwing a checked exception without rollbackFor is reported, the
     * one with it is not (TX_COMMITS_ON_CHECKED). The same checks with only the errors pack selected. Every file must
     * equal e2e/expected-errors-pack.
     */
    @Test
    void errorsPackFindsUnloggedHandlersStatusOkDownstreamFailuresAndCommittingTransactions() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, PARCEL_ERRORS);
        String handlers = actual.get("src/main/java/com/example/e2e/parcel/ParcelErrors.java");
        assertThat(handlers).as("the catch-all logs the exception")
                .contains("log.error(\"Request failed unexpectedly\", e);");
        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("a body object without @ResponseStatus")
                .contains("Handler for ParcelHeld returns ParcelAnswer without @ResponseStatus: the client gets 200");
        assertThat(findings).as("ResponseEntity.ok").contains("Handler for ParcelLate answers ResponseEntity.ok");
        assertThat(findings).as("@ResponseStatus sets it").doesNotContain("Handler for ParcelLost");
        assertThat(findings).as("one unmapped downstream call; the caught one is not counted")
                .contains("Failures of downstream calls (RestClient / RestTemplate, 1× on HTTP paths");
        assertThat(findings).as("checked exception without a rollback rule")
                .contains("ParcelLedger.archive is @Transactional and throws IOException")
                .doesNotContain("ParcelLedger.restore is @Transactional");
        golden(EXPECTED.resolveSibling("expected-errors-pack"), actual);

        // the errors pack alone: the same checks, the log line brings its own logger
        Map<String, String> alone = migrate(tmp.resolve("errors-only"), CLASSPATH, app -> {
            PARCEL_ERRORS.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [errors]"));
        });
        assertThat(alone.get("src/main/java/com/example/e2e/parcel/ParcelErrors.java"))
                .contains("log.error(\"Request failed unexpectedly\", e);");
        assertThat(alone.get("FINDINGS.txt"))
                .contains("Handler for ParcelHeld returns ParcelAnswer without @ResponseStatus")
                .contains("Handler for ParcelLate answers ResponseEntity.ok")
                .contains("Failures of downstream calls (RestClient / RestTemplate, 1× on HTTP paths")
                .contains("ParcelLedger.archive is @Transactional and throws IOException");
    }

    /**
     * #91 / #52: a @RequestBody whose type has constraints but no @Valid is reported (REQUEST_NOT_VALIDATED), the @Valid
     * one and the unconstrained one are not; the catch-all answering 500 takes the @Valid body's failures before
     * Spring's 400 (CLIENT_ERROR_AS_SERVER_ERROR); a handler returning a ProblemDetail subclass whose constructor sets no
     * status is reported, the one passing 410 is not (ERROR_HANDLER_STATUS_OK); a WebClient call blocked on, on an HTTP
     * path, is a downstream failure nobody maps (UNMAPPED_EXCEPTION); an exception whose base type a library's
     * @RestControllerAdvice maps is not reported. The same with only the errors pack. Every file must equal
     * e2e/expected-errors-pack-validation.
     */
    @Test
    void errorsPackFindsUnvalidatedBodiesStatuslessProblemsBlockedWebClientsAndLibraryHandlers() throws IOException {
        String classpath = platformErrorsClasspath().toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, LABEL_ERRORS);
        assertLabelFindings(actual.get("FINDINGS.txt"));
        golden(EXPECTED.resolveSibling("expected-errors-pack-validation"), actual);

        Map<String, String> alone = migrate(tmp.resolve("errors-only"), classpath, app -> {
            LABEL_ERRORS.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [errors]"));
        });
        assertLabelFindings(alone.get("FINDINGS.txt"));
    }

    /**
     * #89: the tracing pack's newer checks. {@code @Observed} / {@code @NewSpan} without
     * management.observations.annotations.enabled and aspectjweaver do nothing: the property is set and the AspectJ
     * starter added (OBSERVED_ANNOTATION_INACTIVE, AUTO), so the annotated event listener is not wrapped in an
     * ObservedContext too. Observations and spans started by hand without stop() in finally, error() or a scope are
     * reported; the one done right and observe() are not (SPAN_NOT_CLOSED). No OTLP endpoint is set anywhere, so
     * traces are exported nowhere (TRACING_EXPORT_UNCONFIGURED). The same checks with only the tracing pack selected.
     * Every file must equal e2e/expected-tracing-pack.
     */
    @Test
    void tracingPackActivatesObservedAnnotationsAndFindsOpenSpansAndMissingExport() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, STOCK_TRACING);
        assertThat(actual.get("src/main/resources/application.yml")).as("annotations switched on")
                .contains("observations:\n    annotations:\n      enabled: true");
        assertThat(actual.get("build.gradle.kts")).as("aspectjweaver through the Boot 4 starter")
                .contains("implementation(\"org.springframework.boot:spring-boot-starter-aspectj\")");
        assertThat(actual.get("src/main/java/com/example/e2e/stock/StockTracker.java")).as("observed by its annotation now")
                .doesNotContain("ObservedContext");
        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("left open, no error, no scope")
                .contains("Observation observation in StockRouting.route is started by hand: stop() is not in a finally block");
        assertThat(findings).as("stopped in finally and scoped, but no error recorded")
                .contains("Observation observation in StockRouting.weigh is started by hand: no failure is recorded");
        assertThat(findings).as("done right, or observe()").doesNotContain("StockRouting.plan").doesNotContain("StockRouting.label");
        assertThat(findings).as("no endpoint").contains("Traces are exported nowhere");
        golden(EXPECTED.resolveSibling("expected-tracing-pack"), actual);

        // #96: logast's own output kept in the tree names the endpoint variables in its suggestion; it is no configuration,
        // so a rescan still reports the missing export (FINDINGS.txt / OUTPUT.txt from above, a saved JSON and SARIF scan)
        Path saved = tmp.resolve("app");
        Files.writeString(saved.resolve("scan.json"), run(saved, "scan", saved.toString(), "--classpath-file", CLASSPATH, "--format", "json"));
        Files.writeString(saved.resolve("logast.sarif"), run(saved, "scan", saved.toString(), "--classpath-file", CLASSPATH, "--format", "sarif"));
        assertThat(Files.readString(saved.resolve("FINDINGS.txt"))).contains("OTEL_EXPORTER_OTLP_ENDPOINT");
        assertThat(run(saved, "scan", saved.toString(), "--classpath-file", CLASSPATH)).as("rescan with the saved output in the tree")
                .contains("Traces are exported nowhere");

        // the tracing pack alone: the same checks
        Map<String, String> alone = migrate(tmp.resolve("tracing-only"), CLASSPATH, app -> {
            STOCK_TRACING.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [tracing]"));
        });
        assertThat(alone.get("src/main/resources/application.yml")).contains("observations:\n    annotations:\n      enabled: true");
        assertThat(alone.get("build.gradle.kts")).contains("spring-boot-starter-aspectj");
        assertThat(alone.get("src/main/java/com/example/e2e/stock/StockTracker.java")).doesNotContain("ObservedContext");
        assertThat(alone.get("FINDINGS.txt"))
                .contains("Observation observation in StockRouting.route is started by hand")
                .contains("Observation observation in StockRouting.weigh is started by hand")
                .doesNotContain("StockRouting.plan")
                .contains("Traces are exported nowhere");

        // with the annotations left inactive (the rule switched off), @Observed no longer counts as observing: an
        // entrypoint of the team's own annotation gets its ObservedContext; the ready listener does not (#272: one-shot)
        Map<String, String> inactive = migrate(tmp.resolve("annotations-inactive"), CLASSPATH, app -> {
            STOCK_TRACING.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [tracing]")
                    + "rules:\n  OBSERVED_ANNOTATION_INACTIVE:\n    enabled: false\n"
                    + "entrypoints:\n  extraAnnotations: [com.example.e2e.stock.StockTrigger]\n");
            Path dir = app.resolve("src/main/java/com/example/e2e/stock");
            Files.writeString(dir.resolve("StockTrigger.java"), """
                    package com.example.e2e.stock;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    @interface StockTrigger {
                    }
                    """);
            Files.writeString(dir.resolve("StockRecount.java"), """
                    package com.example.e2e.stock;

                    import io.micrometer.observation.annotation.Observed;
                    import org.springframework.stereotype.Component;

                    @Component
                    class StockRecount {
                        @StockTrigger
                        @Observed(name = "stock.recount")
                        void recount() {
                            System.out.println("recount");
                        }
                    }
                    """);
        });
        assertThat(inactive.get("build.gradle.kts")).doesNotContain("spring-boot-starter-aspectj");
        assertThat(inactive.get("src/main/java/com/example/e2e/stock/StockRecount.java"))
                .contains("ObservedContext.entrypoint(\"stock-recount.recount\")");
        assertThat(inactive.get("src/main/java/com/example/e2e/stock/StockTracker.java")).doesNotContain("ObservedContext");
    }

    /**
     * #19: per-method spans are opted in with {@code @Observed(name = ...)}, nothing new. logast makes Spring Boot process
     * the annotation (OBSERVED_ANNOTATION_INACTIVE: property and AspectJ starter), and then counts the annotated service
     * method and event listener as observed: no ObservedContext around them (ENTRYPOINT_NOT_OBSERVED, alreadyObserved) and
     * no second business timer (BUSINESS_EVENT_UNMEASURED), and no counter for the "completed" its observation already
     * counts (METRIC_OUTCOME_UNMEASURED missed the annotation and added one); a constant name is no dynamic span name
     * (SPAN_NAME_DYNAMIC).
     * The same with the tracing pack alone. Every file must equal e2e/expected-opt-in-spans.
     */
    @Test
    void observedOptsMethodsInToSpansWithoutASecondObservation() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, BERTH_OPT_IN_SPANS);
        assertThat(actual.get("src/main/resources/application.yml")).as("annotations switched on")
                .contains("observations:\n    annotations:\n      enabled: true");
        assertThat(actual.get("build.gradle.kts")).contains("implementation(\"org.springframework.boot:spring-boot-starter-aspectj\")");
        String service = actual.get("src/main/java/com/example/e2e/berth/BerthService.java");
        String ledger = actual.get("src/main/java/com/example/e2e/berth/BerthLedger.java");
        assertThat(between(service, "public void release", "public void assign")).as("@Observed method: no second observation")
                .doesNotContain("ObservedContext");
        assertThat(between(ledger, "public void onReleased(", "public void onInspectedNotify")).as("@Observed listeners: no second observation")
                .doesNotContain("ObservedContext")
                .as("nor a counter for the completion their observation counts").doesNotContain("BerthMetrics.");
        assertThat(ledger.substring(ledger.indexOf("public void onInspectedNotify"))).as("the listener without it gets its business timer")
                .contains("ObservedContext.entrypoint(");
        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("constant names are not dynamic").doesNotContainPattern("SPAN_NAME_DYNAMIC .*/berth/");
        assertThat(findings).as("their observation counts the completion: no outcome gap")
                .doesNotContain("BerthLedger.onReleased\n").doesNotContain("BerthLedger.onInspected\n");
        golden(EXPECTED.resolveSibling("expected-opt-in-spans"), actual);

        Map<String, String> alone = migrate(tmp.resolve("tracing-only"), CLASSPATH, withPacks(BERTH_OPT_IN_SPANS, "[tracing]", ""));
        assertThat(alone.get("src/main/resources/application.yml")).contains("observations:\n    annotations:\n      enabled: true");
        assertThat(alone.get("build.gradle.kts")).contains("spring-boot-starter-aspectj");
        assertThat(between(alone.get("src/main/java/com/example/e2e/berth/BerthService.java"), "public void release", "public void assign"))
                .doesNotContain("ObservedContext");
        assertThat(between(alone.get("src/main/java/com/example/e2e/berth/BerthLedger.java"), "public void onReleased(", "public void onInspectedNotify"))
                .doesNotContain("ObservedContext");
        assertThat(alone.get("FINDINGS.txt")).doesNotContainPattern("SPAN_NAME_DYNAMIC .*/berth/");
    }

    /**
     * #16: BusinessBaggage is copied in vendor mode only once the service's code uses it, with its Tracer wiring
     * (Micrometer Tracing is on the classpath): the result compiles. A service that does not use it gets neither.
     * A service vendored before it used the helper gets it on the next apply. Every file must equal
     * e2e/expected-business-baggage.
     */
    @Test
    void businessBaggageIsCopiedInVendorModeOnlyWhenUsed() throws IOException {
        Path used = tmp.resolve("app");
        Map<String, String> actual = migrate(used, CLASSPATH, TENANT_BAGGAGE);
        // the copied support classes are compiled (migrate does), not part of the snapshot
        Path support = used.resolve("src/main/java/com/example/e2e/logging");
        assertThat(support.resolve("BusinessBaggage.java")).exists();
        assertThat(Files.readString(support.resolve("BusinessBaggageConfiguration.java")))
                .contains("@Configuration(proxyBeanMethods = false)").doesNotContain("@AutoConfiguration");
        golden(EXPECTED.resolveSibling("expected-business-baggage"), actual);

        // vendored first, the helper used later: the next apply adds it
        Path later = tmp.resolve("later");
        migrate(later, CLASSPATH, app -> {
        });
        assertThat(later.resolve("src/main/java/com/example/e2e/logging/BusinessBaggage.java")).doesNotExist();
        TENANT_BAGGAGE.run(later);
        String out = run(later, "apply", later.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).doesNotContain("CHECK FAILED");
        assertThat(later.resolve("src/main/java/com/example/e2e/logging/BusinessBaggage.java")).exists();
        assertThat(later.resolve("src/main/java/com/example/e2e/logging/BusinessBaggageConfiguration.java")).exists();
        compile(later);
    }

    /**
     * #89: the tracing pack alone (snapshot e2e/expected-tracing-depth). An observation or span name built from an id,
     * and an id as a low-cardinality key value, give one timer series and span name per value (SPAN_NAME_DYNAMIC); a name
     * from a bounded value and an id as a high-cardinality key value do not. The console pattern of logback-spring.xml has
     * no trace id (TRACE_ID_NOT_LOGGED); the file pattern has. Also: with every pack, SETUP_LOGBACK_XML covers the file
     * instead; with the metrics pack alone, the inactive {@code @Observed} measures nothing, so the method's business
     * event gets its observation (BUSINESS_EVENT_UNMEASURED).
     */
    @Test
    void tracingPackFindsIdsInSpanNamesAndLogPatternsWithoutTheTraceId() throws IOException {
        Path tracingOnly = tmp.resolve("tracing-only");
        Map<String, String> alone = migrate(tracingOnly, CLASSPATH, withPacks(DISPATCH_TRACING, "[tracing]", ""));
        String findings = alone.get("FINDINGS.txt");
        assertThat(findings).as("name built from an id")
                .contains("Observation name built from dispatchId in DispatchPlanner.route")
                .contains("Span name built from dispatchId in DispatchPlanner.pick");
        assertThat(findings).as("an id (vocabulary key) as a low-cardinality key value")
                .contains("Low-cardinality key value 'order' is orderId in DispatchPlanner.load");
        assertThat(findings).as("bounded name, bounded key value, id as high-cardinality key value")
                .doesNotContain("DispatchPlanner.weigh").doesNotContain("'dispatch.lane'");
        assertThat(findings).as("console pattern without the trace id")
                .contains("logback-spring.xml logs with a pattern of its own without the trace id");
        golden(EXPECTED.resolveSibling("expected-tracing-depth"), alone);

        // both rules switched off: their findings go, nothing else changes (knock-out)
        Path yml = tracingOnly.resolve("logast.yml");
        Files.writeString(yml, Files.readString(yml) + "rules:\n  SPAN_NAME_DYNAMIC:\n    enabled: false\n"
                + "  TRACE_ID_NOT_LOGGED:\n    enabled: false\n");
        String off = run(tracingOnly, "scan", tracingOnly.toString(), "--classpath-file", CLASSPATH);
        assertThat(off).doesNotContain("SPAN_NAME_DYNAMIC").doesNotContain("TRACE_ID_NOT_LOGGED")
                .contains("ASYNC_CONTEXT_LOSS");

        // every pack: the logging pack's SETUP_LOGBACK_XML replaces the file, so no second finding for it
        Map<String, String> all = migrate(tmp.resolve("all"), CLASSPATH, DISPATCH_TRACING);
        assertThat(all.get("FINDINGS.txt")).contains("Observation name built from dispatchId in DispatchPlanner.route")
                .doesNotContain("TRACE_ID_NOT_LOGGED");
        assertThat(all.get("src/main/java/com/example/e2e/dispatch/DispatchPlanner.java")).as("@Observed switched on: measured")
                .doesNotContain("ObservedContext");

        // the metrics pack alone with the annotations left inactive: @Observed measures nothing, the business event gets
        // its observation (the metrics pack switches them on by itself: metricsPackSwitchesOnTimedAndCountedOnItsOwn)
        Map<String, String> metrics = migrate(tmp.resolve("metrics-only"), CLASSPATH, withPacks(DISPATCH_TRACING, "[metrics]",
                "rules:\n  OBSERVED_ANNOTATION_INACTIVE:\n    enabled: false\n"));
        assertThat(metrics.get("src/main/java/com/example/e2e/dispatch/DispatchPlanner.java"))
                .contains("ObservedContext.entrypoint(DispatchMetrics.DISPATCH_PLANNING)");
    }

    /**
     * #17: {@code SseEmitter.send} writes on the calling thread, so a broadcast to the emitters of every subscriber logs
     * with the sender's MDC and trace (no executor hop the TaskDecorator could carry). A line in such a loop that does not
     * name the subscriber cannot be matched to it (SSE_BROADCAST_CONTEXT): the forEach over the map (publish) and the loop
     * over its values (cancel; logging the emitter does not name anyone) are reported; the loop over the entries that logs
     * the key (delay) and the loop that logs nothing (heartbeat) are not. The onCompletion callback registered at subscribe
     * gets the subscriber's context (ASYNC_CONTEXT_LOSS, as before). STOMP: the inbound ChannelInterceptor's preSend and
     * the SimpMessagingTemplate broadcast are left alone (preSend runs on the sending thread before any hop; Boot routes
     * the channels' executors through applicationTaskExecutor, which the TaskDecorator decorates). Every file must equal
     * e2e/expected-sse-broadcast; the tracing pack alone reports the same; switched off, the findings go.
     */
    @Test
    void reportsBroadcastLinesThatDoNotNameTheSubscriber() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, DEPARTURE_FEED);
        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("forEach over the map and loop over its values: per-subscriber lines without the subscriber")
                .contains("SseEmitter.send to every subscriber in DepartureFeed.publish")
                .contains("SseEmitter.send to every subscriber in DepartureFeed.cancel")
                .as("the key logged, or nothing logged").doesNotContain("subscriber in DepartureFeed.delay")
                .doesNotContain("subscriber in DepartureFeed.heartbeat")
                .as("STOMP preSend runs before any hop: nothing to carry")
                .doesNotContainPattern("(SSE_BROADCAST_CONTEXT|ASYNC_CONTEXT_LOSS)\\s+\\S+StationInterceptor");
        assertThat(actual.get(DEPARTURE + "DepartureFeed.java")).as("the subscriber's callback carries its context")
                .contains("emitter.onCompletion(ContextPropagation.wrapRunnable(() -> emitters.remove(subscriberId)))");
        golden(EXPECTED.resolveSibling("expected-sse-broadcast"), actual);

        // the tracing pack alone reports the same broadcasts
        Path tracingOnly = tmp.resolve("tracing-only");
        Map<String, String> tracing = migrate(tracingOnly, CLASSPATH, withPacks(DEPARTURE_FEED, "[tracing]", ""));
        assertThat(tracing.get("FINDINGS.txt")).contains("SseEmitter.send to every subscriber in DepartureFeed.publish")
                .contains("SseEmitter.send to every subscriber in DepartureFeed.cancel");

        // switched off: its findings go (knock-out)
        Path yml = tracingOnly.resolve("logast.yml");
        Files.writeString(yml, Files.readString(yml) + "rules:\n  SSE_BROADCAST_CONTEXT:\n    enabled: false\n");
        assertThat(run(tracingOnly, "scan", tracingOnly.toString(), "--classpath-file", CLASSPATH))
                .doesNotContain("SSE_BROADCAST_CONTEXT").doesNotContain("SseEmitter.send to every subscriber");
    }

    /**
     * #95: {@code @Timed} / {@code @Counted} need the same switch as {@code @Observed}
     * (management.observations.annotations.enabled and aspectjweaver: MetricsAspectsAutoConfiguration, Boot 3.5 / 4.1).
     * The metrics pack alone switches them on (OBSERVED_ANNOTATION_INACTIVE belongs to both packs), so the annotated
     * methods count as measured and get no observation of their own. Every file must equal
     * e2e/expected-metrics-annotations. With the rule switched off they stay inactive and measure nothing: the business
     * events get their observation (BUSINESS_EVENT_UNMEASURED). With both packs, one order switches them on.
     */
    @Test
    void metricsPackSwitchesOnTimedAndCountedOnItsOwn() throws IOException {
        Path before = tmp.resolve("scan-first");
        copy(BEFORE, before);
        withPacks(SHELF_METERS, "[metrics]", "").run(before);
        assertThat(run(before, "scan", before.toString(), "--classpath-file", CLASSPATH)).as("what the order says")
                .contains("@Timed / @Counted do nothing without management.observations.annotations.enabled: true and "
                        + "aspectjweaver: the annotated methods run without a timer or counter");
        Map<String, String> actual = migrate(tmp.resolve("metrics-only"), CLASSPATH, withPacks(SHELF_METERS, "[metrics]", ""));
        assertThat(actual.get("src/main/resources/application.yml")).as("annotations switched on by the metrics pack")
                .contains("observations:\n    annotations:\n      enabled: true");
        assertThat(actual.get("build.gradle.kts")).as("aspectjweaver through the Boot 4 starter")
                .contains("implementation(\"org.springframework.boot:spring-boot-starter-aspectj\")");
        assertThat(actual.get("src/main/java/com/example/e2e/shelf/ShelfKeeper.java")).as("measured by @Timed / @Counted")
                .doesNotContain("ObservedContext");
        assertThat(actual.get("OUTPUT.txt")).contains("OBA-");
        golden(EXPECTED.resolveSibling("expected-metrics-annotations"), actual);

        // left inactive: the annotations measure nothing
        Map<String, String> inactive = migrate(tmp.resolve("inactive"), CLASSPATH, withPacks(SHELF_METERS, "[metrics]",
                "rules:\n  OBSERVED_ANNOTATION_INACTIVE:\n    enabled: false\n"));
        assertThat(inactive.get("build.gradle.kts")).doesNotContain("spring-boot-starter-aspectj");
        assertThat(inactive.get("src/main/java/com/example/e2e/shelf/ShelfKeeper.java"))
                .contains("ObservedContext.entrypoint(ShelfMetrics.SHELF_RESTOCK)")
                .contains("ObservedContext.entrypoint(ShelfMetrics.SHELF_INSPECTION)");

        // both packs: one order switches them on, nothing is edited twice
        Map<String, String> both = migrate(tmp.resolve("both"), CLASSPATH, withPacks(SHELF_METERS, "[tracing, metrics]", ""));
        assertThat(both.get("src/main/resources/application.yml").split("annotations:", -1)).hasSize(2);
        assertThat(both.get("build.gradle.kts").split("spring-boot-starter-aspectj", -1)).hasSize(2);
        assertThat(both.get("src/main/java/com/example/e2e/shelf/ShelfKeeper.java")).doesNotContain("ObservedContext");
    }

    /**
     * #240: with {@code entrypoints.includeMain}, a command-line tool's {@code main} is a run like a CommandLineRunner:
     * a silent one gets its started and completed lines (JOB_OUTCOME_MISSING), not neither.
     */
    @Test
    void aSilentMainGetsItsLifecycleLinesWithIncludeMain() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml) + "entrypoints:\n  includeMain: true\n");
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/tool"));
            Files.writeString(dir.resolve("LedgerRebuildTool.java"), """
                    package com.example.e2e.tool;

                    /** Rebuilds the pledge ledger once, from the command line. */
                    public class LedgerRebuildTool {
                        public static void main(String[] args) {
                            rebuild(args.length > 0 ? args[0] : "all");
                        }

                        static void rebuild(String scope) {
                        }
                    }
                    """);
        });
        assertThat(actual.get("src/main/java/com/example/e2e/tool/LedgerRebuildTool.java"))
                .as("#240: its started line; the outcome is the observation wrapper's runtime line, as for any wrapped run")
                .contains("log.info(\"Ledger rebuild tool started\")").contains("ObservedContext.entrypoint(");
    }

    /**
     * #232: Quartz jobs are entrypoints, found as the export finds them: {@code execute} of a Job and
     * {@code executeInternal} of a QuartzJobBean. Quartz observes nothing, so each is wrapped in an ObservedContext.
     * #233: its MDC carries the JobDetail's name and the JobDataMap keys it reads (a literal, a constant). #234: the job
     * continues a trace carried in its data; in a chain it keeps its own trace in its context, and the JobListener's
     * triggerJob passes that on, so the chain is one trace; a job starting another passes the current trace.
     */
    @Test
    void quartzJobsAreTracedRunsWithTheirJobNameAndDataInMdc() throws IOException {
        String classpath = libraryClasspath("quartz", QUARTZ_STUBS).toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, QUARTZ_JOBS);
        assertThat(actual.get(".logast/decisions/traffic.yaml")).as("#232: both jobs are entrypoints")
                .contains("\"quartz PledgeSweepJob.execute\"").contains("\"quartz PledgeReportJob.executeInternal\"");
        assertThat(actual.get(SWEEP + "PledgeSweepJob.java")).as("#232 wrapped; #233 job name and data key in MDC; #234 continues a carried trace")
                .contains("ObservedContext.entrypoint(")
                .contains(".remoteParent(TraceContextEnv.carrier(context.getMergedJobDataMap()))")
                .contains(".mdc(\"jobName\", context.getJobDetail().getKey().getName())")
                .contains(".mdc(\"region\", context.getMergedJobDataMap().get(\"region\"))")
                .as("#234: in a chain the job keeps its trace for the listener").contains("context.put(TraceContextEnv.KEY, TraceContextEnv.current());")
                .as("#234: the job it starts gets the current trace").contains("next.putAll(TraceContextEnv.current());");
        assertThat(actual.get(SWEEP + "PledgeReportJob.java")).as("#233: a key read through a variable and a constant")
                .contains(".mdc(\"days\", context.getMergedJobDataMap().get(\"days\"))");
        assertThat(actual.get(SWEEP + "PledgeChainListener.java")).as("#234: the finished job's trace goes to the next step")
                .contains("triggerJob(new JobKey(\"pledgeReport\"), new JobDataMap(TraceContextEnv.from(context.get(TraceContextEnv.KEY))))");
        golden(EXPECTED.resolveSibling("expected-quartz-jobs"), actual);
    }

    /**
     * #15: entrypoints that are not annotated controllers or Kafka/JMS/Rabbit listeners. A Spring Batch {@code Tasklet}
     * (one run per step: started/outcome lines) and item processor (per item: MDC of the order) are not observed on
     * Batch 5 without {@code @EnableBatchProcessing} or BatchObservabilityBeanPostProcessor: ObservedContext. Each
     * {@code @SqsListener} message is observed only with spring.cloud.aws.sqs.observation-enabled, a batch never:
     * ObservedContext. The handlers of the Spring Cloud Stream functions spring.cloud.function.definition names
     * (orderIntake, pledgeNormalizer; not pledgeArchive or the Supplier) are observed by Stream: MDC and entry line
     * only. The handlers of MVC router functions are HTTP endpoints with their paths (observed by Spring MVC). All
     * appear in traffic.yaml. Every file must equal e2e/expected-entrypoint-kinds; tracing alone and logging alone
     * each do their part; with the observation switched on (property, {@code @EnableBatchProcessing}) nothing wraps.
     * #99: an observed step, item, SQS message or Stream handler whose lifecycle line names a vocabulary term ("Order desk
     * completed") gets no second timer (BUSINESS_EVENT_UNMEASURED); an event listener without a rate (OrderLedger) gets no
     * outcome line (#312) and so no timer, decided the same in pass 1 and on the rescan.
     */
    @Test
    void seesBatchStepsSqsListenersStreamFunctionsAndRouterFunctions() throws IOException {
        String classpath = libraryClasspath("entrypoint-libraries", ENTRYPOINT_LIBRARY_STUBS).toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, INTAKE_ENTRYPOINTS);
        assertThat(actual.get(".logast/decisions/traffic.yaml")).as("every new kind is an entrypoint")
                .contains("\"tasklet PledgeImportTasklet.execute\"")
                .contains("\"item processor OrderLineProcessor.process\"")
                .contains("\"@SqsListener pledge-requests\"").contains("\"@SqsListener pledge-bulk\"")
                .contains("\"stream orderIntake-in-0\"").contains("\"stream pledgeNormalizer-in-0\"")
                .doesNotContain("pledgeArchive").doesNotContain("heartbeat")
                .contains("\"GET /pledge-routes/{pledgeId}\"").contains("\"POST /pledge-routes\"")
                .contains("\"DELETE /pledge-routes/{pledgeId}\"").contains("\"PUT /pledge-routes/{pledgeId}\"");
        assertThat(actual.get(INTAKE + "PledgeImportTasklet.java")).as("Batch 5 without observability: the step run is wrapped")
                .contains("ObservedContext.entrypoint(IntakeMetrics.PLEDGE_IMPORT_TASKLET_EXECUTE)");
        assertThat(actual.get(INTAKE + "OrderLineProcessor.java")).as("per item, with the order's MDC")
                .contains("ObservedContext.entrypoint(IntakeMetrics.ORDER_LINE_PROCESSOR_PROCESS)").contains(".mdc(\"orderId\", order.id())");
        assertThat(actual.get(INTAKE + "PledgeQueueListener.java")).as("SQS observation off by default; batches never")
                .contains("ObservedContext.entrypoint(IntakeMetrics.PLEDGE_QUEUE_LISTENER_ON_REQUEST)")
                .contains("ObservedContext.entrypoint(IntakeMetrics.PLEDGE_QUEUE_LISTENER_ON_BULK)");
        assertThat(actual.get(".logast/reports/apply-trace.txt")).as("#99: Stream times \"Order desk completed\": no second timer")
                .doesNotContainPattern("BUSINESS_EVENT_UNMEASURED \\S+ \\S+/intake/(OrderDesk|PledgeQueueListener|PledgeImportTasklet|OrderLineProcessor)");
        assertThat(actual.get(INTAKE + "OrderLedger.java")).as("#99, #312: an event listener without a rate gets no outcome "
                        + "line, so no business event to time: its MDC only, decided the same in pass 1 and on the rescan")
                .contains("try (var mdc = MdcScope.of(\"orderId\", order.id())) {")
                .doesNotContain("ObservedContext");
        assertThat(actual.get(INTAKE + "OrderDesk.java")).as("observed by Spring Cloud Stream: MDC only")
                .doesNotContain("ObservedContext").contains("MdcScope.of(\"orderId\", order.id())");
        assertThat(actual.get(INTAKE + "CodeNormalizer.java")).as("bound: MDC; pledgeArchive is not bound")
                .contains("MdcScope.of(\"pledgeId\", pledgeId)").containsOnlyOnce("MdcScope.of");
        assertThat(actual.get(INTAKE + "PledgeRouteHandler.java")).as("observed by Spring MVC: no wrapper")
                .doesNotContain("ObservedContext");
        golden(EXPECTED.resolveSibling("expected-entrypoint-kinds"), actual);

        // the tracing pack alone: the wrappers, no MDC scopes or lines (the logging pack's)
        Map<String, String> tracing = migrate(tmp.resolve("tracing-only"), classpath, withPacks(INTAKE_ENTRYPOINTS, "[tracing]", ""));
        assertThat(tracing.get(INTAKE + "PledgeImportTasklet.java")).contains("ObservedContext.entrypoint(\"pledge-import-tasklet.execute\")");
        assertThat(tracing.get(INTAKE + "PledgeQueueListener.java")).contains("ObservedContext.entrypoint(\"pledge-queue-listener.on-bulk\")");
        assertThat(tracing.get(INTAKE + "OrderDesk.java")).doesNotContain("MdcScope").doesNotContain("ObservedContext");

        // the logging pack alone: MDC scopes for every kind, no ObservedContext
        Map<String, String> logging = migrate(tmp.resolve("logging-only"), classpath, withPacks(INTAKE_ENTRYPOINTS, "[logging]", ""));
        assertThat(logging.get(INTAKE + "OrderDesk.java")).contains("MdcScope.of(\"orderId\", order.id())");
        assertThat(logging.get(INTAKE + "OrderLineProcessor.java")).contains("MdcScope.of(\"orderId\", order.id())")
                .doesNotContain("ObservedContext");
        assertThat(logging.get(INTAKE + "PledgeQueueListener.java")).contains("MdcScope.of(\"pledgeId\", pledgeId)")
                .doesNotContain("ObservedContext");

        // observation switched on: SQS by its property (a batch still is not observed), Batch by @EnableBatchProcessing
        Map<String, String> observed = migrate(tmp.resolve("observed"), classpath, app -> {
            INTAKE_ENTRYPOINTS.run(app);
            Path yml = app.resolve("src/main/resources/application.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("  cloud:\n", "  cloud:\n    aws:\n      sqs:\n        observation-enabled: true\n"));
            Files.writeString(app.resolve(INTAKE + "BatchSetup.java"), """
                    package com.example.e2e.intake;

                    import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
                    import org.springframework.context.annotation.Configuration;

                    @Configuration
                    @EnableBatchProcessing
                    public class BatchSetup {
                    }
                    """);
        });
        // #99: every pack, so the observed step, item and SQS message log vocabulary-named lifecycle lines ("Pledge
        // import tasklet started"): the framework's observation times them, no second timer (BUSINESS_EVENT_UNMEASURED)
        assertThat(observed.get(INTAKE + "PledgeImportTasklet.java")).doesNotContain("ObservedContext");
        assertThat(observed.get(INTAKE + "OrderLineProcessor.java")).doesNotContain("ObservedContext");
        assertThat(observed.get(INTAKE + "PledgeQueueListener.java"))
                .doesNotContain("ObservedContext.entrypoint(IntakeMetrics.PLEDGE_QUEUE_LISTENER_ON_REQUEST)")
                .as("only the batch listener, which SQS never observes, is wrapped")
                .containsOnlyOnce("ObservedContext.entrypoint(").contains("ObservedContext.entrypoint(IntakeMetrics.PLEDGE_QUEUE_LISTENER_ON_BULK)");
        assertThat(observed.get(".logast/reports/apply-trace.txt")).as("no second timer on an observed handler")
                .doesNotContainPattern("BUSINESS_EVENT_UNMEASURED \\S+ \\S+/intake/(OrderDesk|PledgeQueueListener|PledgeImportTasklet|OrderLineProcessor)");
    }

    /**
     * #15: Redis pub/sub, Spring Integration and gRPC entrypoints. A Redis {@code MessageListener} and the methods a
     * {@code MessageListenerAdapter} delegates to (a literal name, a constant, the default handleMessage) are not observed
     * by Spring Data Redis: ObservedContext; an adapter whose method name comes from a property is reported. A
     * {@code @ServiceActivator} method is observed only when Spring Integration's observation patterns match it (none by
     * default): ObservedContext; a {@code @Bean @ServiceActivator} is not a handler. The unary and server-streaming
     * methods of a gRPC service are observed by Spring gRPC: MDC and lines only (the flow logs; the pledgeId MDC
     * comes from the protobuf request's getter, as it does from a record payload's accessor at the second
     * {@code @ServiceActivator}); with its observation switched off, the
     * method that completes in its body is wrapped and the one that completes later on another thread is reported.
     * Client streaming (returns the request observer) is not an entrypoint. Every file must equal
     * e2e/expected-relay-entrypoints; tracing alone does its part.
     */
    @Test
    void seesRedisListenersServiceActivatorsAndGrpcServices() throws IOException {
        String classpath = libraryClasspath("relay-libraries", RELAY_LIBRARY_STUBS).toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, RELAY_ENTRYPOINTS);
        assertThat(actual.get(".logast/decisions/traffic.yaml")).as("every new kind is an entrypoint")
                .contains("\"redis PledgeChannelListener.onMessage\"").contains("\"redis PledgeRelay.onPledge\"")
                .contains("\"redis PledgeRelay.onRefund\"").contains("\"redis PledgeRelay.handleMessage\"")
                .contains("\"@ServiceActivator pledgeRequests\"").contains("\"@ServiceActivator voucherRequests\"")
                .doesNotContain("voucherAudits").doesNotContain("voucherAuditHandler")
                .contains("\"grpc PledgeGrpcService.lookup\"").contains("\"grpc PledgeGrpcService.watch\"")
                .doesNotContain("PledgeGrpcService.upload");
        assertThat(actual.get(RELAY + "PledgeChannelListener.java")).as("Redis pub/sub is not observed")
                .contains("ObservedContext.entrypoint(");
        assertThat(actual.get(RELAY + "PledgeRelay.java")).as("each adapter delegate, with its MDC")
                .contains("ObservedContext.entrypoint(RelayMetrics.PLEDGE_RELAY_ON_PLEDGE)").contains(".mdc(\"pledgeId\", pledgeId)")
                .contains("ObservedContext.entrypoint(RelayMetrics.PLEDGE_RELAY_ON_REFUND)")
                .contains("ObservedContext.entrypoint(RelayMetrics.PLEDGE_RELAY_HANDLE_MESSAGE)");
        assertThat(actual.get("FINDINGS.txt")).as("an adapter method from a property is reported")
                .contains("MessageListenerAdapter for PledgeRelay: the handler Redis calls is not known");
        assertThat(actual.get(RELAY + "PledgeActivator.java")).as("Spring Integration observes nothing by default; a record "
                        + "payload's accessor is the MDC value").contains("ObservedContext.entrypoint(")
                .contains(".mdc(\"pledgeId\", command.pledgeId())").doesNotContain(".mdc(\"quantity\"");
        assertThat(actual.get(RELAY + "PledgeGrpcService.java")).as("observed by Spring gRPC: no wrapper (its flow logs), the "
                        + "MDC scope from the protobuf request's getter").doesNotContain("ObservedContext")
                .contains("    public void lookup(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {\n"
                        + "        try (var mdc = MdcScope.of(\"pledgeId\", request.getPledgeId())) {\n");
        assertThat(scoped("expected-relay-entrypoints", actual).get("FINDINGS.txt")).as("#239: no user is behind a pub/sub "
                + "or integration message: its audit records are not asked for one")
                .doesNotContain("AUDIT_RECORD_INCOMPLETE src/main/java/com/example/e2e/relay/");
        assertThat(actual.get(RELAY + "RelayLog.java")).as("RedisMessageListenerContainer logs a listener's exception: the "
                + "logged-and-rethrown line goes").doesNotContain("Relay forward failed");
        String lifecycle = run(tmp.resolve("app"), "explain", "lifecycle", tmp.resolve("app").toString(), "--classpath-file", classpath);
        assertThat(lifecycle.indexOf("grpc PledgeGrpcService.watch")).as("gRPC: the call's status is its outcome, like HTTP:\n" + lifecycle)
                .isGreaterThan(lifecycle.indexOf("http (")).isLessThan(lifecycle.indexOf("message ("));
        golden(EXPECTED.resolveSibling("expected-relay-entrypoints"), actual);

        // the tracing pack alone: the wrappers, no MDC scopes or lines
        Map<String, String> tracing = migrate(tmp.resolve("tracing-only"), classpath, withPacks(RELAY_ENTRYPOINTS, "[tracing]", ""));
        assertThat(tracing.get(RELAY + "PledgeRelay.java")).contains("ObservedContext.entrypoint(\"pledge-relay.on-pledge\")")
                .doesNotContain("MdcScope");
        assertThat(tracing.get(RELAY + "PledgeActivator.java")).contains("ObservedContext.entrypoint(\"pledge-activator.allot\")");
        assertThat(tracing.get(RELAY + "PledgeGrpcService.java")).doesNotContain("ObservedContext").doesNotContain("MdcScope");

        // Spring Integration observes pledgeActivator's handler by its pattern; Spring gRPC observation switched off
        Map<String, String> switched = migrate(tmp.resolve("switched"), classpath, app -> {
            RELAY_ENTRYPOINTS.run(app);
            Path yml = app.resolve("src/main/resources/application.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("spring:\n", """
                    spring:
                      integration:
                        management:
                          observation-patterns: "!voucher*, pledgeActivator.*"
                      grpc:
                        server:
                          observation:
                            enabled: false
                    """));
        });
        assertThat(switched.get(RELAY + "PledgeActivator.java")).doesNotContain("ObservedContext");
        assertThat(switched.get(RELAY + "VoucherActivator.java")).contains("ObservedContext.entrypoint(");
        assertThat(switched.get(RELAY + "PledgeGrpcService.java")).as("only the call that completes in its body is wrapped")
                .containsOnlyOnce("ObservedContext.entrypoint(").contains("ObservedContext.entrypoint(RelayMetrics.PLEDGE_GRPC_SERVICE_LOOKUP)");
        assertThat(switched.get("FINDINGS.txt")).contains("grpc PledgeGrpcService.watch is not observed");
    }

    /**
     * #14: Spring WebFlux. The annotated controller's methods and the handlers of WebFlux router functions are HTTP
     * entrypoints (traffic.yaml), observed by WebFlux's server observation: no wrapper, and no MdcScope around a Mono
     * (it would end before the pipeline runs): the pledgeId MDC is a report (MISSING_DOMAIN_MDC) naming the Reactor
     * Context route. Reactor restores the trace in its operators only with automatic context propagation
     * (REACTIVE_CONTEXT_LOSS): the e2e classpath has no Spring Boot ReactorAutoConfiguration (Boot 4 without
     * spring-boot-reactor), so spring.reactor.context-propagation would do nothing and the hook goes first into main; with
     * it on the classpath (stand-in jar) the property is set instead. An unfiltered onErrorResume to a fallback is the
     * Reactor form of CATCH_ALL_DEFAULT. Every file must equal e2e/expected-reactive; tracing alone and logging alone each
     * switch propagation on; without context-propagation on the classpath the finding names it.
     */
    @Test
    void seesWebFluxControllersAndRouterFunctionsAndSetsUpContextPropagation() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, REACTIVE_ENTRYPOINTS);
        assertThat(actual.get(".logast/decisions/traffic.yaml")).as("annotated WebFlux controllers and WebFlux router handlers are entrypoints")
                .contains("\"GET /reactive-pledges/{pledgeId}\"").contains("\"GET /reactive-routes/{pledgeId}\"")
                .contains("\"POST /reactive-routes\"").contains("\"DELETE /reactive-routes/{pledgeId}\"");
        assertThat(actual.get(MAIN_CLASS)).as("Boot 4 without spring-boot-reactor: the hook, first in main")
                .contains("import reactor.core.publisher.Hooks;")
                .contains("    public static void main(String[] args) {\n        Hooks.enableAutomaticContextPropagation();\n");
        assertThat(actual.get("src/main/resources/application.yml")).doesNotContain("reactor");
        assertThat(actual.get(REACTIVE + "ReactivePledgeController.java")).as("no scope or wrapper around a Mono")
                .doesNotContain("MdcScope").doesNotContain("ObservedContext");
        assertThat(actual.get("FINDINGS.txt")).as("the pledgeId MDC is a report on the reactive entrypoints")
                .contains("MISSING_DOMAIN_MDC  src/main/java/com/example/e2e/reactive/ReactivePledgeController.java:26")
                .contains("pledgeId not in MDC for ReactivePledgeController.show")
                .as("onErrorResume to a fallback").contains("onErrorResume(e -> Mono.just(\"unknown\")) turns every error")
                .as("switched on: no finding left").doesNotContain("  REACTIVE_CONTEXT_LOSS  ");
        golden(EXPECTED.resolveSibling("expected-reactive"), actual);

        // Spring Boot's ReactorAutoConfiguration on the classpath (Boot 4's spring-boot-reactor): the property does it
        String boot = libraryClasspath("reactor-autoconfiguration", Map.of(
                "org/springframework/boot/reactor/autoconfigure/ReactorAutoConfiguration.java", """
                        package org.springframework.boot.reactor.autoconfigure;

                        public final class ReactorAutoConfiguration {
                        }
                        """)).toString();
        Map<String, String> property = migrate(tmp.resolve("property"), boot, REACTIVE_ENTRYPOINTS);
        assertThat(property.get("src/main/resources/application.yml")).contains("  reactor:\n    context-propagation: auto\n");
        assertThat(property.get(MAIN_CLASS)).doesNotContain("Hooks");

        // each pack on its own switches it on: the trace (tracing) and the trace ids in log lines (logging)
        for (String pack : List.of("tracing", "logging")) {
            Map<String, String> alone = migrate(tmp.resolve(pack + "-only"), CLASSPATH, withPacks(REACTIVE_ENTRYPOINTS, "[" + pack + "]", ""));
            assertThat(alone.get(MAIN_CLASS)).as(pack + " alone").contains("Hooks.enableAutomaticContextPropagation();");
        }

        // without io.micrometer:context-propagation Reactor restores nothing, hook or not: the finding says so
        Path missing = tmp.resolve("no-context-propagation");
        copy(BEFORE, missing);
        REACTIVE_ENTRYPOINTS.run(missing);
        Path cp = tmp.resolve("classpath-no-context-propagation.txt");
        Files.write(cp, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.contains("context-propagation")).toList());
        assertThat(run(missing, "scan", missing.toString(), "--classpath-file", cp.toString()))
                .contains("REACTIVE_CONTEXT_LOSS").contains("io.micrometer:context-propagation is not on the classpath");
    }

    /**
     * #102: the errors pack on a WebFlux-only service (spring-webflux without spring-webmvc: Spring Boot runs it as a
     * reactive web application). PROBLEM_DETAILS_DISABLED names spring.webflux.problemdetails.enabled and is satisfied by
     * it or by an advice extending WebFlux's ResponseEntityExceptionHandler (from the sources or a library); the catch-all
     * answering 500 takes the WebExchangeBindException of a failed @Valid (CLIENT_ERROR_AS_SERVER_ERROR, REQUEST_NOT_VALIDATED
     * name it; a handler for it settles it); ERROR_HANDLER_STATUS_OK looks into Mono&lt;T&gt; (a Mono&lt;ProblemDetail&gt;
     * carries its status, a Mono&lt;CrateAnswer&gt; does not) and leaves a handler that sets the status on the reactive
     * ServerHttpResponse alone; ERROR_RESPONSE_UNTRACED is a report (logging-support's ProblemTraceId is Spring MVC only),
     * so no support class is copied for it. Every file must equal e2e/expected-webflux-errors; the errors pack alone gives
     * the same findings; on the shared classpath (MVC and WebFlux) the MVC names stay.
     */
    @Test
    void errorsPackOnAWebFluxOnlyServiceUsesTheReactiveNames() throws IOException {
        String webflux = withoutWebMvc(Path.of(CLASSPATH), tmp.resolve("classpath-webflux.txt")).toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), webflux, WEBFLUX_ERRORS);
        String findings = actual.get("FINDINGS.txt");
        assertWebFluxErrorFindings(findings);
        assertThat(actual.get("src/main/java/com/example/e2e/crate/CrateErrors.java")).as("the catch-all logs the exception")
                .contains("log.error(\"Request failed unexpectedly\", e);");
        Path support = tmp.resolve("app/src/main/java/com/example/e2e/logging");
        assertThat(support.resolve("ProblemTraceId.java")).as("not the Spring MVC advice").doesNotExist();
        assertThat(actual.get("src/main/resources/application.yml")).as("#291: proposed, not switched on").doesNotContain("problem-trace-id");
        golden(EXPECTED.resolveSibling("expected-webflux-errors"), actual);

        // the errors pack alone: the same findings, a compiling and settled result; the trace id class and both properties
        Map<String, String> alone = migrate(tmp.resolve("errors-only"), webflux, withPacks(WEBFLUX_ERRORS, "[errors]", ""));
        assertWebFluxErrorFindings(alone.get("FINDINGS.txt"));
        Path aloneSupport = tmp.resolve("errors-only/src/main/java/com/example/e2e/logging");
        assertThat(aloneSupport.resolve("ReactiveProblemTraceId.java")).as("#291: nothing switched on, nothing copied for it").doesNotExist();
        assertThat(aloneSupport.resolve("ProblemTraceId.java")).doesNotExist();
        assertThat(alone.get("src/main/resources/application.yml")).doesNotContain("problem-trace-id");

        // what settles each finding on WebFlux: the property, WebFlux's ResponseEntityExceptionHandler, a handler for
        // WebExchangeBindException
        Path property = tmp.resolve("property");
        copy(BEFORE, property);
        WEBFLUX_ERRORS.run(property);
        Path yml = property.resolve("src/main/resources/application.yml");
        Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^spring:\n", "spring:\n  webflux:\n    problemdetails:\n      enabled: true\n"));
        assertThat(Files.readString(yml)).contains("problemdetails");
        assertThat(run(property, "scan", property.toString(), "--classpath-file", webflux)).doesNotContain("PROBLEM_DETAILS_DISABLED");

        Path advice = tmp.resolve("advice");
        copy(BEFORE, advice);
        WEBFLUX_ERRORS.run(advice);
        Files.writeString(advice.resolve("src/main/java/com/example/e2e/crate/CrateFrameworkErrors.java"), """
                package com.example.e2e.crate;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import org.springframework.web.reactive.result.method.annotation.ResponseEntityExceptionHandler;

                @RestControllerAdvice
                public class CrateFrameworkErrors extends ResponseEntityExceptionHandler {
                    @ExceptionHandler(IllegalStateException.class)
                    ProblemDetail conflict(IllegalStateException e) {
                        return ProblemDetail.forStatus(HttpStatus.CONFLICT);
                    }
                }
                """);
        assertThat(run(advice, "scan", advice.toString(), "--classpath-file", webflux)).doesNotContain("PROBLEM_DETAILS_DISABLED")
                .doesNotContain("also takes the validation failures");

        Path mapped = tmp.resolve("mapped");
        copy(BEFORE, mapped);
        WEBFLUX_ERRORS.run(mapped);
        Files.writeString(mapped.resolve("src/main/java/com/example/e2e/crate/CrateValidationErrors.java"), """
                package com.example.e2e.crate;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import org.springframework.web.bind.support.WebExchangeBindException;

                @RestControllerAdvice
                public class CrateValidationErrors {
                    @ExceptionHandler(WebExchangeBindException.class)
                    ProblemDetail invalid(WebExchangeBindException e) {
                        return ProblemDetail.forStatus(HttpStatus.BAD_REQUEST);
                    }
                }
                """);
        assertThat(run(mapped, "scan", mapped.toString(), "--classpath-file", webflux)).doesNotContain("also takes the validation failures");

        // Spring MVC and WebFlux both on the classpath: Spring Boot runs Spring MVC, the MVC names stay
        Path both = tmp.resolve("both");
        copy(BEFORE, both);
        WEBFLUX_ERRORS.run(both);
        assertThat(run(both, "scan", both.toString(), "--classpath-file", CLASSPATH))
                .contains("Set spring.mvc.problemdetails.enabled: true").doesNotContain("spring.webflux.problemdetails")
                .contains("Map MethodArgumentNotValidException to 400").doesNotContain("WebExchangeBindException");

        // a library's advice extending WebFlux's ResponseEntityExceptionHandler answers the framework errors too (#52)
        Path library = tmp.resolve("library");
        copy(BEFORE, library);
        WEBFLUX_ERRORS.run(library);
        Path libraryCp = withoutWebMvc(libraryClasspath("reactive-errors-library", Map.of(
                "org/orchardlib/reactive/PlatformErrors.java", """
                        package org.orchardlib.reactive;

                        import org.springframework.web.bind.annotation.RestControllerAdvice;
                        import org.springframework.web.reactive.result.method.annotation.ResponseEntityExceptionHandler;

                        @RestControllerAdvice
                        public class PlatformErrors extends ResponseEntityExceptionHandler {
                        }
                        """)), tmp.resolve("classpath-webflux-library.txt"));
        assertThat(run(library, "scan", library.toString(), "--classpath-file", libraryCp.toString()))
                .doesNotContain("PROBLEM_DETAILS_DISABLED").doesNotContain("also takes the validation failures");
    }

    /**
     * #51: API-first controllers. The request mappings sit on an interface the controller implements, the class-level
     * {@code @RequestMapping} too, and the paths come from {@code static final String} constants and their
     * concatenation: Spring finds mapping annotations through the type hierarchy, so these are HTTP entrypoints with
     * their real paths (traffic.yaml, audit.actions.http, the entry MDC). A non-controller implementing the same
     * interface stays no endpoint. Every file must equal e2e/expected-mapped-interface.
     */
    @Test
    void seesRequestMappingsOnInterfacesAndConstantPaths() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("vocabulary:\n", """
                    audit:
                      actions:
                        - http: "POST /lockers/*/open"
                    vocabulary:
                      locker:
                        mdc:
                          key: lockerId
                          sources:
                            params: [lockerId]
                    """));
            Path dir = app.resolve("src/main/java/com/example/e2e/locker");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("LockerPaths.java"), """
                    package com.example.e2e.locker;

                    public final class LockerPaths {
                        public static final String BASE = "/lockers";
                        public static final String LOCKER = "/{lockerId}";
                        public static final String OPEN = LOCKER + "/open";

                        private LockerPaths() {
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LockerApi.java"), """
                    package com.example.e2e.locker;

                    import org.springframework.web.bind.annotation.GetMapping;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestMapping;

                    @RequestMapping(LockerPaths.BASE)
                    public interface LockerApi {
                        @GetMapping(LockerPaths.LOCKER)
                        String status(@PathVariable("lockerId") String lockerId);

                        @PostMapping(path = LockerPaths.OPEN)
                        String open(@PathVariable("lockerId") String lockerId);
                    }
                    """);
            Files.writeString(dir.resolve("LockerController.java"), """
                    package com.example.e2e.locker;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.web.bind.annotation.GetMapping;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    public class LockerController implements LockerApi {
                        private static final Logger log = LoggerFactory.getLogger(LockerController.class);

                        @Override
                        public String status(String lockerId) {
                            log.debug("Locker status requested");
                            return "closed";
                        }

                        @Override
                        public String open(String lockerId) {
                            log.debug("Locker opened");
                            return "open";
                        }

                        @GetMapping("/" + "free")
                        public int free() {
                            return 3;
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LockerStub.java"), """
                    package com.example.e2e.locker;

                    import org.springframework.stereotype.Component;

                    /** Implements the mapped interface without being a controller (a client stub): no endpoint. */
                    @Component
                    public class LockerStub implements LockerApi {
                        @Override
                        public String status(String lockerId) {
                            return "unknown";
                        }

                        @Override
                        public String open(String lockerId) {
                            return "unknown";
                        }
                    }
                    """);
        });

        String traffic = actual.get(".logast/decisions/traffic.yaml");
        assertThat(traffic).as("a class that is not a controller serves no mapping").doesNotContain("LockerStub")
                .as("the mapped interface methods are entrypoints, with the paths their constants spell")
                .contains("\"GET /lockers/{lockerId}\":").contains("\"POST /lockers/{lockerId}/open\":")
                .as("the interface's class-level mapping applies to the controller's own mapping")
                .contains("\"GET /lockers/free\":");
        golden(EXPECTED.resolveSibling("expected-mapped-interface"), actual);
    }

    /**
     * #51, the rest of it: a controller implementing a mapped interface from a library jar (read from the class
     * file, a composed mapping annotation there too; the controller marked through the jar's meta-annotation), one
     * implementing an interface in generated sources under build/generated (compiled with the sources for
     * its types, never analysed or edited), a controller marked through a source meta-annotation that also carries the
     * class-level mapping, composed mapping annotations from source and from the jar, and path arrays (every path is a
     * label: traffic.yaml lists each, an audit glob matching the second path counts). Every file must equal
     * e2e/expected-mapping-sources.
     */
    @Test
    void seesMappingsFromJarsGeneratedSourcesMetaAnnotationsAndPathArrays() throws IOException {
        String classpath = libraryClasspath("shelf-api", SHELF_LIBRARY).toString();
        String generatedBinApi = """
                package com.example.e2e.gen;

                import org.springframework.web.bind.annotation.DeleteMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RequestMapping;

                @RequestMapping("/bins")
                public interface BinApi {
                    @DeleteMapping("/{binId}")
                    String empty(@PathVariable("binId") String binId);
                }
                """;
        Path[] generated = new Path[1];
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("vocabulary:\n", """
                    audit:
                      actions:
                        - http: "POST /shelves/*/restock"
                        - http: "PUT /trays/by-label/*/seal"
                    vocabulary:
                    """));
            generated[0] = app.resolve("build/generated/openapi/src/main/java/com/example/e2e/gen/BinApi.java");
            Files.createDirectories(generated[0].getParent());
            Files.writeString(generated[0], generatedBinApi);
            Path dir = app.resolve("src/main/java/com/example/e2e/shelf");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("ShelfController.java"), """
                    package com.example.e2e.shelf;

                    import com.example.lib.shelf.ApiController;
                    import com.example.lib.shelf.ShelfApi;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    @ApiController
                    public class ShelfController implements ShelfApi {
                        private static final Logger log = LoggerFactory.getLogger(ShelfController.class);

                        @Override
                        public String shelf(String shelfId) {
                            log.debug("Shelf requested");
                            return "shelf";
                        }

                        @Override
                        public String restock(String shelfId) {
                            log.debug("Shelf restocked");
                            return "restocked";
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BinController.java"), """
                    package com.example.e2e.shelf;

                    import com.example.e2e.gen.BinApi;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    public class BinController implements BinApi {
                        @Override
                        public String empty(String binId) {
                            return "emptied";
                        }
                    }
                    """);
            Files.writeString(dir.resolve("TrayEndpoint.java"), """
                    package com.example.e2e.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.web.bind.annotation.RequestMapping;
                    import org.springframework.web.bind.annotation.RestController;

                    /** A team's controller annotation: a @RestController with its base path. */
                    @Target(ElementType.TYPE)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RestController
                    @RequestMapping("/trays")
                    public @interface TrayEndpoint {
                    }
                    """);
            Files.writeString(dir.resolve("JsonGet.java"), """
                    package com.example.e2e.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.core.annotation.AliasFor;
                    import org.springframework.web.bind.annotation.RequestMapping;
                    import org.springframework.web.bind.annotation.RequestMethod;

                    @Target(ElementType.METHOD)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RequestMapping(method = RequestMethod.GET, produces = "application/json")
                    public @interface JsonGet {
                        @AliasFor(annotation = RequestMapping.class)
                        String[] value() default {};
                    }
                    """);
            Files.writeString(dir.resolve("TrayController.java"), """
                    package com.example.e2e.shelf;

                    import com.example.lib.shelf.ReadOnlyGet;
                    import org.springframework.web.bind.annotation.GetMapping;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PutMapping;

                    @TrayEndpoint
                    public class TrayController {
                        @GetMapping({"/{trayId}", "/by-label/{label}"})
                        public String tray(@PathVariable(required = false) String trayId, @PathVariable(required = false) String label) {
                            return "tray";
                        }

                        @PutMapping(path = {"/{trayId}/seal", "/by-label/{label}/seal"})
                        public String seal(@PathVariable(required = false) String trayId, @PathVariable(required = false) String label) {
                            return "sealed";
                        }

                        @JsonGet("/count")
                        public int count() {
                            return 3;
                        }

                        @ReadOnlyGet("/latest")
                        public String latest() {
                            return "latest";
                        }
                    }
                    """);
        });

        assertThat(Files.readString(generated[0])).as("generated sources are never edited").isEqualTo(generatedBinApi);
        assertThat(actual.get("FINDINGS.txt")).as("generated sources are never reported").doesNotContain("build/generated");
        String traffic = actual.get(".logast/decisions/traffic.yaml");
        assertThat(traffic).as("mappings on an interface from a library jar, in a controller marked by the jar's annotation")
                .contains("\"GET /shelves/{shelfId}\":").contains("\"POST /shelves/{shelfId}/restock\":")
                .as("mappings on an interface in generated sources").contains("\"DELETE /bins/{binId}\":")
                .as("a controller through a meta-annotation, with its class-level mapping; every path of an array")
                .contains("\"GET /trays/{trayId}\":").contains("\"GET /trays/by-label/{label}\":")
                .contains("\"PUT /trays/{trayId}/seal\":").contains("\"PUT /trays/by-label/{label}/seal\":")
                .as("composed mapping annotations from source and from a jar")
                .contains("\"GET /trays/count\":").contains("\"GET /trays/latest\":");
        golden(EXPECTED.resolveSibling("expected-mapping-sources"), actual);
    }

    /**
     * #50: audit emitters, actor and target are recognised by type and value origin, not by name. A save of an entity
     * whose superclass is named *Audit* records nothing; the actor read from a {@code Principal} (directly, through
     * {@code getName()}, a local, a constructor or a builder) is the actor; a domain object named {@code user}, a
     * client-supplied header and a boolean named {@code paid} are not; recording the attempt first, with getters as
     * its arguments, records failures too. Every file must equal e2e/expected-audit-origin.
     */
    @Test
    void recognisesAuditEmittersActorAndTargetByTypeAndOrigin() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = app.resolve("src/main/java/com/example/e2e/box");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("AuditableRecord.java"), """
                    package com.example.e2e.box;

                    /** A base class named like audit (as AbstractAuditable): its subclasses are not audit records. */
                    public abstract class AuditableRecord {
                        private String changedBy;

                        public String changedBy() {
                            return changedBy;
                        }
                    }
                    """);
            Files.writeString(dir.resolve("Box.java"), """
                    package com.example.e2e.box;

                    public class Box extends AuditableRecord {
                        private final String id;

                        public Box(String id) {
                            this.id = id;
                        }

                        public String id() {
                            return id;
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoxKeeper.java"), """
                    package com.example.e2e.box;

                    public record BoxKeeper(String name) {
                    }
                    """);
            Files.writeString(dir.resolve("BoxStore.java"), """
                    package com.example.e2e.box;

                    import java.util.Map;
                    import java.util.concurrent.ConcurrentHashMap;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class BoxStore {
                        private final Map<String, Box> boxes = new ConcurrentHashMap<>();

                        public void save(Box box) {
                            boxes.put(box.id(), box);
                        }

                        public void clear(String boxId) {
                            boxes.remove(boxId);
                        }

                        public BoxKeeper keeper(String boxId) {
                            return new BoxKeeper(boxId);
                        }

                        public boolean pay(String boxId) {
                            return boxes.containsKey(boxId);
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoxAuditEntry.java"), """
                    package com.example.e2e.box;

                    public final class BoxAuditEntry {
                        private final String action;
                        private final String boxId;
                        private final String by;

                        public BoxAuditEntry(String action, String boxId, String by) {
                            this.action = action;
                            this.boxId = boxId;
                            this.by = by;
                        }

                        public static BoxAuditEntryBuilder builder() {
                            return new BoxAuditEntryBuilder();
                        }

                        @Override
                        public String toString() {
                            return by + " " + action + " " + boxId;
                        }

                        /** Named as Lombok names it: its steps are no audit records. */
                        public static final class BoxAuditEntryBuilder {
                            private String action;
                            private String boxId;
                            private String by;

                            public BoxAuditEntryBuilder action(String action) {
                                this.action = action;
                                return this;
                            }

                            public BoxAuditEntryBuilder box(String boxId) {
                                this.boxId = boxId;
                                return this;
                            }

                            public BoxAuditEntryBuilder by(String by) {
                                this.by = by;
                                return this;
                            }

                            public BoxAuditEntry build() {
                                return new BoxAuditEntry(action, boxId, by);
                            }
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoxAudit.java"), """
                    package com.example.e2e.box;

                    import java.util.List;
                    import java.util.concurrent.CopyOnWriteArrayList;
                    import org.springframework.stereotype.Component;

                    /** Writes audit records (here: in memory). */
                    @Component
                    public class BoxAudit {
                        private final List<String> entries = new CopyOnWriteArrayList<>();

                        public void record(String action, Object target, Object by) {
                            entries.add(by + " " + action + " " + target);
                        }

                        public void record(BoxAuditEntry entry) {
                            entries.add(entry.toString());
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoxController.java"), """
                    package com.example.e2e.box;

                    import java.security.Principal;
                    import org.springframework.web.bind.annotation.DeleteMapping;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestHeader;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    public class BoxController {
                        private final BoxStore store;
                        private final BoxAudit audit;

                        public BoxController(BoxStore store, BoxAudit audit) {
                            this.store = store;
                            this.audit = audit;
                        }

                        /** Saves an entity whose superclass is named like audit: no audit record. */
                        @DeleteMapping("/boxes/{boxId}")
                        public void remove(@PathVariable String boxId) {
                            store.save(new Box(boxId));
                        }

                        /** Records the attempt first, the actor through a getter: failures are recorded too. */
                        @DeleteMapping("/boxes/{boxId}/contents")
                        public void empty(@PathVariable String boxId, Principal principal) {
                            audit.record("box.empty", boxId, principal.getName());
                            store.clear(boxId);
                        }

                        /** The box's keeper, a domain object named like the actor: not who did it. */
                        @PostMapping("/boxes/{boxId}/handover")
                        public void handover(@PathVariable String boxId) {
                            BoxKeeper user = store.keeper(boxId);
                            audit.record("box.handover", boxId, user);
                        }

                        /** The acting user as the client sends it: anyone can claim to be anyone. */
                        @PostMapping("/boxes/{boxId}/lock")
                        public void lock(@PathVariable String boxId, @RequestHeader("X-User") String user) {
                            audit.record("box.lock", boxId, user);
                        }

                        /** A flag named like an id (paid): not the record acted on. */
                        @PostMapping("/boxes/{boxId}/pay")
                        public void pay(@PathVariable String boxId, Principal principal) {
                            boolean paid = store.pay(boxId);
                            audit.record("box.pay", paid, principal);
                        }

                        /** The actor through a local read from the principal. */
                        @PostMapping("/boxes/{boxId}/label")
                        public void label(@PathVariable String boxId, Principal principal) {
                            String who = principal.getName();
                            audit.record("box.label", boxId, who);
                        }

                        /** One record built by a constructor. */
                        @PostMapping("/boxes/{boxId}/open")
                        public void open(@PathVariable String boxId, Principal principal) {
                            audit.record(new BoxAuditEntry("box.open", boxId, principal.getName()));
                        }

                        /** One record built by a builder chain. */
                        @PostMapping("/boxes/{boxId}/close")
                        public void close(@PathVariable String boxId, Principal principal) {
                            audit.record(BoxAuditEntry.builder().action("box.close").box(boxId).by(principal.getName()).build());
                        }
                    }
                    """);
        });

        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("a save of an entity whose superclass is named *Audit* is no audit record")
                .contains("DELETE /boxes/{boxId} is an auditable action");
        assertThat(findings).as("recording the attempt first, with a getter as argument, records failures too")
                .doesNotContain("DELETE /boxes/{boxId}/contents records an audit event only when it succeeds");
        assertThat(findings).as("the actor from a Principal: through getName(), a local, a constructor, a builder")
                .doesNotContain("in BoxController.empty").doesNotContain("in BoxController.label")
                .doesNotContain("in BoxController.open").doesNotContain("in BoxController.close");
        assertThat(findings).as("a domain object named user is not the actor")
                .contains("The audit record record(…) in BoxController.handover does not say who did it");
        assertThat(findings).as("a header names the actor the client claims to be")
                .contains("The audit record record(…) in BoxController.lock takes the acting user from the request");
        assertThat(findings).as("a boolean named paid is no record id")
                .contains("The audit record record(…) in BoxController.pay does not say to which record");
        assertThat(findings).as("a @Scheduled path has no user: no actor asked for")
                .doesNotContain("The audit record audit(…) in EdgeFlow.process");
        golden(EXPECTED.resolveSibling("expected-audit-origin"), actual);
    }

    /**
     * #92: the audit pack's deeper checks. Security events kept in Boot's InMemoryAuditEventRepository (development
     * only, per the Boot reference) are reported, the bean under a local profile is not; a listener for authorization
     * events with no AuthorizationEventPublisher bean is reported. Bulk writes on an audited entity's table bypass
     * Spring Data auditing: a {@code @Modifying @Query} update, a JdbcTemplate update and a JdbcClient insert (SQL from a
     * constant) are reported; the statements that set the editor column, and the delete, are not. Spring Security,
     * Actuator and JPA are stand-ins on this scenario's own classpath. The same checks with only the audit pack.
     * Every file must equal e2e/expected-audit-pack.
     */
    @Test
    void auditPackFindsInMemorySecurityEventsUnpublishedDenialsAndBulkWrites() throws IOException {
        String classpath = auditLibraryClasspath().toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, SHELF_AUDIT);
        String findings = actual.get("FINDINGS.txt");
        assertThat(findings).as("an in-memory repository outside a dev profile")
                .contains("Logins and denied access are recorded in an InMemoryAuditEventRepository (@Bean ShelfAuditing.auditEvents)");
        assertThat(findings).as("a listener for denied access, nothing publishes")
                .contains("ShelfAccessWatch.onDenied listens for authorization events, but no AuthorizationEventPublisher bean");
        assertThat(findings).as("bulk writes on shelf_slot")
                .contains("ShelfSlotRepository.markStatus (@Modifying @Query) changes ShelfSlot rows")
                .contains("JdbcTemplate.update in ShelfSlotWriter.block changes ShelfSlot rows")
                .contains("JdbcClient.sql in ShelfSlotWriter.add changes ShelfSlot rows")
                .as("the statement sets the editor; a delete").doesNotContain("markStatusBy").doesNotContain("ShelfSlotWriter.release changes")
                .doesNotContain("purgeEmpty");
        golden(EXPECTED.resolveSibling("expected-audit-pack"), actual);

        // the audit pack alone: the same findings
        Map<String, String> alone = migrate(tmp.resolve("audit-only"), classpath, app -> {
            SHELF_AUDIT.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [audit]"));
        });
        assertThat(alone.get("FINDINGS.txt"))
                .contains("Logins and denied access are recorded in an InMemoryAuditEventRepository (@Bean ShelfAuditing.auditEvents)")
                .contains("ShelfAccessWatch.onDenied listens for authorization events, but no AuthorizationEventPublisher bean")
                .contains("ShelfSlotRepository.markStatus (@Modifying @Query) changes ShelfSlot rows")
                .contains("JdbcTemplate.update in ShelfSlotWriter.block changes ShelfSlot rows")
                .contains("JdbcClient.sql in ShelfSlotWriter.add changes ShelfSlot rows")
                .doesNotContain("markStatusBy").doesNotContain("ShelfSlotWriter.release changes").doesNotContain("purgeEmpty");
    }

    /**
     * #92: complete audit records, routed and safe. An audit method whose records hold neither an outcome nor a trace
     * id is reported once, at the method; the ones that take both, or read them, are not. A record written as a log
     * line inside a transaction is reported (it goes out before the commit); the failure recorded in a catch and the
     * record in a store are not. The logback file without a logger for "audit", and logging.level.audit=WARN above the
     * records' INFO, are reported. A PIN, and a request holding one, passed to the audit call are reported; a token id is
     * not. The security context read on an @Async thread is reported; the actor read before the hand-over is not.
     * Spring Security's context types are stand-ins on this scenario's classpath. The same with only the audit pack.
     * Every file must equal e2e/expected-audit-records.
     */
    @Test
    void auditPackFindsIncompleteUnroutedUncommittedSecretAndAsyncRecords() throws IOException {
        String classpath = auditLibraryClasspath().toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, BADGE_AUDIT);
        assertBadgeFindings(actual.get("FINDINGS.txt"));
        golden(EXPECTED.resolveSibling("expected-audit-records"), actual);

        Map<String, String> alone = migrate(tmp.resolve("audit-only"), classpath, app -> {
            BADGE_AUDIT.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [audit]"));
        });
        assertBadgeFindings(alone.get("FINDINGS.txt"));
    }

    /**
     * #53: a fix logs through the logger in scope: an inherited or enclosing SLF4J logger, or Lombok's field under the
     * name lombok.config gives it. A class logging through another API (Lombok's @Log4j2, a java.util.logging field)
     * gets no SLF4J edits, and the result is the same with and without Lombok on logast's classpath.
     */
    @Test
    void fixesUseTheLoggerInScopeAndLeaveOtherLoggingApisAlone() throws IOException {
        IoAction prepare = app -> {
            Path pkg = app.resolve("src/main/java/com/example/e2e/loggers");
            Files.createDirectories(pkg.resolve("renamed"));
            Files.writeString(pkg.resolve("BaseJob.java"), """
                    package com.example.e2e.loggers;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    abstract class BaseJob {
                        protected final Logger log = LoggerFactory.getLogger(getClass());

                        abstract void run(Runnable step);
                    }
                    """);
            Files.writeString(pkg.resolve("CleanupJob.java"), """
                    package com.example.e2e.loggers;

                    class CleanupJob extends BaseJob {
                        @Override
                        void run(Runnable step) {
                            try {
                                step.run();
                            } catch (IllegalStateException e) {
                            }
                        }
                    }
                    """);
            Files.writeString(pkg.resolve("Dispatcher.java"), """
                    package com.example.e2e.loggers;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class Dispatcher {
                        private static final Logger LOGGER = LoggerFactory.getLogger(Dispatcher.class);

                        class Worker {
                            void run(Runnable step) {
                                try {
                                    step.run();
                                } catch (IllegalStateException e) {
                                }
                            }
                        }
                    }
                    """);
            Files.writeString(pkg.resolve("ArchiveJob.java"), """
                    package com.example.e2e.loggers;

                    import lombok.extern.log4j.Log4j2;

                    @Log4j2
                    class ArchiveJob {
                        void run(Runnable step) {
                            try {
                                step.run();
                            } catch (IllegalStateException e) {
                                log.warn("Archive step failed", e);
                            }
                        }

                        void retry(Runnable step) {
                            try {
                                step.run();
                            } catch (IllegalArgumentException e) {
                            }
                        }
                    }
                    """);
            Files.writeString(pkg.resolve("LegacyJob.java"), """
                    package com.example.e2e.loggers;

                    import java.util.logging.Logger;

                    class LegacyJob {
                        private static final Logger log = Logger.getLogger(LegacyJob.class.getName());

                        void run(Runnable step) {
                            try {
                                step.run();
                            } catch (IllegalStateException e) {
                            }
                        }
                    }
                    """);
            Files.writeString(pkg.resolve("renamed/lombok.config"), "lombok.log.fieldName = LOG\n");
            Files.writeString(pkg.resolve("renamed/PurgeJob.java"), """
                    package com.example.e2e.loggers.renamed;

                    import lombok.extern.slf4j.Slf4j;

                    @Slf4j
                    class PurgeJob {
                        void run(Runnable step) {
                            LOG.debug("Purge started");
                            try {
                                step.run();
                            } catch (IllegalStateException e) {
                            }
                        }
                    }
                    """);
        };
        Map<String, String> actual = migrateAndFillLoggerTexts(tmp.resolve("app"), CLASSPATH, prepare);

        String dir = "src/main/java/com/example/e2e/loggers/";
        assertThat(actual.get(dir + "CleanupJob.java")).as("the inherited logger").contains("log.warn(")
                .doesNotContain("Slf4j").doesNotContain("LoggerFactory");
        assertThat(actual.get(dir + "Dispatcher.java")).as("the enclosing class's logger").contains("LOGGER.warn(")
                .doesNotContain("Slf4j").containsOnlyOnce("LoggerFactory.getLogger");
        assertThat(actual.get(dir + "renamed/PurgeJob.java")).as("lombok.log.fieldName").contains("LOG.warn(")
                .doesNotContain(" log.");
        assertThat(actual.get(dir + "ArchiveJob.java")).as("a Log4j2 class gets no SLF4J edit")
                .doesNotContain("Slf4j").doesNotContain("org.slf4j").containsOnlyOnce("log.warn(");
        assertThat(actual.get(dir + "LegacyJob.java")).as("a java.util.logging class gets no SLF4J edit")
                .doesNotContain("Slf4j").doesNotContain("org.slf4j").doesNotContain("log.warn(");
        golden(EXPECTED.resolveSibling("expected-logger-in-scope"), actual);

        // the same without Lombok on logast's classpath (the service still compiles with it)
        List<String> cp = Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.contains("lombok")).toList();
        Path cpFile = tmp.resolve("classpath-nolombok.txt");
        Files.write(cpFile, cp);
        Map<String, String> withoutLombok = new TreeMap<>(migrateAndFillLoggerTexts(tmp.resolve("nolombok"), cpFile.toString(), prepare));
        withoutLombok.put("OUTPUT.txt", withoutLombok.get("OUTPUT.txt").lines().filter(l -> !l.contains("recognised by name only"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n")));
        assertSameFiles(actual, withoutLombok);
    }

    /**
     * A house-format suffix written without the space after the comma ({@code [pledgeId={},channel={}]}) is house format:
     * a key logast puts in MDC at the entrypoint is dropped from it, and the rest is written with ", " (user report).
     */
    @Test
    void compactSuffixDropsTheKeyMdcCarries() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/ticket/TicketController.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.ticket;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestParam;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class TicketController {
                        private static final Logger log = LoggerFactory.getLogger(TicketController.class);

                        @PostMapping("/tickets/{pledgeId}/close")
                        void close(@PathVariable String pledgeId, @RequestParam String channel) {
                            log.info("Pledge closed [pledgeId={},channel={}]", pledgeId, channel);
                        }
                    }
                    """);
        });
        String source = actual.get("src/main/java/com/example/e2e/ticket/TicketController.java");
        assertThat(source).as("pledgeId is in MDC: it leaves the message, the rest is written with \", \"")
                .contains("log.info(\"Pledge closed [channel={}]\", channel)")
                .doesNotContain("pledgeId={}");
        golden(EXPECTED.resolveSibling("expected-compact-suffix"), actual);
    }

    /**
     * #113: the central vocabulary across services. Three small services: billing logs orderId, shipping order_id, both
     * from Order.id() (a Long): pointed out as a pair, not merged. customerId is a Long in ledger and a String in
     * shipping: flagged as possibly not the same value. The owner decides in the worksheet (orderId is the term order,
     * order_id the same as orderId, entryId local); the next run keeps the decisions and publishes only the decided
     * term to company.yaml. shipping extends company.yaml: fleet --vocabulary shows the rename before it lands, scan
     * says which of shipping's own entries company.yaml now defines, --prune removes it, and apply renames order_id
     * (MDC_KEY_ALIAS). #121: ledger's own logast.yaml defines an area, which the worksheet lists; order is decided
     * with an area, so company.yaml has it under areas.orders.vocabulary (with the packages the worksheet gives the
     * area), and the alias is still renamed. Snapshot: the worksheet, company.yaml, the services and the commands'
     * output (every file kept: none sits in .logast/, so scoped() keeps them all) in e2e/expected-central-vocabulary.
     */
    @Test
    void theCentralVocabularyPointsOutPairsAndPublishesOnlyDecidedTerms() throws IOException {
        Path billing = tmp.resolve("billing");
        Path shipping = tmp.resolve("shipping");
        Path ledger = tmp.resolve("ledger");
        Path central = tmp.resolve("central");
        writeSource(billing, "com/example/billing/Order.java", """
                package com.example.billing;

                public record Order(Long id, String customerName) {
                }
                """);
        writeSource(billing, "com/example/billing/InvoiceDesk.java", """
                package com.example.billing;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;

                class InvoiceDesk {
                    private static final Logger log = LoggerFactory.getLogger(InvoiceDesk.class);

                    void issue(Order order) {
                        MDC.put("orderId", String.valueOf(order.id()));
                        log.info("Invoice issued [orderId={}]", order.id());
                    }
                }
                """);
        writeSource(shipping, "com/example/shipping/Order.java", """
                package com.example.shipping;

                public record Order(Long id, String address) {
                }
                """);
        writeSource(shipping, "com/example/shipping/ParcelDispatch.java", """
                package com.example.shipping;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;

                class ParcelDispatch {
                    private static final Logger log = LoggerFactory.getLogger(ParcelDispatch.class);

                    void dispatch(Order order, String customerId) {
                        MDC.put("order_id", String.valueOf(order.id()));
                        log.info("Parcel dispatched [customerId={}]", customerId);
                        MDC.remove("order_id");
                    }
                }
                """);
        writeSource(ledger, "com/example/ledger/EntryBook.java", """
                package com.example.ledger;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;

                class EntryBook {
                    private static final Logger log = LoggerFactory.getLogger(EntryBook.class);

                    void book(Long customerId, long entryId) {
                        log.info("Entry booked [customerId={}, entryId={}]", customerId, entryId);
                    }
                }
                """);
        Files.writeString(ledger.resolve("logast.yaml"), """
                areas:
                  bookkeeping:
                    packages: [com.example.ledger]
                    requiredMdc: [entryId]
                """);
        String[] all ={billing.toString(), shipping.toString(), ledger.toString()};
        StringBuilder commands = new StringBuilder();
        java.util.function.Function<String[], String> cmd = args -> {
            String out = run(tmp, args);
            commands.append("=== logast ").append(String.join(" ", args).replace(tmp.toString(), "<tmp>")).append('\n')
                    .append(out.replace("<app>", "<tmp>")).append('\n');
            return out;
        };
        List<String> harvest = new ArrayList<>(List.of("vocabulary", "--central", central.toString()));
        harvest.addAll(List.of(all));
        cmd.apply(harvest.toArray(String[]::new));
        Path worksheet = central.resolve("vocabulary-worksheet.yaml");
        String first = Files.readString(worksheet);
        assertThat(first).as("one key under two names, same source: pointed out, not merged")
                .contains("order_id: same type Long, source Order.id()").doesNotContain("same_as: orderId\n")
                .as("one name, two types: possibly not the same").contains("one name, different types: Long (ledger), String (shipping)");
        assertThat(Files.readString(central.resolve("company.yaml"))).as("nothing decided: nothing published").contains("vocabulary: {}");
        assertThat(first).as("the areas the services' policies know").contains("  bookkeeping:\n    known_in:\n      - {service: \"ledger\"");

        // the owner decides; the next run keeps it and publishes the decided term only
        Files.writeString(worksheet, first.replace("  orderId:\n", "  orderId:\n    term: order\n    area: orders\n    owner: \"order team\"\n")
                .replace("areas:\n", "areas:\n  orders:\n    packages: [com.example.billing, com.example.shipping]\n")
                .replace("  order_id:\n", "  order_id:\n    same_as: orderId\n").replace("  entryId:\n", "  entryId:\n    local: true\n"));
        cmd.apply(harvest.toArray(String[]::new));
        String company = Files.readString(central.resolve("company.yaml"));
        assertThat(company).contains("key: orderId", "aliases: [order_id]").doesNotContain("customerId", "entryId")
                .as("decided with an area: under areas.orders.vocabulary, with the area's packages")
                .contains("areas:\n  orders:\n    packages: [com.example.billing, com.example.shipping]\n    vocabulary:\n      order:");
        assertThat(Files.readString(worksheet)).contains("term: order", "same_as: orderId", "local: true")
                .contains("order_id (same_as orderId) still in shipping");

        // shipping takes company.yaml; its own harvested orderId entry is now defined there
        Files.writeString(shipping.resolve("logast.yaml"), """
                extends: [../central/company.yaml]
                packs: [logging]
                vocabulary:
                  orderId:                 # harvested before company.yaml had it
                    mdc: { key: orderId }
                  customerId:
                    mdc: { key: customerId, sources: { params: [customerId] } }
                """);
        String preview = cmd.apply(new String[]{"fleet", "--vocabulary", "--central", central.toString(), billing.toString(), shipping.toString()});
        assertThat(preview).as("what company.yaml renames, before apply").contains("shipping: 1 key to rename", "order_id -> orderId (1 place)")
                .contains("billing: nothing to rename");
        STDERR.setLength(0);
        run(shipping, "scan", shipping.toString(), "--classpath-file", CLASSPATH);
        assertThat(STDERR.toString()).contains("company.yaml now defines 1 of this service's entries: orderId (as order in area orders)")
                .as("billing's Order in company.yaml is not shipping's concern").doesNotContain("com.example.billing.Order is not in the code");
        cmd.apply(new String[]{"vocabulary", "--prune", shipping.toString()});
        assertThat(Files.readString(shipping.resolve("logast.yaml"))).doesNotContain("orderId").contains("customerId");

        String applied = run(shipping, "apply", shipping.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String again = run(shipping, "apply", shipping.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(again).as("a second apply changes nothing\n" + applied + "\n" + STDERR).contains("nothing to change");
        assertThat(applied + again).doesNotContain("CHECK FAILED");
        assertThat(Files.readString(shipping.resolve("src/main/java/com/example/shipping/ParcelDispatch.java")))
                .as("the alias renamed on apply").contains("\"orderId\"").doesNotContain("\"order_id\"");
        compile(shipping, "UTF-8", PLATFORM, Path.of(System.getProperty("logast.e2e.support")));   // dependency mode: the starter brings MdcScope
        cmd.apply(new String[]{"fleet", "--vocabulary", shipping.toString()});

        Map<String, String> snapshot = new TreeMap<>();
        files(tmp).forEach((k, v) -> {
            if (!k.contains("/.logast/") && !k.contains("/out/")) {
                snapshot.put(k, v);
            }
        });
        snapshot.put("COMMANDS.txt", commands.toString());
        snapshot.put("central/vocabulary-worksheet.first-run.yaml", first);   // before any decision: the pair and the suggestions
        golden(EXPECTED.resolveSibling("expected-central-vocabulary"), snapshot);
    }


    /** The library compiled into a jar (javac gets it too), and a classpath file of the e2e classpath plus that jar. */
    Path platformErrorsClasspath() throws IOException {
        Path src = tmp.resolve("platform-errors/src");
        Path out = Files.createDirectories(tmp.resolve("platform-errors/classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList())));
        for (Map.Entry<String, String> e : new TreeMap<>(PLATFORM_ERRORS_LIBRARY).entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as("the platform errors library compiles:\n" + err).isZero();
        Path jar = tmp.resolve("platform-errors/platform-errors.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        extraClasses = new Path[]{jar};
        Path cp = tmp.resolve("classpath-platform-errors.txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        lines.add(jar.toString());
        Files.write(cp, lines);
        return cp;
    }

    /** The stubs compiled into a jar, and a classpath file of the e2e classpath plus that jar. */
    Path auditLibraryClasspath() throws IOException {
        Path src = tmp.resolve("audit-stubs/src");
        Path out = Files.createDirectories(tmp.resolve("audit-stubs/classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList())));
        Map<String, String> stubs = new TreeMap<>(AUDIT_LIBRARY_STUBS);
        stubs.putAll(SECURITY_CONTEXT_STUBS);
        for (Map.Entry<String, String> e : stubs.entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as("the audit library stubs compile:\n" + err).isZero();
        // a jar, as libraries come: logast leaves class folders out of type attribution
        Path jar = tmp.resolve("audit-stubs/audit-libraries.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        extraClasses = new Path[]{jar};
        Path cp = tmp.resolve("classpath-audit-libraries.txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        lines.add(jar.toString());
        Files.write(cp, lines);
        return cp;
    }

    /** migrate, then write the texts of the swallowed-exception fixes in the loggers package and apply them. */
    Map<String, String> migrateAndFillLoggerTexts(Path app, String classpath, IoAction prepare) throws IOException {
        migrate(app, classpath, prepare);
        long filled = editDecisions(app.resolve(".logast/decisions/messages.yaml"), root -> fillMessages(root, (hint, where) ->
                where.startsWith("src/main/java/com/example/e2e/loggers/") ? "Step failed" : null, false));
        assertThat(filled).as("messages.yaml has texts for the loggers package").isPositive();
        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        assertThat(third).doesNotContain("CHECK FAILED");
        Files.writeString(app.resolve("OUTPUT.txt"), Files.readString(app.resolve("OUTPUT.txt"))
                + "\n=== after writing the texts of the loggers package\n" + third);
        compile(app);
        return files(app);
    }
}

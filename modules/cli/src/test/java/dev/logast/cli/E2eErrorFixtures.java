package dev.logast.cli;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eBase.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #398: the code and stubs the errors pack's scenarios (problem details, platform exceptions, WebFlux) write into a service. */
final class E2eErrorFixtures {
    private E2eErrorFixtures() {
    }

    /** #91: the shapes of the errors pack's newer checks, in a parcel service. */
    static final IoAction PARCEL_ERRORS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/parcel");
        Files.createDirectories(dir);
        for (String name : List.of("ParcelHeld", "ParcelLate", "ParcelLost")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.parcel;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        Files.writeString(dir.resolve("ParcelAnswer.java"), """
                package com.example.e2e.parcel;

                public record ParcelAnswer(String code) {
                }
                """);
        // a catch-all that logs nothing; two handlers that answer 200; one that sets its status
        Files.writeString(dir.resolve("ParcelErrors.java"), """
                package com.example.e2e.parcel;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.ResponseStatus;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                class ParcelErrors {
                    @ExceptionHandler(Exception.class)
                    ProblemDetail unexpected(Exception e) {
                        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
                    }

                    @ExceptionHandler(ParcelHeld.class)
                    ParcelAnswer held(ParcelHeld e) {
                        return new ParcelAnswer("held");
                    }

                    @ExceptionHandler(ParcelLate.class)
                    ResponseEntity<String> late(ParcelLate e) {
                        return ResponseEntity.ok("late");
                    }

                    @ExceptionHandler(ParcelLost.class)
                    @ResponseStatus(HttpStatus.GONE)
                    ParcelAnswer lost(ParcelLost e) {
                        return new ParcelAnswer("lost");
                    }
                }
                """);
        // a downstream call on an HTTP path nothing maps, and one its caller catches
        Files.writeString(dir.resolve("ParcelClient.java"), """
                package com.example.e2e.parcel;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;
                import org.springframework.web.client.RestClientException;

                @Component
                class ParcelClient {
                    private final RestClient rest;

                    ParcelClient(RestClient.Builder builder) {
                        this.rest = builder.baseUrl("http://parcels").build();
                    }

                    String track(String parcelCode) {
                        return rest.get().uri("/parcels/{parcelCode}", parcelCode).retrieve().body(String.class);
                    }

                    String carrier(String parcelCode) {
                        try {
                            return rest.get().uri("/parcels/{parcelCode}/carrier", parcelCode).retrieve().body(String.class);
                        } catch (RestClientException e) {
                            throw new ParcelLate("carrier unknown for " + parcelCode);
                        }
                    }
                }
                """);
        // checked exceptions out of a transaction: one commits by default, one has a rollback rule
        Files.writeString(dir.resolve("ParcelLedger.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                class ParcelLedger {
                    @Transactional
                    public void archive(String parcelCode) throws IOException {
                        if (parcelCode.isBlank()) {
                            throw new IOException("no parcel code");
                        }
                    }

                    @Transactional(rollbackFor = IOException.class)
                    public void restore(String parcelCode) throws IOException {
                        if (parcelCode.isBlank()) {
                            throw new IOException("no parcel code");
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("ParcelController.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class ParcelController {
                    private final ParcelClient client;
                    private final ParcelLedger ledger;

                    ParcelController(ParcelClient client, ParcelLedger ledger) {
                        this.client = client;
                        this.ledger = ledger;
                    }

                    @GetMapping("/parcels/{parcelCode}")
                    String track(@PathVariable String parcelCode) {
                        return client.track(parcelCode);
                    }

                    @GetMapping("/parcels/{parcelCode}/carrier")
                    String carrier(@PathVariable String parcelCode) {
                        return client.carrier(parcelCode);
                    }

                    @PostMapping("/parcels/{parcelCode}/archive")
                    void archive(@PathVariable String parcelCode) throws IOException {
                        ledger.archive(parcelCode);
                        ledger.restore(parcelCode);
                    }
                }
                """);
    };

    /** #91 / #52: a library on the classpath whose @RestControllerAdvice maps its base exception (the sources do not show it). */
    static final Map<String, String> PLATFORM_ERRORS_LIBRARY = Map.of(
            "org/orchardlib/errors/NotFound.java", """
                    package org.orchardlib.errors;

                    public class NotFound extends RuntimeException {
                        public NotFound(String message) {
                            super(message);
                        }
                    }
                    """,
            "org/orchardlib/errors/PlatformErrors.java", """
                    package org.orchardlib.errors;

                    import org.springframework.http.HttpStatus;
                    import org.springframework.http.ProblemDetail;
                    import org.springframework.web.bind.annotation.ExceptionHandler;
                    import org.springframework.web.bind.annotation.RestControllerAdvice;

                    @RestControllerAdvice
                    public class PlatformErrors {
                        @ExceptionHandler(NotFound.class)
                        ProblemDetail notFound(NotFound e) {
                            return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
                        }
                    }
                    """);

    /** #91: request validation, a ProblemDetail subclass without status, a blocked WebClient, a library's advice. */
    static final IoAction LABEL_ERRORS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/label");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("LabelRequest.java"), """
                package com.example.e2e.label;

                import jakarta.validation.constraints.NotBlank;
                import jakarta.validation.constraints.Size;

                public record LabelRequest(@NotBlank String labelCode, @Size(max = 40) String text) {
                }
                """);
        // mapped by the library's advice (its base type): not a 500
        Files.writeString(dir.resolve("LabelMissing.java"), """
                package com.example.e2e.label;

                import org.orchardlib.errors.NotFound;

                public class LabelMissing extends NotFound {
                    public LabelMissing(String labelCode) {
                        super("no label " + labelCode);
                    }
                }
                """);
        for (String name : List.of("LabelStale", "LabelLocked")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.label;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        // ProblemDetail subclasses: one leaves the status 0, one passes it to ProblemDetail
        Files.writeString(dir.resolve("LabelProblem.java"), """
                package com.example.e2e.label;

                import org.springframework.http.ProblemDetail;

                public class LabelProblem extends ProblemDetail {
                    public LabelProblem(String detail) {
                        setDetail(detail);
                    }
                }
                """);
        Files.writeString(dir.resolve("LabelGone.java"), """
                package com.example.e2e.label;

                import org.springframework.http.ProblemDetail;

                public class LabelGone extends ProblemDetail {
                    public LabelGone() {
                        super(410);
                    }
                }
                """);
        // a catch-all that logs and answers 500 (validation failures land here first), two ProblemDetail handlers
        Files.writeString(dir.resolve("LabelErrors.java"), """
                package com.example.e2e.label;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                class LabelErrors {
                    private static final Logger log = LoggerFactory.getLogger(LabelErrors.class);

                    @ExceptionHandler(Exception.class)
                    ProblemDetail unexpected(Exception e) {
                        log.error("Label request failed", e);
                        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
                    }

                    @ExceptionHandler(LabelStale.class)
                    ProblemDetail stale(LabelStale e) {
                        return new LabelProblem("stale label");
                    }

                    @ExceptionHandler(LabelLocked.class)
                    ProblemDetail locked(LabelLocked e) {
                        return new LabelGone();
                    }
                }
                """);
        // a WebClient call blocked on, on an HTTP path
        Files.writeString(dir.resolve("LabelStore.java"), """
                package com.example.e2e.label;

                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                class LabelStore {
                    private final WebClient client;

                    LabelStore(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://labels").build();
                    }

                    String find(String labelCode) {
                        return client.get().uri("/labels/{labelCode}", labelCode).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
        Files.writeString(dir.resolve("LabelController.java"), """
                package com.example.e2e.label;

                import jakarta.validation.Valid;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class LabelController {
                    private final LabelStore store;

                    LabelController(LabelStore store) {
                        this.store = store;
                    }

                    @PostMapping("/labels")
                    String create(@RequestBody LabelRequest request) {
                        return request.labelCode();
                    }

                    @PutMapping("/labels/{labelCode}")
                    String update(@PathVariable String labelCode, @Valid @RequestBody LabelRequest request) {
                        if (request.text() == null) {
                            throw new LabelStale(labelCode);
                        }
                        return labelCode;
                    }

                    @PostMapping("/labels/notes")
                    String note(@RequestBody String text) {
                        return text;
                    }

                    @GetMapping("/labels/{labelCode}")
                    String find(@PathVariable String labelCode) {
                        String label = store.find(labelCode);
                        if (label == null) {
                            throw new LabelMissing(labelCode);
                        }
                        if (label.isBlank()) {
                            throw new LabelLocked(labelCode);
                        }
                        return label;
                    }
                }
                """);
    };

    static void assertLabelFindings(String findings) {
        assertThat(findings).as("a constrained body without @Valid")
                .contains("LabelController.create takes request (LabelRequest, with Bean Validation constraints) without @Valid")
                .as("with @Valid, or without constraints: not reported")
                .doesNotContain("LabelController.update takes").doesNotContain("LabelController.note takes");
        assertThat(findings).as("the catch-all answers the validation failures 500")
                .contains("Handler for Exception also takes the validation failures of 1 @Valid request body");
        assertThat(findings).as("a ProblemDetail subclass without a status")
                .contains("returns LabelProblem, a ProblemDetail built without a status")
                .doesNotContain("returns LabelGone");
        assertThat(findings).as("a blocked WebClient call nobody maps")
                .contains("Failures of downstream calls (WebClient, 1× on HTTP paths");
        assertThat(findings).as("mapped by the library's advice").doesNotContain("LabelMissing is thrown on HTTP paths");
    }

    /** #102: a WebFlux-only service's error handling: a reactive controller with request bodies and its controller advice. */
    static final IoAction WEBFLUX_ERRORS = app -> {
        Path build = app.resolve("build.gradle.kts");
        Files.writeString(build, Files.readString(build).replace("spring-boot-starter-webmvc", "spring-boot-starter-webflux"));
        Path dir = app.resolve("src/main/java/com/example/e2e/crate");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("CrateRequest.java"), """
                package com.example.e2e.crate;

                import jakarta.validation.constraints.NotBlank;

                public record CrateRequest(@NotBlank String label) {
                }
                """);
        Files.writeString(dir.resolve("CrateAnswer.java"), """
                package com.example.e2e.crate;

                public record CrateAnswer(String state) {
                }
                """);
        for (String name : List.of("CrateMissing", "CrateLate", "CrateBlocked", "CrateSealed")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.crate;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        Files.writeString(dir.resolve("CrateController.java"), """
                package com.example.e2e.crate;

                import jakarta.validation.Valid;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.reactive.function.client.WebClient;
                import reactor.core.publisher.Mono;

                @RestController
                public class CrateController {
                    private final WebClient labels = WebClient.create("http://labels");

                    @PostMapping("/crates")
                    public Mono<String> register(@Valid @RequestBody CrateRequest request) {
                        return Mono.just(request.label());
                    }

                    @PutMapping("/crates/{crateCode}")
                    public Mono<String> relabel(@PathVariable String crateCode, @RequestBody CrateRequest request) {
                        return Mono.just(crateCode + request.label());
                    }

                    @GetMapping("/crates/{crateCode}")
                    public Mono<String> show(@PathVariable String crateCode) {
                        return crateCode.isBlank() ? Mono.error(new CrateMissing("no crate code")) : Mono.just(crateCode);
                    }

                    @PostMapping("/crates/{crateCode}/seal")
                    public Mono<String> seal(@PathVariable String crateCode) {
                        return Mono.error(() -> new CrateSealed(crateCode));
                    }

                    @GetMapping("/crates/{crateCode}/label")
                    public Mono<String> label(@PathVariable String crateCode) {
                        return labels.get().uri("/labels/{code}", crateCode).retrieve().bodyToMono(String.class);
                    }

                    @GetMapping("/crates/{crateCode}/fallback-label")
                    public Mono<String> fallbackLabel(@PathVariable String crateCode) {
                        return labels.get().uri("/labels/{code}", crateCode).retrieve().bodyToMono(String.class)
                                .onErrorResume(e -> Mono.just("unlabelled"));
                    }
                }
                """);
        Files.writeString(dir.resolve("CrateErrors.java"), """
                package com.example.e2e.crate;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.http.ResponseEntity;
                import org.springframework.http.server.reactive.ServerHttpResponse;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import reactor.core.publisher.Mono;

                @RestControllerAdvice
                public class CrateErrors {
                    @ExceptionHandler(Exception.class)
                    Mono<ResponseEntity<ProblemDetail>> unexpected(Exception e) {
                        return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                                .body(ProblemDetail.forStatus(HttpStatus.INTERNAL_SERVER_ERROR)));
                    }

                    @ExceptionHandler(CrateMissing.class)
                    Mono<ProblemDetail> missing(CrateMissing e) {
                        return Mono.just(ProblemDetail.forStatus(HttpStatus.NOT_FOUND));
                    }

                    @ExceptionHandler(CrateLate.class)
                    Mono<CrateAnswer> late(CrateLate e) {
                        return Mono.just(new CrateAnswer("late"));
                    }

                    @ExceptionHandler(CrateBlocked.class)
                    Mono<CrateAnswer> blocked(CrateBlocked e, ServerHttpResponse response) {
                        response.setStatusCode(HttpStatus.LOCKED);
                        return Mono.just(new CrateAnswer("blocked"));
                    }
                }
                """);
    };

    /** The e2e classpath without Spring MVC (spring-webmvc and Boot's webmvc modules): spring-webflux stays, as in a WebFlux-only service. */
    static Path withoutWebMvc(Path classpath, Path out) throws IOException {
        List<String> all = Files.readAllLines(classpath);
        List<String> kept = all.stream().filter(l -> !l.contains("webmvc")).toList();
        assertThat(kept).as("the classpath had Spring MVC").hasSizeLessThan(all.size());
        assertThat(kept).as("and Spring WebFlux").anyMatch(l -> l.contains("spring-webflux"));
        Files.write(out, kept);
        return out;
    }

    static void assertWebFluxErrorFindings(String findings) {
        assertThat(findings).as("WebFlux's property")
                .contains("Spring WebFlux errors (400 bad input, 405, 415, ...) are not RFC 9457 ProblemDetail responses")
                .contains("Set spring.webflux.problemdetails.enabled: true").doesNotContain("spring.mvc.problemdetails")
                .as("WebFlux's validation exception")
                .contains("Map WebExchangeBindException to 400").doesNotContain("MethodArgumentNotValidException")
                .contains("CrateController.relabel takes request")
                .as("a Mono<ProblemDetail> carries its status, a Mono<CrateAnswer> does not")
                .contains("Handler for CrateLate returns CrateAnswer without @ResponseStatus")
                .doesNotContain("Handler for CrateMissing").doesNotContain("returns Mono")
                .as("the status set on the reactive response").doesNotContain("Handler for CrateBlocked")
                .as("an exception signalled with Mono.error on an HTTP path is unmapped (#103)")
                .contains("CrateSealed is thrown on HTTP paths")
                .as("a non-blocking WebClient call fails into the handlers; one with onErrorResume does not (#103)")
                .contains("Failures of downstream calls (WebClient, 1× on HTTP paths, e.g. WebClient.ResponseSpec.bodyToMono in "
                        + "CrateController.label")
                .as("the trace id in error responses: proposed, not switched on (#291)")
                .contains("Error responses do not carry the trace id");
    }
}

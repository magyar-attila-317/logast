package dev.logast.cli;

import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #397: e2e scenarios: configuration and resilience, support code, rewording and settling. */
abstract class E2eConfigScenarios extends E2eFleetScenarios {

    /** apply twice (what one run leaves behind shows up), record the output, compile: every file of the result. */
    /**
     * #248: a service with its own {@code AfterCommit} beside the code logast edits. An import of the support class of
     * that name would shadow the service's in the whole file (an explicit import beats a type of the same package), so
     * the file's own {@code AfterCommit.run(...)} no longer compiled. The write's new log line is written without the
     * support class there, no import is added, and the result compiles (checked by migrate).
     */
    @Test
    void aServicesOwnAfterCommitIsNotShadowedBySupportCode() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/signup"));
            Files.writeString(dir.resolve("AfterCommit.java"), """
                    package com.example.e2e.signup;

                    import org.springframework.transaction.support.TransactionSynchronization;
                    import org.springframework.transaction.support.TransactionSynchronizationManager;

                    public final class AfterCommit {
                        private AfterCommit() {
                        }

                        public static void run(String description, Runnable action) {
                            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                                action.run();
                                return;
                            }
                            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    action.run();
                                }
                            });
                        }
                    }
                    """);
            Files.writeString(dir.resolve("SignupService.java"), """
                    package com.example.e2e.signup;

                    import org.springframework.jdbc.core.JdbcTemplate;
                    import org.springframework.stereotype.Service;
                    import org.springframework.transaction.annotation.Transactional;

                    @Service
                    class SignupService {
                        private static final String INSERT_MEMBER = "INSERT INTO signup.member (email) VALUES (?)";

                        private final JdbcTemplate jdbc;

                        SignupService(JdbcTemplate jdbc) {
                            this.jdbc = jdbc;
                        }

                        @Transactional
                        public void register(String email) {
                            jdbc.update(INSERT_MEMBER, email);
                            AfterCommit.run("welcome-mail", () -> welcome(email));
                        }

                        private void welcome(String email) {
                        }
                    }
                    """);
            Files.writeString(dir.resolve("SignupController.java"), """
                    package com.example.e2e.signup;

                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestParam;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class SignupController {
                        private final SignupService signups;

                        SignupController(SignupService signups) {
                            this.signups = signups;
                        }

                        @PostMapping("/signups")
                        void signUp(@RequestParam String email) {
                            signups.register(email);
                        }
                    }
                    """);
            // another package that imports the service's AfterCommit: a second import of the support one does not compile
            Path member = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/member"));
            Files.writeString(member.resolve("MemberService.java"), """
                    package com.example.e2e.member;

                    import com.example.e2e.signup.AfterCommit;
                    import org.springframework.jdbc.core.JdbcTemplate;
                    import org.springframework.stereotype.Service;
                    import org.springframework.transaction.annotation.Transactional;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestParam;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    @Service
                    class MemberService {
                        private static final String REMOVE_MEMBER = "DELETE FROM signup.member WHERE email = ?";

                        private final JdbcTemplate jdbc;

                        MemberService(JdbcTemplate jdbc) {
                            this.jdbc = jdbc;
                        }

                        @Transactional
                        @PostMapping("/members/remove")
                        public void remove(@RequestParam String email) {
                            jdbc.update(REMOVE_MEMBER, email);
                            AfterCommit.run("farewell-mail", () -> farewell(email));
                        }

                        private void farewell(String email) {
                        }
                    }
                    """);
        });
        String service = actual.get("src/main/java/com/example/e2e/signup/SignupService.java");
        assertThat(service).as("the write is logged (the rule ran on this file)").containsPattern("log\\.\\w+\\(\"[^\"]*(saved|inserted|created)");
        assertThat(service).as("no support AfterCommit over the service's own").doesNotContain("logging.AfterCommit")
                .contains("AfterCommit.run(\"welcome-mail\"");
        String member = actual.get("src/main/java/com/example/e2e/member/MemberService.java");
        assertThat(member).as("the write is logged").containsPattern("log\\.\\w+\\(\"[^\"]*(deleted|removed)");
        assertThat(member).as("no second AfterCommit import").doesNotContain("logging.AfterCommit");
    }

    /**
     * #251: a collection of objects logged whole is logged as its size; one the method itself treats as optional (it checks
     * it for null) gets a null-safe count, as {@code .size()} on it threw where SLF4J had printed "null".
     */
    @Test
    void aCollectionTheMethodChecksForNullIsCountedNullSafe() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/seat"));
            Files.writeString(dir.resolve("SeatController.java"), """
                    package com.example.e2e.seat;

                    import java.util.Collection;
                    import java.util.List;
                    import java.util.Set;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestParam;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class SeatController {
                        private static final Logger log = LoggerFactory.getLogger(SeatController.class);

                        record Seat(Long number) {
                        }

                        @PostMapping("/seats/pay")
                        void pay(@RequestParam(required = false) Collection<Seat> expectedSeats) {
                            List<Seat> actualSeats = new java.util.ArrayList<>(Set.of(new Seat(1L), new Seat(2L)));
                            boolean differ = expectedSeats != null && !Set.copyOf(expectedSeats).equals(Set.copyOf(actualSeats));
                            if (differ || actualSeats.isEmpty()) {
                                log.info("Refused seat pay (expected={}, actual={})", expectedSeats, actualSeats);
                                throw new IllegalStateException("the due changed");
                            }
                        }
                    }
                    """);
        });
        String seat = actual.get("src/main/java/com/example/e2e/seat/SeatController.java");
        assertThat(seat).as(seat).contains("expectedSeats == null ? null : expectedSeats.size()").contains("actualSeats.size()")
                .doesNotContain("actualSeats == null");
    }

    /**
     * #253: a catch that logs the exception's class and not its message withholds the message on purpose (a driver's raw
     * text can carry personal data); attaching the exception would log it after all. A plain WARN still gets it.
     */
    @Test
    void anExceptionLoggedByItsClassOnlyKeepsItsMessageOut() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/support"));
            Files.writeString(dir.resolve("LockController.java"), """
                    package com.example.e2e.support;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestParam;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    class LockController {
                        private static final Logger log = LoggerFactory.getLogger(LockController.class);

                        @PostMapping("/locks/release")
                        boolean release(@RequestParam String lockCode) {
                            try {
                                return unlock(lockCode);
                            } catch (RuntimeException e) {
                                log.warn("Lock release unavailable ({})", e.getClass().getSimpleName());
                                return false;
                            }
                        }

                        @PostMapping("/locks/renew")
                        boolean renew(@RequestParam String lockCode) {
                            try {
                                return unlock(lockCode);
                            } catch (RuntimeException e) {
                                log.warn("Lock renewal failed");
                                return false;
                            }
                        }

                        private boolean unlock(String lockCode) {
                            return !lockCode.isBlank();
                        }
                    }
                    """);
        });
        String lock = actual.get("src/main/java/com/example/e2e/support/LockController.java");
        assertThat(lock).as(lock).containsPattern("log\\.warn\\([^;]*e\\.getClass\\(\\)\\.getSimpleName\\(\\)\\)")
                .doesNotContainPattern("log\\.warn\\([^;]*getSimpleName\\(\\), e\\)");
        assertThat(lock).as("a WARN without the exception still gets it").containsPattern("log\\.warn\\(\"[^\"]*renew[^;]*, e\\);");
    }

    /**
     * A person rewords every line logast asked about (keeping the form it requires), then applies again: the result
     * must settle (a further apply changes nothing) and still pass the migration invariants.
     */
    /** logast shape: no business word leaves, the export compiles and gives the same findings as the original. */
    /**
     * Config fixes go where Spring Boot reads them (#47): .properties takes precedence over YAML in the same folder,
     * a profile-only document is not the base value, and a library module's application.yml is not the service's.
     */
    @Test
    void springConfigIsReadAndEditedWhereSpringReadsIt() throws IOException {
        // .properties sets the values: the fix changes them there (a YAML value would have no effect)
        Path app = tmp.resolve("props");
        copy(BEFORE, app);
        Path props = app.resolve("src/main/resources/application.properties");
        Files.writeString(props, "server.error.include-stacktrace=always\nserver.error.include-message=always\n#---\n"
                + "spring.config.activate.on-profile=dev\nserver.error.include-stacktrace=always\n");
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(props)).as("changed in the base document of the file Spring reads")
                .startsWith("server.error.include-stacktrace=never\nserver.error.include-message=always\n#---\n")
                .endsWith("spring.config.activate.on-profile=dev\nserver.error.include-stacktrace=always\n");
        assertThat(Files.readString(app.resolve("src/main/resources/application.yml"))).doesNotContain("include-stacktrace");
        String settledProps = Files.readString(props);
        String settledYml = Files.readString(app.resolve("src/main/resources/application.yml"));
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(props)).as("a second apply changes nothing").isEqualTo(settledProps);
        assertThat(Files.readString(app.resolve("src/main/resources/application.yml"))).isEqualTo(settledYml);
        String scan = run(app, "scan", app.toString(), "--classpath-file", CLASSPATH);
        assertThat(scan).as("include-message changes the response body: a decision, reported").contains("ERROR_DETAILS_EXPOSED")
                .contains("Decide on include-message").doesNotContain("Sets include-stacktrace");

        // #74: a later unconditional .properties document wins at runtime: the fix goes there, not into the first one
        Path later = tmp.resolve("props-later");
        copy(BEFORE, later);
        Path laterProps = later.resolve("src/main/resources/application.properties");
        Files.writeString(laterProps, "spring.application.name=sample\n#---\nserver.error.include-stacktrace=always\n#---\n"
                + "spring.config.activate.on-profile=dev\nserver.error.include-stacktrace=always\n");
        run(later, "apply", later.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(laterProps)).as("changed in the later document that sets it; profile document untouched")
                .isEqualTo("spring.application.name=sample\n#---\nserver.error.include-stacktrace=never\n#---\n"
                        + "spring.config.activate.on-profile=dev\nserver.error.include-stacktrace=always\n");
        run(later, "apply", later.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(laterProps)).as("a second apply changes nothing").contains("include-stacktrace=never\n#---")
                .doesNotContain("sample\nserver.error");
        assertThat(run(later, "scan", later.toString(), "--classpath-file", CLASSPATH)).doesNotContain("Sets include-stacktrace");

        // a value set only for one profile is not the service's value
        Path profile = tmp.resolve("profile");
        copy(BEFORE, profile);
        Path yml = profile.resolve("src/main/resources/application.yml");
        Files.writeString(yml, Files.readString(yml) + "---\nspring:\n  config:\n    activate:\n      on-profile: dev\n"
                + "server:\n  error:\n    include-stacktrace: always\n");
        assertThat(run(profile, "scan", profile.toString(), "--classpath-file", CLASSPATH)).doesNotContain("ERROR_DETAILS_EXPOSED");

        // a library module's application.yml (sorted first) is not the service's configuration, and no fix goes there
        Path modules = tmp.resolve("modules");
        copy(BEFORE, modules);
        Path lib = modules.resolve("aaa-lib/src/main/resources/application.yml");
        Files.createDirectories(lib.getParent());
        Files.writeString(lib, "server:\n  error:\n    include-stacktrace: always\n");
        String libScan = run(modules, "scan", modules.toString(), "--classpath-file", CLASSPATH);
        assertThat(libScan).doesNotContain("ERROR_DETAILS_EXPOSED").doesNotContain("aaa-lib/src/main/resources/application.yml");
    }

    /**
     * A key defined in a later unconditional document of application.yml (#47): Spring applies the documents top to
     * bottom, so the fix must change it there; written into the first document it has no effect and the finding stays.
     * The profile document after it keeps its own value. Every file must equal e2e/expected-config-later-document.
     */
    @Test
    void configFixLandsInTheDocumentThatDefinesTheKey() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("src/main/resources/application.yml");
            Files.writeString(yml, Files.readString(yml) + "---\nserver:\n  error:\n    include-stacktrace: always\n"
                    + "---\nspring:\n  config:\n    activate:\n      on-profile: dev\nserver:\n  error:\n    include-stacktrace: always\n");
        });
        String yml = actual.get("src/main/resources/application.yml");
        String[] docs = yml.split("(?m)^---\\s*$");
        assertThat(docs).hasSize(3);
        assertThat(docs[0]).as("not in the first document, where a later one would override it").doesNotContain("include-stacktrace");
        assertThat(docs[1]).as("changed in the document Spring uses").contains("include-stacktrace: never").doesNotContain("always");
        assertThat(docs[2]).as("the profile document keeps its value").contains("include-stacktrace: always");
        assertThat(actual.get("FINDINGS.txt")).doesNotContain("Sets include-stacktrace");
        golden(EXPECTED.resolveSibling("expected-config-later-document"), actual);
    }

    /**
     * Clients spring.http.clients.* does not reach (#48): Spring Boot applies the property only to the builders it
     * injects, not to {@code RestClient.create()} or {@code new RestTemplate()}. The property is set for the injected
     * builder of the fixture, and the hand-made clients stay reported where they are built. Every file must equal
     * e2e/expected-unconfigured-http-clients.
     */
    @Test
    void httpClientsTheTimeoutPropertyDoesNotReachStayReported() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/review/PartnerLookup.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.review;

                    import org.springframework.web.client.RestClient;
                    import org.springframework.web.client.RestTemplate;

                    class PartnerLookup {
                        String name(String partnerId) {
                            RestClient client = RestClient.create("http://partners");
                            return client.get().uri("/partners/{partnerId}", partnerId).retrieve().body(String.class);
                        }

                        String status(String partnerId) {
                            RestTemplate template = new RestTemplate();
                            return template.getForObject("http://partners/status/{partnerId}", String.class, partnerId);
                        }
                    }
                    """);
        });
        assertThat(actual.get("src/main/resources/application.yml")).as("the injected builder gets the property")
                .contains("read-timeout:");
        assertThat(actual.get("FINDINGS.txt")).as("the hand-made clients stay reported after the property is set")
                .contains("built from RestClient.create()").contains("built from new RestTemplate()");
        golden(EXPECTED.resolveSibling("expected-unconfigured-http-clients"), actual);
    }

    /**
     * #90, Spring's own resilience switches. {@code @Retryable} / {@code @ConcurrencyLimit} (Spring Framework 7) do
     * nothing without {@code @EnableResilientMethods}: logast adds it to the @SpringBootApplication class. With
     * {@code @EnableAsync} and {@code @EnableScheduling}, @Async runs on Boot's executor (unbounded queue) and the
     * @Scheduled jobs of the fixture share Boot's one-thread scheduler: both reported. An @Async naming its own executor
     * is not on Boot's. #41: an @Entity gets spring.jpa.properties.jakarta.persistence.query.timeout; a JdbcTemplate
     * created with {@code new} stays reported (spring.jdbc.template.* does not reach it), one that only wraps an
     * existing template does not. Every file must equal e2e/expected-spring-resilience.
     */
    @Test
    void springResilienceSwitchesAreTurnedOnOrReported() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/carrier"));
            Files.writeString(dir.resolve("CarrierClient.java"), """
                    package com.example.e2e.carrier;

                    import org.springframework.resilience.annotation.ConcurrencyLimit;
                    import org.springframework.resilience.annotation.Retryable;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class CarrierClient {
                        @Retryable(maxRetries = 2)
                        public String track(String parcelId) {
                            return "in transit";
                        }

                        @ConcurrencyLimit(4)
                        public String quote(String parcelId) {
                            return "4.20";
                        }
                    }
                    """);
            Files.writeString(dir.resolve("CarrierLabels.java"), """
                    package com.example.e2e.carrier;

                    import org.springframework.scheduling.annotation.Async;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class CarrierLabels {
                        @Async
                        public void print(String parcelId) {
                            System.out.println(parcelId);
                        }

                        @Async("labelExecutor")
                        public void reprint(String parcelId) {
                            System.out.println(parcelId);
                        }
                    }
                    """);
            Files.writeString(dir.resolve("CarrierConfig.java"), """
                    package com.example.e2e.carrier;

                    import org.springframework.context.annotation.Configuration;
                    import org.springframework.scheduling.annotation.EnableAsync;
                    import org.springframework.scheduling.annotation.EnableScheduling;

                    @Configuration
                    @EnableAsync
                    @EnableScheduling
                    public class CarrierConfig {
                    }
                    """);
            // #41: JPA gets its query timeout as a JPA property; a JdbcTemplate made by hand is out of the property's reach
            Files.writeString(dir.resolve("Consignment.java"), """
                    package com.example.e2e.carrier;

                    import jakarta.persistence.Entity;

                    @Entity
                    public class Consignment {
                        private String consignmentId;
                    }
                    """);
            Files.writeString(dir.resolve("CarrierRates.java"), """
                    package com.example.e2e.carrier;

                    import javax.sql.DataSource;
                    import org.springframework.jdbc.core.JdbcTemplate;
                    import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
                    import org.springframework.stereotype.Repository;

                    @Repository
                    public class CarrierRates {
                        private final JdbcTemplate jdbc;
                        private final NamedParameterJdbcTemplate named;

                        public CarrierRates(DataSource dataSource) {
                            this.jdbc = new JdbcTemplate(dataSource);
                            this.named = new NamedParameterJdbcTemplate(jdbc);
                        }

                        public Integer rate(String zone) {
                            return jdbc.queryForObject("SELECT rate FROM carrier_rate WHERE zone = ?", Integer.class, zone);
                        }
                    }
                    """);
        });
        assertThat(actual.get("src/main/resources/application.yml")).contains("jakarta.persistence.query.timeout: 300000");
        assertThat(actual.get("FINDINGS.txt")).contains("new JdbcTemplate(..) creates a JdbcTemplate of its own")
                .doesNotContain("new NamedParameterJdbcTemplate(..)");
        assertThat(actual.get("src/main/java/com/example/e2e/E2eApplication.java"))
                .contains("@EnableResilientMethods\n@EnableConfigurationProperties(RetrySettings.class)\n@SpringBootApplication");
        assertThat(actual.get("FINDINGS.txt")).contains("SCHEDULER_SINGLE_THREAD")
                .contains("Spring Boot's auto-configured executor").contains("CarrierLabels.print)")
                .doesNotContain("RETRY_INACTIVE");
        golden(EXPECTED.resolveSibling("expected-spring-resilience"), actual);
    }

    /**
     * #90 items 2, 6 and 7 (#29, #30): what a rollout, a slow dependency or a growing cache does to a service.
     * {@code server.shutdown: immediate} and a shutdown phase (20s) shorter than the transaction timeout (60s) are
     * reported (SHUTDOWN_NOT_GRACEFUL); the database in the liveness group (HEALTH_PROBE_MISCONFIGURED) and missing from
     * readiness (READINESS_WITHOUT_DATABASE, a decision); {@code WebClient.create()} and Apache's
     * {@code HttpClients.createDefault()} have no timeout Spring Boot could set (HTTP_CLIENT_NO_TIMEOUT), the ones
     * with a connector / RequestConfig do; {@code @EnableCaching} without a cache library keeps ConcurrentHashMaps that
     * never evict (CACHE_UNBOUNDED). Every file must equal e2e/expected-resilience-rollout; the resilience pack alone
     * reports the same.
     */
    @Test
    void rolloutReadinessClientsAndCachesAreReported() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, ROLLOUT_AND_CACHES);
        String findings = actual.get("FINDINGS.txt");
        List<String> expected = List.of("server.shutdown: immediate turns graceful shutdown off",
                "(spring.lifecycle.timeout-per-shutdown-phase), less than the service lets work run "
                        + "(spring.transaction.default-timeout = ",
                "The liveness group includes db", "The readiness group does not include the database",
                "HTTP client built from WebClient.create() without timeouts",
                "Apache HttpClient built with HttpClients.createDefault() without timeouts",
                "Caches without a size bound (no cache library is on the classpath");
        assertThat(findings).contains(expected).doesNotContain("HttpClients.custom()").doesNotContain("WebClient.builder()");
        golden(EXPECTED.resolveSibling("expected-resilience-rollout"), actual);

        // the resilience pack on its own reports the same
        Map<String, String> alone = migrate(tmp.resolve("resilience-only"), CLASSPATH, app -> {
            ROLLOUT_AND_CACHES.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [resilience]"));
        });
        assertThat(alone.get("FINDINGS.txt")).contains(expected);
    }

    /**
     * #105: retry where it is safe and missing, and not twice. A GET nothing retries is reported (RETRY_RECOMMENDED):
     * reached from a scheduled job with backoff settings from resilience.retry.defaults, from a request with at most one
     * quick retry inside the caller's timeout. A GET with @Retryable, a WebClient call with retryWhen and a POST (a
     * retry could repeat its side effect) are not. A @Retryable method calling another @Retryable method through its
     * bean multiplies the attempts (NESTED_RETRY). Every file must equal e2e/expected-retry-coverage; the resilience
     * pack alone reports the same.
     */
    @Test
    void idempotentCallsWithoutRetryAndNestedRetriesAreReported() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, RATE_RETRIES);
        String findings = actual.get("FINDINGS.txt");
        List<String> expected = List.of(
                "RateClient.current makes an idempotent HTTP call that nothing retries, reached from",
                "(scheduled job): one dropped connection or 503 fails the run",
                "RateClient.history makes an idempotent HTTP call that nothing retries, reached from",
                "(request): one dropped connection or 503 fails the request",
                "Retry it at most once, with a short backoff, inside the caller's timeout",
                "Retry it with backoff: @Retryable(maxRetriesString = \"${resilience.retry.defaults.max-retries}\"",
                "RateLedger.record retries and calls RateClient.margin, which retries again",
                // #109: self-invocation: the retry goes where the proxy sees the call; a retry it never sees is reported
                "RateSpread.spread calls RateSpread.fetch, which makes an idempotent HTTP call that nothing retries",
                "The retry on RateArchive.fetch never runs: it is private and only called from its own class");
        assertThat(findings).contains(expected).doesNotContain("RateClient.margin makes").doesNotContain("RateClient.submit makes")
                .doesNotContain("RateFeed.latest makes").doesNotContain("RateClient.margin retries and calls");
        golden(EXPECTED.resolveSibling("expected-retry-coverage"), actual);

        // #109: retry.yaml lists the recommended calls next to the usages; answered there, the next apply acts on them
        Path rated = tmp.resolve("app");
        Path retry = rated.resolve(".logast/decisions/retry.yaml");
        String listed = Files.readString(retry);
        assertThat(listed).as("candidates next to the usages, the nested retry noted at its usage")
                .contains("candidates:\n  RateClient.current:").contains("  RateClient.history:")
                .contains("    # retries inside RateClient.margin, which retries too");
        Files.writeString(retry, listed
                .replaceFirst("(RateClient\\.current:[^\n]*\n    retry: )\"\"", "$1no")
                // yes with its settings decided at once (no second round): its own block, starting at 2 retries
                .replaceFirst("(RateClient\\.history:[^\n]*\n    retry: )\"\"([^\n]*\n)",
                        "$1yes$2    specific: true\n    values:\n      max-retries: 2\n"));
        String third = run(rated, "apply", rated.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String trace = Files.readString(rated.resolve(".logast/reports/apply-trace.txt"));
        assertThat(trace.contains("== pass 2") ? trace.substring(trace.indexOf("== pass 2")) : "")
                .as("answered in one pass:\n" + trace).doesNotContain("applying");
        assertThat(run(rated, "apply", rated.toString(), "--auto", "--write", "--classpath-file", CLASSPATH))
                .as("a second apply changes nothing").contains("nothing to change");
        assertThat(third).doesNotContain("CHECK FAILED");
        Files.writeString(rated.resolve("FINDINGS.txt"), run(rated, "scan", rated.toString(), "--classpath-file", CLASSPATH));
        compile(rated);
        Map<String, String> decided = files(rated);
        assertThat(decided.get("src/main/java/com/example/e2e/rate/RateClient.java")).as("yes: retried, its values in application.yml")
                .contains("@Retryable(");
        assertThat(decided.get("FINDINGS.txt")).as("both answered: neither is recommended again")
                .doesNotContain("RateClient.current makes").doesNotContain("RateClient.history makes");
        assertThat(decided.get(".logast/decisions/retry.yaml")).as("no stays listed; yes is a usage now, with the candidate's settings")
                .contains("  RateClient.current:\n    retry: \"no\"")
                .contains("\n  RateClient.history:    # Spring Framework @Retryable, src/main/java/com/example/e2e/rate/RateClient.java:20\n"
                        + "    specific: true\n    values:\n      max-retries: 2\n");
        assertThat(decided.get("src/main/resources/application.yml")).as("the candidate's values, in the same apply")
                .contains("      rate-client:\n        history:\n          max-retries: 2\n");
        golden(EXPECTED.resolveSibling("expected-retry-decided"), decided);

        // the resilience pack on its own reports the same
        Map<String, String> alone = migrate(tmp.resolve("resilience-only"), CLASSPATH, app -> {
            RATE_RETRIES.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [resilience]"));
        });
        assertThat(alone.get("FINDINGS.txt")).contains(expected);
    }

    /**
     * #104: retry settings come from configuration. Literal attempts and delays of Spring Framework 7's and Spring
     * Retry's @Retryable move into application.yml: one shared block per kind (resilience.retry.defaults,
     * resilience.retry.spring-retry-defaults) with the most common settings, a block of its own
     * (resilience.retry.usages.<class>.<method>) for a usage whose settings differ, so nothing changes behaviour. The
     * annotations read them through placeholders (Framework: maxRetriesString = "${…}"; Spring Retry:
     * maxAttemptsExpression = "#{${…}}"), the generated RetrySettings record binds them, @EnableConfigurationProperties
     * registers it. A usage reading the team's own property is left alone. .logast/decisions/retry.yaml lists the usages: marking
     * one specific gives it its own block on the next apply, and the run after that changes nothing. Every file must
     * equal e2e/expected-retry-settings; the resilience pack alone gives the same code and configuration.
     */
    @Test
    void retrySettingsMoveIntoConfiguration() throws IOException {
        String classpath = libraryClasspath("spring-retry", SPRING_RETRY_STUBS).toString();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath, PARCEL_RETRIES);
        String client = actual.get("src/main/java/com/example/e2e/parcel/ParcelClient.java");
        String gateway = actual.get("src/main/java/com/example/e2e/parcel/ParcelGateway.java");
        String yml = actual.get("src/main/resources/application.yml");
        assertThat(client).contains("@Retryable(maxRetriesString = \"${resilience.retry.defaults.max-retries}\", "
                        + "delayString = \"${resilience.retry.defaults.delay}\")")
                .contains("@Retryable(value = IOException.class, timeUnit = TimeUnit.SECONDS, "
                        + "maxRetriesString = \"${resilience.retry.usages.parcel-client.label.max-retries}\"")
                .as("the team's own property").contains("@Retryable(maxRetriesString = \"${parcel.audit.retries:1}\")");
        assertThat(gateway).contains("maxAttemptsExpression = \"#{${resilience.retry.spring-retry-defaults.max-attempts}}\"")
                .contains("backoff = @Backoff(delayExpression = \"#{${resilience.retry.usages.parcel-gateway.cancel.delay}}\")")
                .contains("import org.springframework.retry.annotation.Backoff;");
        assertThat(yml).contains("""
                resilience:
                  retry:
                    defaults:
                      max-retries: 2
                      delay: 500ms
                """).contains("""
                        label:
                          max-retries: 5
                          delay: 2000ms
                          multiplier: 2.0
                """).contains("""
                    spring-retry-defaults:
                      max-attempts: 4
                      delay: 200
                      multiplier: 1.5
                """);
        assertThat(actual.get("src/main/java/com/example/e2e/RetrySettings.java"))
                .contains("@ConfigurationProperties(\"resilience.retry\")");
        assertThat(actual.get(MAIN_CLASS)).contains("@EnableConfigurationProperties(RetrySettings.class)\n@SpringBootApplication");
        assertThat(actual.get(".logast/decisions/retry.yaml")).contains("  ParcelClient.track:").contains("  ParcelClient.label:")
                .doesNotContain("ParcelClient.audit");
        assertThat(actual.get("OUTPUT.txt")).contains(".logast/decisions/retry.yaml (optional)");
        golden(EXPECTED.resolveSibling("expected-retry-settings"), actual);

        // marked specific: the next apply gives ParcelClient.track a block of its own, starting from the shared values
        Path app = tmp.resolve("app");
        Path work = app.resolve(".logast/decisions/retry.yaml");
        String marked = Files.readString(work).replaceFirst("(  ParcelClient\\.track:.*\\n    specific: )false", "$1true");
        assertThat(marked).isNotEqualTo(Files.readString(work));
        Files.writeString(work, marked);
        String apply = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        assertThat(apply).doesNotContain("CHECK FAILED");
        String moved = Files.readString(app.resolve("src/main/java/com/example/e2e/parcel/ParcelClient.java"));
        assertThat(moved).contains("@Retryable(maxRetriesString = \"${resilience.retry.usages.parcel-client.track.max-retries}\", "
                        + "delayString = \"${resilience.retry.usages.parcel-client.track.delay}\")\n    public String track")
                .as("the other usage stays on the shared settings")
                .contains("@Retryable(maxRetriesString = \"${resilience.retry.defaults.max-retries}\", "
                        + "delayString = \"${resilience.retry.defaults.delay}\")\n    public String quote");
        assertThat(Files.readString(app.resolve("src/main/resources/application.yml")))
                .contains("          multiplier: 2.0\n        track:\n          max-retries: 2\n          delay: 500ms\n");
        assertThat(Files.readString(work)).contains("  ParcelClient.track:    # Spring Framework @Retryable, "
                + "src/main/java/com/example/e2e/parcel/ParcelClient.java:11\n    specific: true\n");
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        assertThat(again).as("the run after that changes nothing").contains("nothing to change")
                .doesNotContain("CHECK FAILED");
        compile(app, "UTF-8", PLATFORM, extraClasses[0]);

        // the resilience pack on its own writes the same code and configuration
        Map<String, String> alone = migrate(tmp.resolve("resilience-only"), classpath, app2 -> {
            PARCEL_RETRIES.run(app2);
            Path policy = app2.resolve("logast.yml");
            Files.writeString(policy, Files.readString(policy).replaceFirst("(?m)^packs: .*$", "packs: [resilience]"));
        });
        for (String f : List.of("src/main/java/com/example/e2e/parcel/ParcelClient.java", "src/main/java/com/example/e2e/parcel/ParcelGateway.java",
                "src/main/java/com/example/e2e/RetrySettings.java", ".logast/decisions/retry.yaml")) {
            assertThat(alone.get(f)).as(f).isEqualTo(actual.get(f));
        }
        assertThat(alone.get("src/main/resources/application.yml")).contains("    spring-retry-defaults:\n      max-attempts: 4\n");
    }

    /**
     * #90 item 5 and the follow-ups of item 4 and 6. A @RabbitListener on Spring Boot's defaults requeues a message
     * whose listener throws without end (RABBIT_NO_ERROR_HANDLER); one with its own ackMode, or whose class throws
     * AmqpRejectAndDontRequeueException, is not reported. A @Retryable @Transactional method called from another
     * transaction joins it, so its retries run in a transaction already marked rollback-only (RETRY_IN_TRANSACTION);
     * REQUIRES_NEW, or no outer transaction, is fine. A WebClient built from the injected WebClient.Builder gets
     * Spring Boot's timeout properties: spring.http.clients.* on Boot 4 (with the RestClient), spring.http.reactiveclient.*
     * next to spring.http.client.* on Boot 3.5, and a report on Boot 3.4, which has no such property. Every file must
     * equal e2e/expected-resilience-messaging; the resilience pack alone reports the same.
     */
    @Test
    void poisonMessagesNestedRetriesAndWebClientTimeouts() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, STOCK);
        String findings = actual.get("FINDINGS.txt");
        List<String> expected = List.of("RabbitMQ listeners on the default error handling: a message whose listener throws is "
                        + "rejected and requeued, so a message that always fails is redelivered without end "
                        + "(PledgeMessages.onReturn, StockEvents.onReturn)",
                "StockWriter.reserve is @Retryable and @Transactional, but runs inside the transaction of StockLedger.book → "
                        + "StockWriter.reserve");
        assertThat(findings).contains(expected).doesNotContain("StockWriter.release is").doesNotContain("StockWriter.restock is")
                .doesNotContain("StockEvents.onAudit)").doesNotContain("StockRejects.onReject)");
        assertThat(actual.get("src/main/resources/application.yml")).contains("  http:\n    clients:\n      connect-timeout:")
                .doesNotContain("reactiveclient");
        golden(EXPECTED.resolveSibling("expected-resilience-messaging"), actual);

        // the resilience pack on its own reports the same
        Map<String, String> alone = migrate(tmp.resolve("resilience-only"), CLASSPATH, app -> {
            STOCK.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [resilience]"));
        });
        assertThat(alone.get("FINDINGS.txt")).contains(expected);

        // Spring Boot 3.5: the WebClient gets its own property group, the RestClient spring.http.client.*
        Map<String, String> boot35 = migrate(tmp.resolve("boot35"), CLASSPATH, app -> {
            STOCK.run(app);
            bootVersion("3.5.7").run(app);
        });
        assertThat(boot35.get("src/main/resources/application.yml"))
                .contains("    client:\n      connect-timeout: 5s\n      read-timeout: 30s\n")
                .contains("    reactiveclient:\n      connect-timeout: 5s\n      read-timeout: 30s\n")
                .doesNotContain("clients:");

        // Spring Boot 3.4 has no property for WebClient timeouts: reported instead
        Path boot34 = tmp.resolve("boot34");
        copy(BEFORE, boot34);
        STOCK.run(boot34);
        bootVersion("3.4.10").run(boot34);
        assertThat(run(boot34, "scan", boot34.toString(), "--classpath-file", CLASSPATH))
                .contains("WebClients without connect/read timeout").contains("Spring Boot 3.4 has no property for them")
                .contains("Sets spring.http.client.connect-timeout=");
    }

    /**
     * Java 22+ unnamed catch parameters (#44): {@code catch (X _)} cannot be passed on as a cause or logged, so neither
     * fix may write {@code _} into the code. Needs JDK 22+ to compile.
     */
    @Test
    void unnamedCatchParametersAreNotPassedOn() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(Runtime.version().feature() >= 22, "unnamed variables need JDK 22+");
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path f = app.resolve("src/main/java/com/example/e2e/web/UnnamedCatch.java");
        Files.writeString(f, """
                package com.example.e2e.web;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;

                public class UnnamedCatch {
                    private static final Logger log = LoggerFactory.getLogger(UnnamedCatch.class);

                    public int parse(String value) {
                        try {
                            return Integer.parseInt(value);
                        } catch (NumberFormatException _) {
                            throw new IllegalArgumentException("not a number: " + value);
                        }
                    }

                    public int parseOrZero(String value) {
                        try {
                            return Integer.parseInt(value);
                        } catch (NumberFormatException _) {
                            log.warn("Value parsing failed [value={}]", value);
                            return 0;
                        }
                    }
                }
                """);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).doesNotContain("CHECK FAILED");
        assertThat(Files.readString(f)).doesNotContain(", _)").doesNotContain("(_)");
        compile(app);
    }

    /**
     * Order ids are anchored to code, not to line numbers (#43): a line added at the top of every file shifts every
     * finding, and no id may change, so baselines, messages.yaml and --only keep matching.
     */
    @Test
    void orderIdsSurviveShiftedLines() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        java.util.function.Supplier<List<String>> ids = () -> {
            run(app, "scan", app.toString(), "--classpath-file", CLASSPATH);
            try {
                return java.util.regex.Pattern.compile("\"id\" ?: ?\"([A-Z]+-[0-9a-f]+)\"")
                        .matcher(Files.readString(app.resolve(".logast/reports/orders.json"))).results().map(r -> r.group(1)).sorted().toList();
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        List<String> before = ids.get();
        assertThat(before).as("the scan finds orders").hasSizeGreaterThan(50);
        try (var files = Files.walk(app.resolve("src"))) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                Files.writeString(f, Files.readString(f).replaceFirst("(?m)^(package [^;]+;)$", "$1\n"));
            }
        }
        assertThat(ids.get()).as("ids after a line was added above every finding").isEqualTo(before);
    }

    @Test
    void shapeExportHidesTheWordsAndKeepsTheFindings() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        run(app, "shape", app.toString(), "--classpath-file", CLASSPATH);
        Path shape = tmp.resolve("shape");
        copy(app.resolve(".logast/shape"), shape);
        // the libraries the export needs, by coordinate, Lombok included; no local paths
        String libraries = Files.readString(shape.resolve("libraries.txt"));
        assertThat(libraries).contains("org.slf4j:slf4j-api:").contains("org.projectlombok:lombok:").doesNotContain("/home/")
                .doesNotContain(System.getProperty("user.home"));
        try (var files = Files.walk(shape)) {
            for (Path f : files.filter(Files::isRegularFile).toList()) {
                String text = Files.readString(f).toLowerCase(java.util.Locale.ROOT) + f;
                // org.orchardlib stands in for a company library under a group of its own (#59): not a public one
                for (String word : List.of("pledge", "sponsorship", "stipend", "subsidy", "kiosk", "allot", "voucher", "orchardlib", "week")) {
                    assertThat(text).as(f + " still says " + word).doesNotContain(word);
                }
            }
        }
        compile(shape, "UTF-8", platformAsExported(app.resolve(".logast/shape-mapping.txt")));
        // findings per rule, from the json orders (the summary no longer lists rules, #101)
        java.util.function.Function<Path, List<String>> rules = root -> {
            Map<String, Integer> perRule = new TreeMap<>();
            try {
                dev.logast.orders.OrderJson.MAPPER.readTree(run(root, "scan", root.toString(), "--format", "json", "--classpath-file", CLASSPATH))
                        .forEach(o -> o.path("fixes").forEach(f -> perRule.merge(f.asText(), 1, Integer::sum)));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            return perRule.entrySet().stream().filter(e -> !e.getKey().equals("SETUP_SUPPORT_STARTER"))
                    .map(e -> e.getKey() + " " + e.getValue()).toList();
        };
        assertThat(rules.apply(shape)).as("the export finds what the original finds").isEqualTo(rules.apply(app));
    }

    @Test
    void rewordingTheGeneratedLinesConverges() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);

        Path fills = app.resolve(".logast/decisions/messages.yaml");
        var mapper = dev.logast.apply.DecisionYaml.MAPPER;
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(fills.toFile());
        int n = 0;
        for (var it = root.fields(); it.hasNext(); ) {
            var e = it.next();
            if (e.getKey().startsWith("_") || !(e.getValue() instanceof com.fasterxml.jackson.databind.node.ObjectNode entry)) {
                continue;
            }
            for (var f = entry.fieldNames(); f.hasNext(); ) {
                String slot = f.next();
                if (slot.startsWith("_") || slot.equals("args")) {
                    continue;
                }
                String hint = entry.path("_" + slot).asText("");
                java.util.regex.Matcher form = java.util.regex.Pattern.compile("must read as: (\\{subject} \\w+)").matcher(hint);
                entry.put(slot, form.find() ? form.group(1).replace("{subject}", "Reworded step " + (++n)) : "Reworded line " + (++n));
            }
        }
        Files.writeString(fills, dev.logast.apply.DecisionYaml.text(dev.logast.apply.DecisionYaml.header(fills), root));

        String second = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(second).as("the reworded lines are applied").doesNotContain("REJECTED").doesNotContain("CHECK FAILED");
        assertThat(third).as("nothing left to change after the rewording:\n" + third).contains("nothing to change").doesNotContain("CHECK FAILED");
        compile(app);
    }

    /** A person rewrites a generated line in the code, in their own words: logast must not add another one. */
    @Test
    void freelyRewordedLifecycleLinesAreRecognisedByTheirRole() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        Path job = app.resolve("src/main/java/com/example/e2e/pledge/PledgeCleanupJob.java");
        String text = Files.readString(job);
        assertThat(text).contains("\"Pledge cleanup started\"", "\"Pledge cleanup completed [pledgeCount={}]\"");
        Files.writeString(job, text.replace("\"Pledge cleanup started\"", "\"Nightly sweep begins\"")
                .replace("\"Pledge cleanup completed [pledgeCount={}]\"", "\"Nightly sweep done, closed {} pledges\""));

        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String after = Files.readString(job);
        assertThat(after).doesNotContain("Pledge cleanup started").doesNotContain("Pledge cleanup completed");
        assertThat(after.split("log\\.info\\(", -1).length - 1).as(after).isEqualTo(2);   // still one start, one end
    }

    /**
     * A service migrated by an earlier logast version has its scopes too low (calculate, calculateStipend). A new run
     * puts the scope at the top of the flow (processRow) and unwraps the old one that repeats its value (calculate gets
     * the same kioskData). #79: the scopes of one pledge of the matching list (calculateStipend, the subsidy check) are
     * not provably the row's pledge id: they stay and are reported for a decision.
     */
    @Test
    void scopesLeftTooLowByAnEarlierRunMoveUp() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path calc = app.resolve("src/main/java/com/example/e2e/stipend/StipendCalculator.java");
        // the calculator as an earlier logast version left it: scopes in calculate and calculateStipend
        Files.writeString(calc, """
                package com.example.e2e.stipend;

                import com.example.e2e.logging.MdcScope;
                import java.math.BigDecimal;
                import java.util.List;
                import java.util.Optional;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;

                public final class StipendCalculator {
                    private static final Logger log = LoggerFactory.getLogger(StipendCalculator.class);

                    private StipendCalculator() {
                    }

                    public static StipendOutcome calculate(KioskTotals kioskData, List<PledgeDetails> matchingPledges) {
                        try (var mdc = MdcScope.of("pledgeId", kioskData.pledgeId())) {
                            log.debug("Calculating stipend [kioskDay={}, matchingPledges={}]", kioskData.kioskDay(), matchingPledges.size());
                            if (matchingPledges.isEmpty()) {
                                log.debug("Pledge not found in the pledge list");
                                return new StipendOutcome(true, BigDecimal.ZERO);
                            }
                            return evaluateOutcome(kioskData, matchingPledges);
                        }
                    }

                    private static StipendOutcome evaluateOutcome(KioskTotals kioskData, List<PledgeDetails> sortedPledges) {
                        for (PledgeDetails pledge : sortedPledges) {
                            Optional<String> exclusion = validatePledge(kioskData, pledge);
                            if (exclusion.isEmpty()) {
                                return calculateStipend(kioskData, pledge);
                            }
                            log.trace("Pledge excluded [pledgeId={}, reason={}]", pledge.pledgeId(), exclusion.get());
                        }
                        return new StipendOutcome(true, BigDecimal.ZERO);
                    }

                    private static Optional<String> validatePledge(KioskTotals kioskData, PledgeDetails pledge) {
                        for (PledgeCheck check : PledgeChecks.all()) {
                            Optional<String> result = check.validate(pledge, kioskData);
                            if (result.isPresent()) {
                                return result;
                            }
                        }
                        return Optional.empty();
                    }

                    private static StipendOutcome calculateStipend(KioskTotals kioskData, PledgeDetails pledge) {
                        try (var mdc = MdcScope.of("pledgeId", pledge.pledgeId())) {
                            BigDecimal result = kioskData.totalDiscount().multiply(pledge.subsidyPercentage());
                            log.debug("Stipend calculated [kioskDay={}, result={}]", kioskData.kioskDay(), result);
                            return new StipendOutcome(false, result);
                        }
                    }
                }
                """);

        // and a check with a two-key scope (pledgeId + sponsorshipId), as earlier versions wrote them
        Path checks = app.resolve("src/main/java/com/example/e2e/stipend/PledgeChecks.java");
        Files.writeString(checks, Files.readString(checks)
                .replace("import java.util.List;", "import com.example.e2e.logging.MdcScope;\nimport java.util.List;")
                .replace("""
                                    log.trace(CHECK_LOG_MESSAGE, "subsidy", pledge.pledgeId(), pledge.sponsorshipId(), kioskData.kioskDay());
                                    if (pledge.subsidyPercentage() == null) {
                                        log.debug("No subsidy found [pledgeId={}, sponsorshipId={}]", pledge.pledgeId(), pledge.sponsorshipId());
                                        return Optional.of("NO_SUBSIDY");
                                    }
                                    return Optional.empty();
                        """, """
                                    try (var mdc = MdcScope.of("pledgeId", pledge.pledgeId(), "sponsorshipId", pledge.sponsorshipId())) {
                                        log.trace(CHECK_LOG_MESSAGE, "subsidy", pledge.pledgeId(), pledge.sponsorshipId(), kioskData.kioskDay());
                                        if (pledge.subsidyPercentage() == null) {
                                            log.debug("No subsidy found");
                                            return Optional.of("NO_SUBSIDY");
                                        }
                                        return Optional.empty();
                                    }
                        """));
        assertThat(Files.readString(checks)).as("test setup").contains("MdcScope.of(\"pledgeId\", pledge.pledgeId(), \"sponsorshipId\"");

        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).doesNotContain("CHECK FAILED");
        assertThat(Files.readString(app.resolve("src/main/java/com/example/e2e/stipend/TallyService.java")))
                .contains("MdcScope.of(\"pledgeId\", kioskData.pledgeId())");
        String calculator = Files.readString(calc);
        assertThat(calculator).as("the same expression on the parameter processRow passes: unwrapped")
                .doesNotContain("MdcScope.of(\"pledgeId\", kioskData.pledgeId())")
                .as("#79: one pledge of a list is not provably the row's pledge: kept and reported")
                .contains("MdcScope.of(\"pledgeId\", pledge.pledgeId())");
        assertThat(Files.readString(checks)).as(Files.readString(checks)).contains("MdcScope.of(\"pledgeId\", pledge.pledgeId(), \"sponsorshipId\"");
        String scan = run(app, "scan", app.toString(), "--classpath-file", CLASSPATH);
        assertThat(scan).contains("MDC_NESTED_KEY  src/main/java/com/example/e2e/stipend/StipendCalculator.java")
                .contains("MDC_NESTED_KEY  src/main/java/com/example/e2e/stipend/PledgeChecks.java");
        compile(app);
    }


    /**
     * e2e/platform as the receiver of a shape export rebuilds it: the company library (outside the public groups) with
     * its words replaced as the export's mapping says, the public stand-ins as they are.
     */
    static Path platformAsExported(Path mappingFile) throws IOException {
        Map<String, String> alias = new HashMap<>();
        for (String line : Files.readAllLines(mappingFile)) {
            int eq = line.indexOf(" = ");
            if (!line.startsWith("#") && eq > 0) {
                alias.put(line.substring(eq + 3), line.substring(0, eq));
            }
        }
        java.util.regex.Pattern word = java.util.regex.Pattern.compile("[A-Z]+(?![a-z])|[A-Z]?[a-z]+|[0-9]+");
        java.util.function.UnaryOperator<String> mapId = id -> javax.lang.model.SourceVersion.isKeyword(id) || id.equals("record")
                ? id : word.matcher(id).replaceAll(m -> {
            String w = m.group();
            String a = alias.get(w.toLowerCase(Locale.ROOT));
            return a == null ? w : w.length() > 1 && w.equals(w.toUpperCase(Locale.ROOT)) ? a.toUpperCase(Locale.ROOT)
                    : Character.isUpperCase(w.charAt(0)) ? Character.toUpperCase(a.charAt(0)) + a.substring(1) : a;
        });
        Path out = Files.createTempDirectory("logast-e2e-platform-shape");
        List<String> args = new ArrayList<>(List.of("-d", out.resolve("classes").toString()));
        try (Stream<Path> s = Files.walk(BEFORE.resolveSibling("platform"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "");
                String name = f.getFileName().toString().replace(".java", "");
                java.util.regex.Matcher pkg = java.util.regex.Pattern.compile("package\\s+([\\w.]+)").matcher(text);
                if (pkg.find() && !dev.logast.parse.PublicNames.publicName(pkg.group(1), List.of())) {
                    text = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*").matcher(text).replaceAll(m -> mapId.apply(m.group()));
                    name = mapId.apply(name);
                }
                Path dst = out.resolve("src").resolve(pkg.group(1)).resolve(name + ".java");
                Files.createDirectories(dst.getParent());
                Files.writeString(dst, text);
                args.add(dst.toString());
            }
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new))).as(err.toString()).isZero();
        return out.resolve("classes");
    }
}

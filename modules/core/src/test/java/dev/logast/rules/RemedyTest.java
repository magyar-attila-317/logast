package dev.logast.rules;

import dev.logast.Analysis;
import dev.logast.Fixtures;
import dev.logast.Traffic;
import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.WorkOrder;
import dev.logast.policy.Policy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #58 c, followability: a report-only finding tells the reader what to change. Doing exactly that must make the
 * finding go away, or the remedy and the rule disagree and the finding can never be closed. Each case is a small
 * project that fires the rule, and the same project with the note's remedy applied, which must not.
 *
 * <p>A remedy logast does not recognise yet is a {@link #stillFires known gap}: the test asserts that it still fires
 * and names the issue, so it fails (and must be turned into a plain remedy) once the rule learns it.
 */
class RemedyTest {
    /** #271: a team's policy that chooses the resilience pack's timeouts, so they are written, not only proposed. */
    private static final String TIMEOUTS_CHOSEN = "resilience:\n  httpConnectTimeout: 5s\n  httpReadTimeout: 30s\n  dbQueryTimeout: 5m\n";

    private static final String PACKS = "packs: [logging, tracing, metrics, resilience, errors, audit]\n";

    @TempDir
    Path dir;
    private int projects;

    /**
     * Writes a project (a logast.yaml with every pack unless the files bring their own, and its .logast/decisions/traffic.yaml if
     * the files bring one) and returns its orders.
     */
    private List<WorkOrder> scan(Map<String, String> files) throws IOException {
        return scan(files, List.of());
    }

    private List<WorkOrder> scan(Map<String, String> files, List<Path> extraClasspath) throws IOException {
        Path root = Files.createDirectories(dir.resolve("p" + projects++));
        Map<String, String> all = new LinkedHashMap<>(Map.of("logast.yaml", PACKS,
                "src/main/resources/application.yml", "spring:\n  application:\n    name: remedy\n"));
        all.putAll(files);
        for (Map.Entry<String, String> f : all.entrySet()) {
            Path p = root.resolve(f.getKey());
            Files.createDirectories(p.getParent());
            Files.writeString(p, f.getValue());
        }
        Policy policy = Policy.resolve(root, null);
        List<Path> classpath = new java.util.ArrayList<>(Fixtures.classpath());
        classpath.addAll(extraClasspath);
        return Rules.scan(Analysis.run(root, classpath, policy).withTraffic(Traffic.load(root, null))).orders();
    }

    /** Compiles stand-ins for a library missing from the fixture's classpath into a jar (logast ignores class folders). */
    private Path stubJar(Map<String, String> sources) throws IOException {
        Path src = dir.resolve("stubs/src");
        Path out = Files.createDirectories(dir.resolve("stubs/classes"));
        List<String> args = new java.util.ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Fixtures.classpath().stream().map(Path::toString).toList())));
        for (Map.Entry<String, String> e : sources.entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        java.io.ByteArrayOutputStream err = new java.io.ByteArrayOutputStream();
        assertThat(javax.tools.ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as("stubs compile:\n" + err).isZero();
        Path jar = dir.resolve("stubs/stubs.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar));
             java.util.stream.Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        return jar;
    }

    /** The rules a project reports. */
    private Set<String> fired(Map<String, String> files) throws IOException {
        return RuleLedgerTest.mentioned(scan(files));
    }

    private static Map<String, String> with(Map<String, String> base, String... pathsAndTexts) {
        Map<String, String> out = new LinkedHashMap<>(base);
        for (int i = 0; i < pathsAndTexts.length; i += 2) {
            if (pathsAndTexts[i + 1] == null) {
                out.remove(pathsAndTexts[i]);   // the file left out
            } else {
                out.put(pathsAndTexts[i], pathsAndTexts[i + 1]);
            }
        }
        return out;
    }

    private void fires(String rule, Map<String, String> before) throws IOException {
        assertThat(fired(before)).as(rule + " fires before the remedy").contains(rule);
    }

    private void gone(String rule, String remedy, Map<String, String> after) throws IOException {
        assertThat(fired(after)).as(rule + " is gone after the remedy: " + remedy).doesNotContain(rule);
    }

    /** A remedy the note names that the rule does not recognise yet (issue in {@code why}). */
    private void stillFires(String rule, String remedy, String why, Map<String, String> after) throws IOException {
        assertThat(why).containsPattern("#\\d+");
        assertThat(fired(after)).as(rule + " still fires after the remedy (" + remedy + "): " + why
                + ". If the rule recognises it now, make this a plain remedy").contains(rule);
    }

    /**
     * A remedy after which logast makes the change itself (the done-when line says so): the report-only finding becomes
     * an AUTO order of the same rule.
     */
    private void becomesAuto(String rule, String remedy, Map<String, String> after) throws IOException {
        List<WorkOrder> orders = scan(after).stream().filter(o -> o.rule().equals(rule)).toList();
        assertThat(orders).as(rule + " is no longer report-only after the remedy: " + remedy).isNotEmpty()
                .noneMatch(WorkOrder::reportOnly);
    }

    private static String java(String name) {
        return "src/main/java/x/" + name + ".java";
    }

    // ---- KAFKA_NO_ERROR_HANDLER ------------------------------------------------------------------------------------

    @Test
    void kafkaListenerWithACommonErrorHandlerBean() throws IOException {
        Map<String, String> before = Map.of(java("AckListener"), """
                package x;

                import org.springframework.kafka.annotation.KafkaListener;
                import org.springframework.stereotype.Component;

                @Component
                public class AckListener {
                    @KafkaListener(topics = "acks")
                    public void onAck(String payload) {
                        System.out.println(payload);
                    }
                }
                """);
        fires(RuleCatalog.KAFKA_NO_ERROR_HANDLER, before);
        gone(RuleCatalog.KAFKA_NO_ERROR_HANDLER, "a CommonErrorHandler bean with a dead-letter recoverer", with(before, java("KafkaErrors"), """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.kafka.core.KafkaTemplate;
                import org.springframework.kafka.listener.CommonErrorHandler;
                import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
                import org.springframework.kafka.listener.DefaultErrorHandler;
                import org.springframework.util.backoff.ExponentialBackOff;

                @Configuration
                public class KafkaErrors {
                    @Bean
                    CommonErrorHandler kafkaErrorHandler(KafkaTemplate<Object, Object> template) {
                        return new DefaultErrorHandler(new DeadLetterPublishingRecoverer(template), new ExponentialBackOff(1000, 2));
                    }
                }
                """));
    }

    // ---- RABBIT_NO_ERROR_HANDLER -----------------------------------------------------------------------------------

    private static final String RETURN_LISTENER = """
            package x;

            import org.springframework.amqp.rabbit.annotation.RabbitListener;
            import org.springframework.stereotype.Component;

            @Component
            public class ReturnListener {
                @RabbitListener(queues = "returns"%s)
                public void onReturn(String payload) {
                    %s
                }
            }
            """;

    @Test
    void rabbitListenerRetriedOrRejectedForGood() throws IOException {
        Map<String, String> before = Map.of(java("ReturnListener"), RETURN_LISTENER.formatted("", "System.out.println(payload);"));
        fires(RuleCatalog.RABBIT_NO_ERROR_HANDLER, before);
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "listener retries", with(before, YML,
                CONFIG + "  rabbitmq:\n    listener:\n      simple:\n        retry:\n          enabled: true\n"));
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "default-requeue-rejected: false", with(before, YML,
                CONFIG + "  rabbitmq:\n    listener:\n      simple:\n        default-requeue-rejected: false\n"));
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "retries of the direct container", with(before, YML,
                CONFIG + "  rabbitmq:\n    listener:\n      type: direct\n      direct:\n        retry:\n          enabled: true\n"));
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "a container factory that does not requeue", with(before, java("RabbitConfig"), """
                package x;

                import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class RabbitConfig {
                    @Bean
                    SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory() {
                        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
                        factory.setDefaultRequeueRejected(false);
                        return factory;
                    }
                }
                """));
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "AmqpRejectAndDontRequeueException", with(before, java("ReturnListener"),
                RETURN_LISTENER.formatted("", "throw new org.springframework.amqp.AmqpRejectAndDontRequeueException(payload);")));
        gone(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "manual acknowledgement", with(before, java("ReturnListener"),
                RETURN_LISTENER.formatted(", ackMode = \"MANUAL\"", "System.out.println(payload);")));
        // retries switched on for the other container type do not reach this one
        fires(RuleCatalog.RABBIT_NO_ERROR_HANDLER, with(before, YML,
                CONFIG + "  rabbitmq:\n    listener:\n      direct:\n        retry:\n          enabled: true\n"));
    }

    // ---- RETRY_IN_TRANSACTION --------------------------------------------------------------------------------------

    private static final String SEATS = """
            package x;

            import org.springframework.resilience.annotation.Retryable;
            import org.springframework.stereotype.Component;
            import org.springframework.transaction.annotation.Propagation;
            import org.springframework.transaction.annotation.Transactional;

            @Component
            public class Seats {
                %s
                public int hold(String seatId) {
                    return 1;
                }
            }
            """;
    private static final String BOOKING = """
            package x;

            import org.springframework.resilience.annotation.Retryable;
            import org.springframework.stereotype.Service;
            import org.springframework.transaction.annotation.Transactional;

            @Service
            public class Booking {
                private final Seats seats;

                public Booking(Seats seats) {
                    this.seats = seats;
                }

                %s
                public int book(String seatId) {
                    return seats.hold(seatId);
                }
            }
            """;

    @Test
    void retryWrapsTheWholeTransaction() throws IOException {
        Map<String, String> before = Map.of(java("Seats"), SEATS.formatted("@Retryable @Transactional"),
                java("Booking"), BOOKING.formatted("@Transactional"));
        fires(RuleCatalog.RETRY_IN_TRANSACTION, before);
        gone(RuleCatalog.RETRY_IN_TRANSACTION, "a transaction of its own per attempt", with(before, java("Seats"),
                SEATS.formatted("@Retryable @Transactional(propagation = Propagation.REQUIRES_NEW)")));
        gone(RuleCatalog.RETRY_IN_TRANSACTION, "the retry moved to the method that starts the transaction", with(before,
                java("Seats"), SEATS.formatted("@Transactional"), java("Booking"), BOOKING.formatted("@Retryable @Transactional")));
        gone(RuleCatalog.RETRY_IN_TRANSACTION, "no outer transaction", with(before, java("Booking"), BOOKING.formatted("")));
    }

    // ---- PROBLEM_DETAILS_DISABLED ----------------------------------------------------------------------------------

    @Test
    void problemDetailsByPropertyOrByAdvice() throws IOException {
        Map<String, String> before = Map.of(java("ParcelController"), """
                package x;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ParcelController {
                    @GetMapping("/parcels/{parcelId}")
                    public String parcel(@PathVariable String parcelId) {
                        return parcelId;
                    }
                }
                """);
        fires(RuleCatalog.PROBLEM_DETAILS_DISABLED, before);
        gone(RuleCatalog.PROBLEM_DETAILS_DISABLED, "spring.mvc.problemdetails.enabled: true", with(before,
                "src/main/resources/application.yml", """
                        spring:
                          application:
                            name: remedy
                          mvc:
                            problemdetails:
                              enabled: true
                        """));
        gone(RuleCatalog.PROBLEM_DETAILS_DISABLED, "an advice extending ResponseEntityExceptionHandler", with(before, java("ApiErrors"), """
                package x;

                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;

                @RestControllerAdvice
                public class ApiErrors extends ResponseEntityExceptionHandler {
                }
                """));
    }

    // ---- SCHEDULED_WITHOUT_LOCK ------------------------------------------------------------------------------------

    @Test
    void scheduledJobWithALockOrOnASingleInstance() throws IOException {
        String job = """
                package x;

                %simport org.springframework.scheduling.annotation.Scheduled;
                import org.springframework.stereotype.Component;

                @Component
                public class SweepJob {
                    @Scheduled(fixedDelay = 60000)
                    %spublic void sweep() {
                        System.out.println("sweep");
                    }
                }
                """;
        Map<String, String> before = Map.of(java("SweepJob"), job.formatted("", ""));
        fires(RuleCatalog.SCHEDULED_WITHOUT_LOCK, before);
        // ShedLock is not on the fixture's classpath: the annotation stays unresolved and is matched by its name
        gone(RuleCatalog.SCHEDULED_WITHOUT_LOCK, "@SchedulerLock", Map.of(java("SweepJob"), job.formatted(
                "import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;\n",
                "@SchedulerLock(name = \"sweep\")\n    ")));
        gone(RuleCatalog.SCHEDULED_WITHOUT_LOCK, "resilience.singleInstance: true", with(before,
                "logast.yaml", PACKS + "resilience:\n  singleInstance: true\n"));
    }

    // ---- DATA_CHANGES_UNAUDITED ------------------------------------------------------------------------------------

    @Test
    void entityWithLastModifiedByAndAnAuditor() throws IOException {
        String parcel = """
                package x;

                import org.springframework.data.annotation.CreatedBy;
                import org.springframework.data.annotation.Id;
                import org.springframework.data.annotation.LastModifiedBy;

                public class Parcel {
                    @Id
                    private String id;
                    private String status;
                %s}
                """;
        Map<String, String> before = Map.of(java("Parcel"), parcel.formatted(""), java("ParcelRepository"), """
                package x;

                import org.springframework.data.repository.CrudRepository;

                public interface ParcelRepository extends CrudRepository<Parcel, String> {
                }
                """);
        fires(RuleCatalog.DATA_CHANGES_UNAUDITED, before);
        Map<String, String> audited = with(before, java("Parcel"), parcel.formatted("""
                    @CreatedBy
                    private String createdBy;
                    @LastModifiedBy
                    private String lastModifiedBy;
                """));
        // half the remedy: the fields alone stay empty without an AuditorAware, which is reported in turn
        fires(RuleCatalog.DATA_CHANGES_UNAUDITED, audited);
        gone(RuleCatalog.DATA_CHANGES_UNAUDITED, "@CreatedBy / @LastModifiedBy and an AuditorAware bean", with(audited, java("Auditing"), """
                package x;

                import java.util.Optional;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.data.domain.AuditorAware;

                @Configuration
                public class Auditing {
                    @Bean
                    AuditorAware<String> auditor() {
                        return () -> Optional.of("system");
                    }
                }
                """));
    }

    /** #92: a bulk statement on an audited entity's table bypasses auditing, unless it sets the editor column itself. */
    @Test
    void bulkUpdateSetsTheEditor() throws IOException {
        String writer = """
                package x;

                import org.springframework.jdbc.core.JdbcTemplate;

                public class ParcelWriter {
                    private final JdbcTemplate jdbc;

                    public ParcelWriter(JdbcTemplate jdbc) {
                        this.jdbc = jdbc;
                    }

                    public int hold(String parcelId, String by) {
                        return jdbc.update(%s, parcelId);
                    }
                }
                """;
        Map<String, String> audited = Map.of(java("Parcel"), """
                package x;

                import org.springframework.data.annotation.Id;
                import org.springframework.data.annotation.LastModifiedBy;

                public class Parcel {
                    @Id
                    private String id;
                    @LastModifiedBy
                    private String lastModifiedBy;
                }
                """, java("ParcelRepository"), """
                package x;

                import org.springframework.data.repository.CrudRepository;

                public interface ParcelRepository extends CrudRepository<Parcel, String> {
                }
                """, java("Auditing"), """
                package x;

                import java.util.Optional;
                import org.springframework.context.annotation.Bean;
                import org.springframework.data.domain.AuditorAware;

                public class Auditing {
                    @Bean
                    AuditorAware<String> auditor() {
                        return () -> Optional.of("system");
                    }
                }
                """);
        fires(RuleCatalog.DATA_CHANGES_UNAUDITED, with(audited, java("ParcelWriter"),
                writer.formatted("\"update parcel set status = 'HELD' where id = ?\"")));
        gone(RuleCatalog.DATA_CHANGES_UNAUDITED, "the statement sets the @LastModifiedBy column", with(audited, java("ParcelWriter"),
                writer.formatted("\"update parcel set status = 'HELD', last_modified_by = ? where id = ?\", by")));
    }

    // ---- AUDIT_SECURITY_EVENTS -------------------------------------------------------------------------------------

    /** Stand-ins for Spring Security and Actuator's audit types, which the fixture's classpath does not have. */
    private static final Map<String, String> SECURITY_STUBS = Map.of(
            "org/springframework/security/authentication/event/AbstractAuthenticationEvent.java", """
                    package org.springframework.security.authentication.event;

                    public abstract class AbstractAuthenticationEvent extends org.springframework.context.ApplicationEvent {
                        protected AbstractAuthenticationEvent(Object source) {
                            super(source);
                        }
                    }
                    """,
            "org/springframework/security/authorization/event/AuthorizationEvent.java", """
                    package org.springframework.security.authorization.event;

                    public class AuthorizationEvent extends org.springframework.context.ApplicationEvent {
                        public AuthorizationEvent(Object source) {
                            super(source);
                        }
                    }
                    """,
            "org/springframework/security/authorization/AuthorizationEventPublisher.java", """
                    package org.springframework.security.authorization;

                    public interface AuthorizationEventPublisher {
                    }
                    """,
            "org/springframework/boot/actuate/audit/AuditEventRepository.java", """
                    package org.springframework.boot.actuate.audit;

                    public interface AuditEventRepository {
                    }
                    """,
            "org/springframework/boot/actuate/audit/InMemoryAuditEventRepository.java", """
                    package org.springframework.boot.actuate.audit;

                    public class InMemoryAuditEventRepository implements AuditEventRepository {
                    }
                    """);

    private Set<String> securityTitles(List<Path> cp, String... pathsAndTexts) throws IOException {
        return scan(with(Map.of(), pathsAndTexts), cp).stream().filter(o -> o.rule().equals(RuleCatalog.AUDIT_SECURITY_EVENTS))
                .map(WorkOrder::title).collect(java.util.stream.Collectors.toSet());
    }

    /**
     * #92: security events recorded nowhere durable. Nothing at all fires; Boot's in-memory repository is reported
     * (Boot recommends it only for development), under a dev profile it does not count; a repository of the service's
     * own is the remedy. A listener for authorization events needs an AuthorizationEventPublisher bean.
     */
    @Test
    void securityEventsRecordedDurably() throws IOException {
        List<Path> cp = List.of(stubJar(SECURITY_STUBS));
        String config = """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.context.annotation.Profile;
                import org.springframework.boot.actuate.audit.InMemoryAuditEventRepository;

                @Configuration
                public class AuditConfig {
                    @Bean
                    %s
                    InMemoryAuditEventRepository auditEvents() {
                        return new InMemoryAuditEventRepository();
                    }
                }
                """;
        assertThat(securityTitles(cp, java("Plain"), "package x;\n\npublic class Plain {\n}\n"))
                .singleElement().asString().contains("nothing records failed logins");
        assertThat(securityTitles(cp, java("AuditConfig"), config.formatted("")))
                .singleElement().asString().contains("recorded in an InMemoryAuditEventRepository (@Bean AuditConfig.auditEvents)");
        assertThat(securityTitles(cp, java("AuditConfig"), config.formatted("@Profile(\"dev\")")))
                .as("under a dev profile it is no production record, and not reported as one")
                .singleElement().asString().contains("nothing records failed logins");
        assertThat(securityTitles(cp, java("AuditConfig"), config.formatted(""), java("DurableAuditEvents"), """
                package x;

                import org.springframework.boot.actuate.audit.AuditEventRepository;

                public class DurableAuditEvents implements AuditEventRepository {
                }
                """)).as("a durable repository of its own").isEmpty();

        String listener = """
                package x;

                import org.springframework.context.event.EventListener;
                import org.springframework.security.authentication.event.AbstractAuthenticationEvent;
                import org.springframework.security.authorization.event.AuthorizationEvent;

                public class SecurityAudit {
                    @EventListener
                    public void onLogin(AbstractAuthenticationEvent event) {
                    }

                    @EventListener
                    public void onAccess(AuthorizationEvent event) {
                    }
                }
                """;
        assertThat(securityTitles(cp, java("SecurityAudit"), listener)).singleElement().asString()
                .contains("SecurityAudit.onAccess listens for authorization events, but no AuthorizationEventPublisher bean");
        assertThat(securityTitles(cp, java("SecurityAudit"), listener, java("Publishing"), """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.security.authorization.AuthorizationEventPublisher;

                public class Publishing {
                    @Bean
                    AuthorizationEventPublisher authorizationEventPublisher() {
                        return new AuthorizationEventPublisher() {
                        };
                    }
                }
                """)).as("with an AuthorizationEventPublisher bean").isEmpty();
    }

    // ---- UNBOUNDED_EXECUTOR ----------------------------------------------------------------------------------------

    @Test
    void springExecutorWithAQueueCapacity() throws IOException {
        String config = """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

                @Configuration
                public class Executors {
                    @Bean
                    ThreadPoolTaskExecutor exportExecutor() {
                        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
                        executor.setMaxPoolSize(4);
                %s        return executor;
                    }
                }
                """;
        fires(RuleCatalog.UNBOUNDED_EXECUTOR, Map.of(java("Executors"), config.formatted("")));
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "setQueueCapacity(..)", Map.of(java("Executors"),
                config.formatted("        executor.setQueueCapacity(100);\n")));
    }

    // ---- UNBOUNDED_EXECUTOR (Spring Boot's executor behind @Async) and SCHEDULER_SINGLE_THREAD (#90) -----------------

    private static final String BOOT_APP = """
            package x;

            import org.springframework.boot.autoconfigure.SpringBootApplication;
            import org.springframework.scheduling.annotation.EnableAsync;
            import org.springframework.scheduling.annotation.EnableScheduling;

            @SpringBootApplication
            @EnableAsync
            @EnableScheduling
            public class ParcelApp {
            }
            """;

    private static final String PARCEL_JOBS = """
            package x;

            import org.springframework.scheduling.annotation.Async;
            import org.springframework.scheduling.annotation.Scheduled;
            import org.springframework.stereotype.Component;

            @Component
            public class ParcelJobs {
                @Async
                public void label(String parcelId) {
                    System.out.println(parcelId);
                }

                @Scheduled(fixedDelay = 60000)
                public void sweep() {
                    System.out.println("sweep");
                }

                @Scheduled(cron = "0 0 * * * *")
                public void archive() {
                    System.out.println("archive");
                }
            }
            """;

    private static final String CONFIG = "spring:\n  application:\n    name: remedy\n";

    @Test
    void asyncOnBootsExecutorWithABoundedQueue() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), BOOT_APP, java("ParcelJobs"), PARCEL_JOBS);
        fires(RuleCatalog.UNBOUNDED_EXECUTOR, before);
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "spring.task.execution.pool.queue-capacity", with(before, "src/main/resources/application.yml",
                CONFIG + "  task:\n    execution:\n      pool:\n        queue-capacity: 100\n        max-size: 16\n"));
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "virtual threads", with(before, "src/main/resources/application.yml",
                CONFIG + "  threads:\n    virtual:\n      enabled: true\n"));
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "an Executor bean of its own", with(before, java("AsyncConfig"), """
                package x;

                import java.util.concurrent.ArrayBlockingQueue;
                import java.util.concurrent.ExecutorService;
                import java.util.concurrent.ThreadPoolExecutor;
                import java.util.concurrent.TimeUnit;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class AsyncConfig {
                    @Bean
                    ExecutorService labelExecutor() {
                        return new ThreadPoolExecutor(2, 4, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(100));
                    }
                }
                """));
        // without @EnableAsync the annotation does nothing, and Boot's executor is not behind it
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "no @EnableAsync", with(before, java("ParcelApp"), BOOT_APP.replace("@EnableAsync\n", "")));
    }

    @Test
    void scheduledJobsWithAPoolOfTheirOwn() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), BOOT_APP, java("ParcelJobs"), PARCEL_JOBS);
        fires(RuleCatalog.SCHEDULER_SINGLE_THREAD, before);
        gone(RuleCatalog.SCHEDULER_SINGLE_THREAD, "spring.task.scheduling.pool.size", with(before, "src/main/resources/application.yml",
                CONFIG + "  task:\n    scheduling:\n      pool:\n        size: 2\n"));
        gone(RuleCatalog.SCHEDULER_SINGLE_THREAD, "virtual threads", with(before, "src/main/resources/application.yml",
                CONFIG + "  threads:\n    virtual:\n      enabled: true\n"));
        gone(RuleCatalog.SCHEDULER_SINGLE_THREAD, "a TaskScheduler bean of its own", with(before, java("SchedulingConfig"), """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

                @Configuration
                public class SchedulingConfig {
                    @Bean
                    ThreadPoolTaskScheduler taskScheduler() {
                        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
                        scheduler.setPoolSize(4);
                        return scheduler;
                    }
                }
                """));
        // one job cannot delay another
        gone(RuleCatalog.SCHEDULER_SINGLE_THREAD, "a single job", with(before, java("ParcelJobs"),
                PARCEL_JOBS.replace("    @Scheduled(cron = \"0 0 * * * *\")\n", "")));
    }

    // ---- rollout and readiness (#29, #30, #90 item 2), unbounded caches (#90 item 7) ----------------------------------

    private static final String PARCEL_APP = """
            package x;

            import org.springframework.boot.autoconfigure.SpringBootApplication;

            @SpringBootApplication
            public class ParcelApp {
            }
            """;

    private static final String PARCEL_API = """
            package x;

            import javax.sql.DataSource;
            import org.springframework.jdbc.core.JdbcTemplate;
            import org.springframework.web.bind.annotation.GetMapping;
            import org.springframework.web.bind.annotation.PathVariable;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class ParcelApi {
                private final JdbcTemplate jdbc;

                public ParcelApi(JdbcTemplate jdbc) {
                    this.jdbc = jdbc;
                }

                @GetMapping("/parcels/{id}")
                public String status(@PathVariable String id) {
                    return jdbc.queryForObject("SELECT status FROM parcel WHERE id = ?", String.class, id);
                }
            }
            """;

    private static final String YML = "src/main/resources/application.yml";

    @Test
    void gracefulShutdownLongerThanTheWork() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), PARCEL_APP, java("ParcelApi"), PARCEL_API,
                YML, CONFIG + "server:\n  shutdown: immediate\n");
        fires(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, before);
        gone(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "graceful is the default", with(before, YML, CONFIG));
        gone(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "server.shutdown: graceful", with(before, YML, CONFIG + "server:\n  shutdown: graceful\n"));
        gone(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "a library: no @SpringBootApplication", with(before, java("ParcelApp"), "package x;\n"));

        // the default phase (30s) is shorter than a transaction may run
        Map<String, String> longWork = with(before, YML, CONFIG + "  transaction:\n    default-timeout: 60\n");
        fires(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, longWork);
        gone(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "a phase longer than the transaction timeout", with(longWork, YML,
                CONFIG + "  transaction:\n    default-timeout: 60\n  lifecycle:\n    timeout-per-shutdown-phase: 90s\n"));
        gone(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "a shorter transaction timeout", with(longWork, YML,
                CONFIG + "  transaction:\n    default-timeout: 20s\n"));
        fires(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, with(before, YML, CONFIG + "  lifecycle:\n    timeout-per-shutdown-phase: 10s\n"
                + "  http:\n    clients:\n      connect-timeout: 2s\n      read-timeout: 15s\n"));
    }

    @Test
    void healthProbesOnAndLivenessKeptToTheInstance() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), PARCEL_APP, java("ParcelApi"), PARCEL_API, YML, CONFIG
                + "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n          include: livenessState,db\n"
                + "        readiness:\n          include: readinessState,db\n");
        fires(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, before);
        gone(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "liveness: livenessState only", with(before, YML, CONFIG
                + "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n          include: livenessState\n"
                + "        readiness:\n          include: readinessState,db\n"));
        Map<String, String> off = with(before, YML, CONFIG
                + "management:\n  endpoint:\n    health:\n      probes:\n        enabled: false\n");
        fires(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, off);
        gone(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "probes left on", with(before, YML, CONFIG
                + "management:\n  endpoint:\n    health:\n      probes:\n        enabled: true\n"));
        gone(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "a library: no @SpringBootApplication", with(off, java("ParcelApp"), "package x;\n"));
    }

    @Test
    void readinessWithTheDatabaseOrDecidedAgainst() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), PARCEL_APP, java("ParcelApi"), PARCEL_API, YML, CONFIG
                + "management:\n  endpoints:\n    web:\n      exposure:\n        include: health\n");
        fires(RuleCatalog.READINESS_WITHOUT_DATABASE, before);
        gone(RuleCatalog.READINESS_WITHOUT_DATABASE, "readiness includes db", with(before, YML, CONFIG
                + "management:\n  endpoint:\n    health:\n      group:\n        readiness:\n          include: readinessState,db\n"));
        gone(RuleCatalog.READINESS_WITHOUT_DATABASE, "decided against: the rule switched off", with(before, "logast.yaml",
                PACKS + "rules:\n  READINESS_WITHOUT_DATABASE:\n    enabled: false\n"));
        gone(RuleCatalog.READINESS_WITHOUT_DATABASE, "no Actuator", with(before, YML, CONFIG));
        gone(RuleCatalog.READINESS_WITHOUT_DATABASE, "a library: no @SpringBootApplication", with(before, java("ParcelApp"), "package x;\n"));
    }

    @Test
    void cachesWithASizeBound() throws IOException {
        Map<String, String> before = Map.of(java("ParcelApp"), PARCEL_APP.replace("@SpringBootApplication\n",
                        "@SpringBootApplication\n@org.springframework.cache.annotation.EnableCaching\n"),
                java("ParcelApi"), PARCEL_API);
        fires(RuleCatalog.CACHE_UNBOUNDED, before);
        gone(RuleCatalog.CACHE_UNBOUNDED, "Caffeine with maximumSize", with(before, YML,
                CONFIG + "  cache:\n    type: caffeine\n    caffeine:\n      spec: maximumSize=500,expireAfterWrite=10m\n"));
        fires(RuleCatalog.CACHE_UNBOUNDED, with(before, YML,
                CONFIG + "  cache:\n    type: caffeine\n    caffeine:\n      spec: expireAfterWrite=10m\n"));
        fires(RuleCatalog.CACHE_UNBOUNDED, with(before, YML, CONFIG + "  cache:\n    type: simple\n"));
        gone(RuleCatalog.CACHE_UNBOUNDED, "Redis", with(before, YML, CONFIG + "  cache:\n    type: redis\n"));
        gone(RuleCatalog.CACHE_UNBOUNDED, "a cache library in the build with a bounded spec", with(before,
                "build.gradle.kts", "dependencies {\n    implementation(\"com.github.ben-manes.caffeine:caffeine\")\n}\n",
                YML, CONFIG + "  cache:\n    caffeine:\n      spec: maximumSize=500\n"));
        gone(RuleCatalog.CACHE_UNBOUNDED, "a bounded CaffeineCacheManager bean", with(before, java("CacheConfig"), """
                package x;

                import org.springframework.cache.caffeine.CaffeineCacheManager;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class CacheConfig {
                    @Bean
                    CaffeineCacheManager cacheManager() {
                        CaffeineCacheManager manager = new CaffeineCacheManager();
                        manager.setCacheSpecification("maximumSize=500");
                        return manager;
                    }
                }
                """));
        gone(RuleCatalog.CACHE_UNBOUNDED, "no @EnableCaching", with(before, java("ParcelApp"), PARCEL_APP));
    }

    // ---- RETRY_RECOMMENDED, NESTED_RETRY (#105) --------------------------------------------------------------------

    private static final String QUOTE_CLIENT = """
            package x;

            import org.springframework.resilience.annotation.Retryable;
            import org.springframework.stereotype.Component;
            import org.springframework.web.client.RestClient;

            @Component
            public class QuoteClient {
                private final RestClient rest = RestClient.create("http://quotes");

                RETRY
                public String quote(String code) {
                    return rest.VERB().uri("/quotes/{code}", code).retrieve().body(String.class);
                }
            }
            """;
    private static final String QUOTE_JOB = """
            package x;

            import org.springframework.resilience.annotation.Retryable;
            import org.springframework.scheduling.annotation.Scheduled;
            import org.springframework.stereotype.Component;

            @Component
            public class QuoteJob {
                private final QuoteClient client;

                public QuoteJob(QuoteClient client) {
                    this.client = client;
                }

                RETRY
                @Scheduled(fixedDelay = 60000)
                public void refresh() {
                    System.out.println(client.quote("EUR"));
                }
            }
            """;

    private static String quoteClient(String retry, String verb) {
        return QUOTE_CLIENT.replace("RETRY", retry).replace("VERB", verb);
    }

    @Test
    void idempotentCallRetriedOnItsPath() throws IOException {
        Map<String, String> before = Map.of(java("QuoteClient"), quoteClient("", "get"), java("QuoteJob"), QUOTE_JOB.replace("RETRY", ""));
        fires(RuleCatalog.RETRY_RECOMMENDED, before);
        fires(RuleCatalog.RETRY_RECOMMENDED, with(before, "logast.yaml", "packs: [resilience]\n"));
        gone(RuleCatalog.RETRY_RECOMMENDED, "@Retryable on the client method", with(before, java("QuoteClient"),
                quoteClient("@Retryable(maxRetries = 2)", "get")));
        gone(RuleCatalog.RETRY_RECOMMENDED, "@Retryable on the caller", with(before, java("QuoteJob"),
                QUOTE_JOB.replace("RETRY", "@Retryable(maxRetries = 2)")));
        gone(RuleCatalog.RETRY_RECOMMENDED, "not idempotent: a POST is never reported", with(before, java("QuoteClient"),
                quoteClient("", "post")));
    }

    /** #24: support.repository: added next to the starter, inside the build's repositories, or said for settings. */
    @Test
    void theStartersRepositoryComesWithIt() throws IOException {
        String policy = PACKS + "support:\n  repository: https://nexus.example.com/repository/maven-releases/\n";
        String job = QUOTE_JOB.replace("RETRY", "");
        java.util.function.Function<Map<String, String>, String> starterEdits = files -> {
            try {
                return scan(files).stream().filter(o -> o.rule().equals(RuleCatalog.SETUP_SUPPORT_STARTER))
                        .flatMap(o -> o.edits().stream()).map(e -> e.text()).reduce("", String::concat)
                        + scan(files).stream().filter(o -> o.rule().equals(RuleCatalog.SETUP_SUPPORT_STARTER))
                        .map(o -> o.suggestion()).reduce("", String::concat);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        String inside = starterEdits.apply(Map.of("logast.yaml", policy, java("QuoteJob"), job,
                "build.gradle.kts", "plugins { java }\n\nrepositories {\n    mavenCentral()\n}\n\ndependencies {\n}\n"));
        assertThat(inside).contains("\n    maven { url = uri(\"https://nexus.example.com/repository/maven-releases/\") }")
                .doesNotContain("repositories {\n    maven");
        String block = starterEdits.apply(Map.of("logast.yaml", policy, java("QuoteJob"), job,
                "build.gradle", "plugins { id 'java' }\n\ndependencies {\n}\n"));
        assertThat(block).contains("repositories {\n    maven { url 'https://nexus.example.com/repository/maven-releases/' }\n}\n");
        String settings = starterEdits.apply(Map.of("logast.yaml", policy, java("QuoteJob"), job,
                "build.gradle.kts", "plugins { java }\n\ndependencies {\n}\n",
                "settings.gradle.kts", "dependencyResolutionManagement {\n    repositories { mavenCentral() }\n}\n"));
        assertThat(settings).as("central repositories: said, not written").doesNotContain("\n    maven { url")
                .doesNotContain("repositories {\n    maven")
                .contains("add maven { url = uri(\"https://nexus.example.com/repository/maven-releases/\") } to dependencyResolutionManagement");
    }

    private static final String SHIPMENT_LOG = """
            package x;

            import org.slf4j.Logger;
            import org.slf4j.LoggerFactory;

            class ShipmentLog {
                private static final Logger log = LoggerFactory.getLogger(ShipmentLog.class);

                void shipped(String order, String orderId) {
                    log.info("Shipment sent [PLAIN={}]", order);
                    log.atInfo().addKeyValue("order.id", orderId).log("Shipment confirmed");
                }
            }
            """;

    /** #18: a field and its dotted sub-field: the search index maps the first as an object, a plain value is rejected. */
    @Test
    void aFieldAndItsDottedSubFieldConflict() throws IOException {
        Map<String, String> before = Map.of(java("ShipmentLog"), SHIPMENT_LOG.replace("PLAIN", "order"),
                "logast.yaml", "logging:\n  keyStyle: keep\n");
        fires(RuleCatalog.LOG_KEY_NESTING_CONFLICT, before);
        gone(RuleCatalog.LOG_KEY_NESTING_CONFLICT, "the plain value named order.ref", with(before, java("ShipmentLog"),
                SHIPMENT_LOG.replace("PLAIN", "order.ref")));
    }

    /** The client's public method makes the call through a private helper it calls on itself (#109). */
    private static final String SELF_CALLING_CLIENT = """
            package x;

            import org.springframework.resilience.annotation.Retryable;
            import org.springframework.stereotype.Component;
            import org.springframework.web.client.RestClient;

            @Component
            public class QuoteClient {
                private final RestClient rest = RestClient.create("http://quotes");

                OUTER
                public String quote(String code) {
                    return fetch(code);
                }

                INNER
                private String fetch(String code) {
                    return rest.get().uri("/quotes/{code}", code).retrieve().body(String.class);
                }
            }
            """;

    /**
     * #109: a retry annotation works only through the Spring proxy (self-invocation bypasses it; private methods cannot
     * be advised: Spring Framework reference, Understanding AOP Proxies). The recommendation goes where other beans call,
     * and a retry that never runs is reported.
     */
    @Test
    void retryGoesWhereTheProxySeesTheCall() throws IOException {
        Map<String, String> before = Map.of(java("QuoteClient"), SELF_CALLING_CLIENT.replace("OUTER", "").replace("INNER", ""),
                java("QuoteJob"), QUOTE_JOB.replace("RETRY", ""));
        List<WorkOrder> orders = scan(before);
        assertThat(orders.stream().filter(o -> o.rule().equals(RuleCatalog.RETRY_RECOMMENDED)).map(WorkOrder::title).toList())
                .as("recommended on the method the job calls, not on the private helper")
                .singleElement().asString().startsWith("QuoteClient.quote calls QuoteClient.fetch, which makes an idempotent HTTP call")
                .contains("the Spring proxy skips that call, so the retry goes here");

        Map<String, String> bypassed = with(before, java("QuoteClient"), SELF_CALLING_CLIENT.replace("OUTER", "")
                .replace("INNER", "@Retryable(maxRetries = 2)"));
        fires(RuleCatalog.RETRY_BYPASSED, bypassed);
        assertThat(scan(bypassed).stream().filter(o -> o.rule().equals(RuleCatalog.RETRY_BYPASSED)).map(WorkOrder::suggestion).toList())
                .singleElement().asString().startsWith("Put the annotation on QuoteClient.quote, which other beans call");
        gone(RuleCatalog.RETRY_BYPASSED, "the annotation on the method other beans call", with(before, java("QuoteClient"),
                SELF_CALLING_CLIENT.replace("OUTER", "@Retryable(maxRetries = 2)").replace("INNER", "")));
        gone(RuleCatalog.RETRY_BYPASSED, "a retried method other beans call", with(before, java("QuoteClient"),
                quoteClient("@Retryable(maxRetries = 2)", "get")));
    }

    @Test
    void retryAtOneLayerOnly() throws IOException {
        Map<String, String> before = Map.of(java("QuoteClient"), quoteClient("@Retryable(maxRetries = 2)", "get"),
                java("QuoteJob"), QUOTE_JOB.replace("RETRY", "@Retryable(maxRetries = 2)"));
        fires(RuleCatalog.NESTED_RETRY, before);
        fires(RuleCatalog.NESTED_RETRY, with(before, "logast.yaml", "packs: [resilience]\n"));
        gone(RuleCatalog.NESTED_RETRY, "the outer retry removed", with(before, java("QuoteJob"), QUOTE_JOB.replace("RETRY", "")));
        gone(RuleCatalog.NESTED_RETRY, "the inner retry removed", with(before, java("QuoteClient"), quoteClient("", "get")));
    }

    // ---- RETRY_INACTIVE (#90) --------------------------------------------------------------------------------------

    @Test
    void retryAnnotationsWithTheirEnablingAnnotation() throws IOException {
        String client = """
                package x;

                import org.springframework.resilience.annotation.ConcurrencyLimit;
                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class CarrierClient {
                    @Retryable(maxRetries = 2)
                    public String track(String parcelId) {
                        return parcelId;
                    }

                    @ConcurrencyLimit(4)
                    public String quote(String parcelId) {
                        return parcelId;
                    }
                }
                """;
        String app = """
                package x;

                import org.springframework.boot.autoconfigure.SpringBootApplication;
                ENABLE_IMPORT
                ENABLE
                @SpringBootApplication
                public class ParcelApp {
                }
                """;
        Map<String, String> before = Map.of(java("CarrierClient"), client, java("ParcelApp"), app.replace("ENABLE_IMPORT\n", "")
                .replace("ENABLE\n", ""));
        List<WorkOrder> orders = scan(before).stream().filter(o -> o.rule().equals(RuleCatalog.RETRY_INACTIVE)).toList();
        assertThat(orders).singleElement().satisfies(o -> {
            assertThat(o.reportOnly()).as("the enabling annotation goes onto the @SpringBootApplication class").isFalse();
            assertThat(o.edits()).anySatisfy(e -> assertThat(e.text()).isEqualTo("@EnableResilientMethods\n"));
        });
        gone(RuleCatalog.RETRY_INACTIVE, "@EnableResilientMethods", with(before, java("ParcelApp"), app
                .replace("ENABLE_IMPORT", "import org.springframework.resilience.annotation.EnableResilientMethods;")
                .replace("ENABLE", "@EnableResilientMethods")));
        gone(RuleCatalog.RETRY_INACTIVE, "the post-processor beans", with(before, java("ResilienceConfig"), """
                package x;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.ConcurrencyLimitBeanPostProcessor;
                import org.springframework.resilience.annotation.RetryAnnotationBeanPostProcessor;

                @Configuration
                public class ResilienceConfig {
                    @Bean
                    static RetryAnnotationBeanPostProcessor retryProcessor() {
                        return new RetryAnnotationBeanPostProcessor();
                    }

                    @Bean
                    static ConcurrencyLimitBeanPostProcessor limitProcessor() {
                        return new ConcurrencyLimitBeanPostProcessor();
                    }
                }
                """));
        // no @SpringBootApplication class to put it on: reported only
        assertThat(scan(Map.of(java("CarrierClient"), client))).filteredOn(o -> o.rule().equals(RuleCatalog.RETRY_INACTIVE))
                .singleElement().satisfies(o -> assertThat(o.reportOnly()).isTrue());
    }

    @Test
    void springRetryWithEnableRetry() throws IOException {
        // Spring Retry is not on the fixture's classpath: the annotation is told apart from Framework 7's by its import
        String client = """
                package x;

                import org.springframework.retry.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class CarrierClient {
                    @Retryable
                    public String track(String parcelId) {
                        return parcelId;
                    }
                }
                """;
        String app = """
                package x;

                import org.springframework.boot.autoconfigure.SpringBootApplication;
                import org.springframework.retry.annotation.EnableRetry;

                ENABLE
                @SpringBootApplication
                public class ParcelApp {
                }
                """;
        Map<String, String> before = Map.of(java("CarrierClient"), client, java("ParcelApp"), app.replace("ENABLE\n", ""));
        // nor is AspectJ, which Spring Retry's annotations need at runtime: reported, not applied
        assertThat(scan(before)).filteredOn(o -> o.rule().equals(RuleCatalog.RETRY_INACTIVE)).singleElement()
                .satisfies(o -> assertThat(o.reportOnly()).isTrue());
        gone(RuleCatalog.RETRY_INACTIVE, "@EnableRetry", with(before, java("ParcelApp"), app.replace("ENABLE", "@EnableRetry")));
    }

    // ---- BLOCKING_WAIT_UNBOUNDED -----------------------------------------------------------------------------------

    @Test
    void requestWaitsWithABound() throws IOException {
        String controller = """
                package x;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.TimeUnit;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class QuoteController {
                    @GetMapping("/quote")
                    public String quote() throws Exception {
                        CompletableFuture<String> quote = CompletableFuture.supplyAsync(() -> "quote");
                        return %s;
                    }
                }
                """;
        fires(RuleCatalog.BLOCKING_WAIT_UNBOUNDED, Map.of(java("QuoteController"), controller.formatted("quote.join()")));
        gone(RuleCatalog.BLOCKING_WAIT_UNBOUNDED, "get(5, TimeUnit.SECONDS)", Map.of(java("QuoteController"),
                controller.formatted("quote.get(5, TimeUnit.SECONDS)")));
        gone(RuleCatalog.BLOCKING_WAIT_UNBOUNDED, "orTimeout(..) (#82)", Map.of(java("QuoteController"),
                controller.formatted("quote.orTimeout(5, TimeUnit.SECONDS).join()")));
        gone(RuleCatalog.BLOCKING_WAIT_UNBOUNDED, "a bounded wait on the future first (#82)", Map.of(java("QuoteController"),
                controller.replace("return %s;", "CompletableFuture.allOf(quote).get(5, TimeUnit.SECONDS);\n"
                        + "        return quote.join();")));
    }

    // ---- REMOTE_CALL_IN_TRANSACTION --------------------------------------------------------------------------------

    @Test
    void remoteCallAfterCommit() throws IOException {
        String booking = """
                package x;

                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;
                import org.springframework.transaction.support.TransactionSynchronization;
                import org.springframework.transaction.support.TransactionSynchronizationManager;
                import org.springframework.web.client.RestClient;

                @Service
                public class Booking {
                    private final JdbcTemplate jdbc;
                    private final RestClient carrier;
                    private final ApplicationEventPublisher events;

                    public Booking(JdbcTemplate jdbc, RestClient.Builder builder, ApplicationEventPublisher events) {
                        this.jdbc = jdbc;
                        this.carrier = builder.baseUrl("http://carrier").build();
                        this.events = events;
                    }

                    @Transactional
                    public void book(String parcelId) {
                        jdbc.update("UPDATE parcel SET booked = TRUE WHERE id = ?", parcelId);
                %s    }

                    public void notifyCarrier(String parcelId) {
                        carrier.post().uri("/bookings/{id}", parcelId).retrieve().toBodilessEntity();
                    }
                }
                """;
        fires(RuleCatalog.REMOTE_CALL_IN_TRANSACTION, Map.of(java("Booking"), booking.formatted("""
                        notifyCarrier(parcelId);
                """)));
        gone(RuleCatalog.REMOTE_CALL_IN_TRANSACTION, "@TransactionalEventListener", Map.of(java("Booking"), booking.formatted("""
                        events.publishEvent(new Booked(parcelId));
                """), java("Booked"), "package x;\n\npublic record Booked(String parcelId) {\n}\n", java("CarrierNotifier"), """
                package x;

                import org.springframework.stereotype.Component;
                import org.springframework.transaction.event.TransactionalEventListener;

                @Component
                public class CarrierNotifier {
                    private final Booking booking;

                    public CarrierNotifier(Booking booking) {
                        this.booking = booking;
                    }

                    @TransactionalEventListener
                    public void onBooked(Booked event) {
                        booking.notifyCarrier(event.parcelId());
                    }
                }
                """));
        gone(RuleCatalog.REMOTE_CALL_IN_TRANSACTION, "TransactionSynchronization.afterCommit", Map.of(java("Booking"), booking.formatted("""
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                notifyCarrier(parcelId);
                            }
                        });
                """)));
    }

    // ---- ASYNC_CONTEXT_LOSS ----------------------------------------------------------------------------------------

    @Test
    void asyncWorkOnASpringTaskExecutor() throws IOException {
        String controller = """
                package x;

                import java.util.concurrent.CompletableFuture;
                import java.util.concurrent.Executor;
                import org.springframework.core.task.TaskExecutor;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class RefreshController {
                    private final Executor pool;
                    private final TaskExecutor tasks;

                    public RefreshController(Executor pool, TaskExecutor tasks) {
                        this.pool = pool;
                        this.tasks = tasks;
                    }

                    @GetMapping("/refresh")
                    public void refresh() {
                        CompletableFuture.runAsync(() -> System.out.println("refresh")%s);
                    }
                }
                """;
        // the starter's ContextExecutors.wrap(Executor) returns a plain Executor
        String wrap = "package x;\n\nimport java.util.concurrent.Executor;\n\npublic final class ContextExecutors {\n"
                + "    public static Executor wrap(Executor delegate) {\n        return delegate;\n    }\n}\n";
        fires(RuleCatalog.ASYNC_CONTEXT_LOSS, Map.of(java("RefreshController"), controller.formatted("")));
        gone(RuleCatalog.ASYNC_CONTEXT_LOSS, "a Spring TaskExecutor bean", Map.of(java("RefreshController"), controller.formatted(", tasks")));
        gone(RuleCatalog.ASYNC_CONTEXT_LOSS, "ContextExecutors.wrap(executor)", Map.of(java("RefreshController"), controller.formatted(", ContextExecutors.wrap(pool)"), java("ContextExecutors"), wrap));
    }

    // ---- AUDIT_LOG_MIXED -------------------------------------------------------------------------------------------

    @Test
    void auditRecordsOnTheirOwnLogger() throws IOException {
        String auditLog = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class AuditLog {
                    private static final Logger log = LoggerFactory.getLogger(AuditLog.class);
                %s
                    public void record(String action, String target) {
                        %s.info("Audit record written [action={}, target={}]", action, target);
                    }

                    public void checkCapacity(int limit) {
                        log.warn("Audit store is almost full [limit={}]", limit);
                    }
                }
                """;
        Map<String, String> before = Map.of(java("AuditLog"), auditLog.formatted("", "log"), java("ParcelService"), """
                package x;

                import org.springframework.stereotype.Service;

                @Service
                public class ParcelService {
                    private final AuditLog audit;

                    public ParcelService(AuditLog audit) {
                        this.audit = audit;
                    }

                    public void close(String parcelId) {
                        audit.record("parcel.close", parcelId);
                    }
                }
                """);
        fires(RuleCatalog.AUDIT_LOG_MIXED, before);
        String auditLogger = "    private static final Logger AUDIT = LoggerFactory.getLogger(\"audit\");\n";
        gone(RuleCatalog.AUDIT_LOG_MIXED, "the records on their own logger", with(before, java("AuditLog"),
                auditLog.formatted(auditLogger, "AUDIT")));
        // near miss: the diagnostics moved to the audit logger with the records, so they leave the application log
        fires(RuleCatalog.AUDIT_LOG_MIXED, with(before, java("AuditLog"),
                auditLog.formatted(auditLogger, "AUDIT").replace("log.warn", "AUDIT.warn")));
    }

    // ---- AUDIT_MISSING, AUDIT_FAILURES_UNRECORDED, AUDIT_RECORD_INCOMPLETE -----------------------------------------

    /** A DELETE endpoint (an auditable action by default) with BODY as its body and PARAMS after the path variable. */
    private static final String PARCEL_CONTROLLER = """
            package x;

            import java.security.Principal;
            import org.springframework.web.bind.annotation.DeleteMapping;
            import org.springframework.web.bind.annotation.PathVariable;
            import org.springframework.web.bind.annotation.RestController;

            @RestController
            public class ParcelController {
                private final ParcelStore store;
                private final ParcelAudit audit;

                public ParcelController(ParcelStore store, ParcelAudit audit) {
                    this.store = store;
                    this.audit = audit;
                }

                @DeleteMapping("/parcels/{parcelId}")
                public void delete(@PathVariable String parcelIdPARAMS) {
            BODY    }
            }
            """;

    private static Map<String, String> parcelController(String params, String body, String audit) {
        return Map.of(java("ParcelController"), PARCEL_CONTROLLER.replace("PARAMS", params).replace("BODY", body),
                java("ParcelStore"), """
                        package x;

                        import java.util.Map;
                        import java.util.concurrent.ConcurrentHashMap;
                        import org.springframework.stereotype.Component;

                        @Component
                        public class ParcelStore {
                            private final Map<String, String> parcels = new ConcurrentHashMap<>();

                            public void remove(String parcelId) {
                                parcels.remove(parcelId);
                            }
                        }
                        """, java("ParcelAudit"), audit);
    }

    /** An audit class (named *Audit*) whose records go to a store, not to a log. */
    private static final String PARCEL_AUDIT = """
            package x;

            import java.util.List;
            import java.util.concurrent.CopyOnWriteArrayList;
            import org.slf4j.MDC;
            import org.springframework.stereotype.Component;

            @Component
            public class ParcelAudit {
                private final List<String> entries = new CopyOnWriteArrayList<>();

                public void record(String action, String parcelId, String actor) {
                    entries.add(MDC.get("traceId") + " " + actor + " " + action + " " + parcelId);
                }

                public void record(String action, String parcelId) {
                    entries.add(MDC.get("traceId") + " " + action + " " + parcelId);
                }
            }
            """;

    @Test
    void auditableActionRecordsAnAuditEvent() throws IOException {
        fires(RuleCatalog.AUDIT_MISSING, parcelController("", "        store.remove(parcelId);\n", PARCEL_AUDIT));
        gone(RuleCatalog.AUDIT_MISSING, "an audit event with actor and the affected id", parcelController(", Principal principal", """
                        store.remove(parcelId);
                        audit.record("parcel.delete", parcelId, principal.getName());
                """, PARCEL_AUDIT));
    }

    @Test
    void auditRecordsTheFailedAttemptToo() throws IOException {
        fires(RuleCatalog.AUDIT_FAILURES_UNRECORDED, parcelController(", Principal principal", """
                        store.remove(parcelId);
                        audit.record("parcel.delete", parcelId, principal.getName());
                """, PARCEL_AUDIT));
        gone(RuleCatalog.AUDIT_FAILURES_UNRECORDED, "the audit call in a finally", parcelController(", Principal principal", """
                        try {
                            store.remove(parcelId);
                        } finally {
                            audit.record("parcel.delete", parcelId, principal.getName());
                        }
                """, PARCEL_AUDIT));
        gone(RuleCatalog.AUDIT_FAILURES_UNRECORDED, "the audit call in a catch", parcelController(", Principal principal", """
                        try {
                            store.remove(parcelId);
                        } catch (RuntimeException e) {
                            audit.record("parcel.delete.failed", parcelId, principal.getName());
                            throw e;
                        }
                        audit.record("parcel.delete", parcelId, principal.getName());
                """, PARCEL_AUDIT));
        gone(RuleCatalog.AUDIT_FAILURES_UNRECORDED, "the attempt recorded before the work", parcelController(", Principal principal", """
                        audit.record("parcel.delete", parcelId, principal.getName());
                        store.remove(parcelId);
                """, PARCEL_AUDIT));
    }

    @Test
    void auditRecordSaysWhoDidIt() throws IOException {
        Map<String, String> before = parcelController("", """
                        audit.record("parcel.delete.done", parcelId);
                        store.remove(parcelId);
                """, PARCEL_AUDIT);
        fires(RuleCatalog.AUDIT_RECORD_INCOMPLETE, before);
        gone(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "the acting user from a Principal parameter", parcelController(", Principal principal", """
                        audit.record("parcel.delete.done", parcelId, principal.getName());
                        store.remove(parcelId);
                """, PARCEL_AUDIT));
        // Spring Security is not on the fixture's classpath: SecurityContextHolder stays unresolved, read by its name
        gone(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "the audit method reads the user itself", with(before, java("ParcelAudit"),
                PARCEL_AUDIT.replace("""
                                public void record(String action, String parcelId) {
                                    entries.add(MDC.get("traceId") + " " + action + " " + parcelId);
                                }
                            """, """
                                public void record(String action, String parcelId) {
                                    String actor = org.springframework.security.core.context.SecurityContextHolder.getContext()
                                            .getAuthentication().getName();
                                    entries.add(MDC.get("traceId") + " " + actor + " " + action + " " + parcelId);
                                }
                            """)));
    }

    @Test
    void auditRecordStatesOutcomeAndRequest() throws IOException {
        String audit = """
                package x;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.slf4j.MDC;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelAudit {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    public void record(String action, String parcelId, String actorOUTCOME) {
                        entries.add(TRACEactor + " " + action + " " + parcelId);
                    }
                }
                """;
        String call = """
                        audit.record("parcel.delete", parcelId, principal.getName()OUTCOME);
                        store.remove(parcelId);
                """;
        fires(RuleCatalog.AUDIT_RECORD_INCOMPLETE, parcelController(", Principal principal", call.replace("OUTCOME", ""),
                audit.replace("OUTCOME", "").replace("TRACE", "")));
        // near miss: the trace id read, but no outcome
        fires(RuleCatalog.AUDIT_RECORD_INCOMPLETE, parcelController(", Principal principal", call.replace("OUTCOME", ""),
                audit.replace("OUTCOME", "").replace("TRACE", "MDC.get(\"traceId\") + \" \" + ")));
        gone(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "an outcome parameter, the trace id read from MDC", parcelController(", Principal principal",
                call.replace("OUTCOME", ", \"succeeded\""), audit.replace("OUTCOME", ", String outcome")
                        .replace("TRACE", "MDC.get(\"traceId\") + \" \" + outcome + \" \" + ")));
        gone(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "the outcome and the trace id passed in", parcelController(", Principal principal",
                call.replace("OUTCOME", ", \"failed\", org.slf4j.MDC.get(\"traceId\")"),
                audit.replace("OUTCOME", ", String outcome, String traceId").replace("TRACE", "traceId + \" \" + outcome + \" \" + ")));
    }

    // ---- AUDIT_LOGGER_UNROUTED -------------------------------------------------------------------------------------

    @Test
    void auditLoggerRoutedApart() throws IOException {
        String logback = """
                <configuration>
                    <appender name="FILE" class="ch.qos.logback.core.FileAppender">
                        <file>service.log</file>
                        <encoder><pattern>%msg%n</pattern></encoder>
                    </appender>
                    <appender name="AUDIT" class="ch.qos.logback.core.FileAppender">
                        <file>audit.log</file>
                        <encoder><pattern>%msg%n</pattern></encoder>
                    </appender>
                LOGGER    <root level="INFO">
                        <appender-ref ref="FILE"/>
                    </root>
                </configuration>
                """;
        Map<String, String> before = Map.of(java("ParcelAudit"), """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelAudit {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    public void record(String action, String parcelId) {
                        AUDIT.info("Parcel audit record [action={}, parcelId={}]", action, parcelId);
                    }
                }
                """, java("ParcelService"), """
                package x;

                import org.springframework.stereotype.Service;

                @Service
                public class ParcelService {
                    private final ParcelAudit audit;

                    public ParcelService(ParcelAudit audit) {
                        this.audit = audit;
                    }

                    public void close(String parcelId) {
                        audit.record("parcel.close", parcelId);
                    }
                }
                """, "src/main/resources/logback-spring.xml", logback.replace("LOGGER", ""));
        fires(RuleCatalog.AUDIT_LOGGER_UNROUTED, before);
        // near miss: the logger declared, but additivity off and no appender: the records are dropped
        fires(RuleCatalog.AUDIT_LOGGER_UNROUTED, with(before, "src/main/resources/logback-spring.xml",
                logback.replace("LOGGER", "    <logger name=\"audit\" additivity=\"false\"/>\n")));
        gone(RuleCatalog.AUDIT_LOGGER_UNROUTED, "a logger for audit with its own appender", with(before, "src/main/resources/logback-spring.xml",
                logback.replace("LOGGER", "    <logger name=\"audit\" level=\"INFO\" additivity=\"false\">\n"
                        + "        <appender-ref ref=\"AUDIT\"/>\n    </logger>\n")));
        gone(RuleCatalog.AUDIT_LOGGER_UNROUTED, "no logback file: Boot's structured logging carries the logger name",
                with(before, "src/main/resources/logback-spring.xml", null));
        // near miss: logging.level.audit above the records' level drops them
        fires(RuleCatalog.AUDIT_LOGGER_UNROUTED, with(before, "src/main/resources/logback-spring.xml", null,
                "src/main/resources/application.yml", "spring:\n  application:\n    name: remedy\nlogging:\n  level:\n    audit: ERROR\n"));
    }

    // ---- AUDIT_BEFORE_COMMIT ---------------------------------------------------------------------------------------

    @Test
    void auditRecordWrittenWhenTheOutcomeIsKnown() throws IOException {
        String auditLog = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelAudit {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    public void record(String action, String parcelId, String outcome) {
                        AUDIT.info("Parcel audit record [action={}, parcelId={}, outcome={}]", action, parcelId, outcome);
                    }
                }
                """;
        String service = """
                package x;

                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;
                import org.springframework.transaction.event.TransactionalEventListener;

                @Service
                public class ParcelService {
                    private final ParcelAudit audit;
                    private final ApplicationEventPublisher events;

                    public ParcelService(ParcelAudit audit, ApplicationEventPublisher events) {
                        this.audit = audit;
                        this.events = events;
                    }

                    public record ParcelClosed(String parcelId) {
                    }

                    @Transactional
                    public void close(String parcelId) {
                BODY    }

                    @TransactionalEventListener
                    public void onClosed(ParcelClosed event) {
                        audit.record("parcel.close", event.parcelId(), "done");
                    }
                }
                """;
        Map<String, String> before = Map.of(java("ParcelAudit"), auditLog, java("ParcelService"),
                service.replace("BODY", "        audit.record(\"parcel.close\", parcelId, \"done\");\n"));
        fires(RuleCatalog.AUDIT_BEFORE_COMMIT, before);
        gone(RuleCatalog.AUDIT_BEFORE_COMMIT, "an event recorded by a @TransactionalEventListener after commit", with(before,
                java("ParcelService"), service.replace("BODY", "        events.publishEvent(new ParcelClosed(parcelId));\n")));
        gone(RuleCatalog.AUDIT_BEFORE_COMMIT, "only the failure recorded in the transaction, from a catch", with(before,
                java("ParcelService"), service.replace("BODY", """
                                try {
                                    events.publishEvent(new ParcelClosed(parcelId));
                                } catch (RuntimeException e) {
                                    audit.record("parcel.close", parcelId, "failed");
                                    throw e;
                                }
                        """)));
    }

    /**
     * #282: the audit method publishes an event and an @Async @TransactionalEventListener writes the record: the listener's
     * default phase is AFTER_COMMIT, so the record goes out after the transaction, on another thread or not.
     */
    @Test
    void auditRecordWrittenByAnAfterCommitListener() throws IOException {
        String audit = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.event.TransactionPhase;
                import org.springframework.transaction.event.TransactionalEventListener;

                @Component
                public class ShelfAudit {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");
                    private final ApplicationEventPublisher events;

                    public ShelfAudit(ApplicationEventPublisher events) {
                        this.events = events;
                    }

                    public record Recorded(String action, String shelfId) {
                    }

                    public void record(String action, String shelfId) {
                        events.publishEvent(new Recorded(action, shelfId));
                    }

                    @Async
                    @TransactionalEventListener(PHASE)
                    public void write(Recorded r) {
                        AUDIT.info("Shelf audit record [action={}, shelfId={}]", r.action(), r.shelfId());
                    }
                }
                """;
        String service = """
                package x;

                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class ShelfService {
                    private final ShelfAudit audit;

                    public ShelfService(ShelfAudit audit) {
                        this.audit = audit;
                    }

                    @Transactional
                    public void handOver(String shelfId) {
                        audit.record("shelf.hand-over", shelfId);
                    }
                }
                """;
        Map<String, String> before = Map.of(java("ShelfAudit"), audit.replace("PHASE", "phase = TransactionPhase.BEFORE_COMMIT"),
                java("ShelfService"), service);
        fires(RuleCatalog.AUDIT_BEFORE_COMMIT, before);
        gone(RuleCatalog.AUDIT_BEFORE_COMMIT, "the listener writes after commit (its default phase)", with(before, java("ShelfAudit"),
                audit.replace("PHASE", "phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true")));
    }

    /**
     * #282: central enrichment. The publisher names the action and the record; the audit listener adds the acting user
     * (through a helper that reads the security context). Judged with its listener, the record is complete; with a
     * listener that adds no user it is not.
     */
    @Test
    void anAuditListenerThatAddsTheActorCompletesTheRecord() throws IOException {
        String listener = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                public class AuditTrail {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");
                    private final CurrentUser users;

                    public AuditTrail(CurrentUser users) {
                        this.users = users;
                    }

                    @EventListener
                    public void on(PledgeAuditEvent e) {
                        AUDIT.info("Audit record [action={}, pledgeId={}, actor={}]", e.action(), e.pledgeId(), ACTOR);
                    }
                }
                """;
        Map<String, String> before = Map.of(
                java("PledgeAuditEvent"), """
                        package x;

                        public record PledgeAuditEvent(String action, String pledgeId) {
                        }
                        """,
                java("CurrentUser"), """
                        package x;

                        import org.springframework.security.core.context.SecurityContextHolder;
                        import org.springframework.stereotype.Component;

                        @Component
                        public class CurrentUser {
                            public String id() {
                                return SecurityContextHolder.getContext().getAuthentication().getName();
                            }
                        }
                        """,
                java("PledgeController"), """
                        package x;

                        import org.springframework.context.ApplicationEventPublisher;
                        import org.springframework.web.bind.annotation.PathVariable;
                        import org.springframework.web.bind.annotation.PostMapping;
                        import org.springframework.web.bind.annotation.RestController;

                        @RestController
                        public class PledgeController {
                            private final ApplicationEventPublisher events;

                            public PledgeController(ApplicationEventPublisher events) {
                                this.events = events;
                            }

                            @PostMapping("/pledges/{pledgeId}/cancel")
                            public void cancel(@PathVariable String pledgeId) {
                                events.publishEvent(new PledgeAuditEvent("pledge.cancel", pledgeId));
                            }
                        }
                        """,
                java("AuditTrail"), listener.replace("ACTOR", "\"system\""));
        fires(RuleCatalog.AUDIT_RECORD_INCOMPLETE, before);
        gone(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "the listener adds the acting user", with(before, java("AuditTrail"),
                listener.replace("ACTOR", "users.id()")));
    }

    /**
     * #282: an entity with a password field on an audit event. A listener that builds the record from chosen fields
     * (the action, the account's id) never writes the password: silent. A listener that hands the whole account on is
     * reported.
     */
    @Test
    void anEntityOnAnEventIsFollowedIntoTheListener() throws IOException {
        String listener = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                public class AccountAuditTrail {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    @EventListener
                    public void on(AccountAuditEvent e) {
                        AUDIT.info("Audit record [action={}, account={}]", e.action(), PART);
                    }
                }
                """;
        Map<String, String> before = Map.of(
                java("Account"), """
                        package x;

                        public class Account {
                            private String id;
                            private String password;

                            public String getId() {
                                return id;
                            }
                        }
                        """,
                java("AccountAuditEvent"), """
                        package x;

                        public record AccountAuditEvent(String action, Account account) {
                        }
                        """,
                java("AccountService"), """
                        package x;

                        import org.springframework.context.ApplicationEventPublisher;
                        import org.springframework.stereotype.Service;

                        @Service
                        public class AccountService {
                            private final ApplicationEventPublisher events;

                            public AccountService(ApplicationEventPublisher events) {
                                this.events = events;
                            }

                            public void rename(Account account) {
                                events.publishEvent(new AccountAuditEvent("account.rename", account));
                            }
                        }
                        """,
                java("AccountAuditTrail"), listener.replace("PART", "e.account()"));
        fires(RuleCatalog.AUDIT_RECORD_SECRET, before);
        gone(RuleCatalog.AUDIT_RECORD_SECRET, "the listener writes the account's id, not the account", with(before, java("AccountAuditTrail"),
                listener.replace("PART", "e.account().getId()")));
    }

    /**
     * #282: listeners on an audit event interface routed by SpEL conditions (one @Async @EventListener, one AFTER_COMMIT
     * @TransactionalEventListener): logast cannot tell which runs, so a conditional async sibling is no proof that the
     * record leaves before commit. Without a condition, the async listener runs for every event: reported.
     */
    @Test
    void auditEventsRoutedByConditionsAreNotProofOfAnEarlyWrite() throws IOException {
        String event = """
                package x;

                public interface AuditableEvent {
                    String auditAction();

                    default boolean auditSurvivesRollback() {
                        return false;
                    }
                }
                """;
        String closed = """
                package x;

                import org.springframework.context.ApplicationEvent;

                public class ShelfClosedEvent extends ApplicationEvent implements AuditableEvent {
                    public ShelfClosedEvent(Object source) {
                        super(source);
                    }

                    public String auditAction() {
                        return "shelf.closed";
                    }
                }
                """;
        String publisher = """
                package x;

                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.stereotype.Service;

                @Service
                public class DomainEvents {
                    private final ApplicationEventPublisher events;

                    public DomainEvents(ApplicationEventPublisher events) {
                        this.events = events;
                    }

                    public void publishShelfClosed(Object source, String shelfId, HandoverAudit handover) {
                        events.publishEvent(new ShelfClosedEvent(source));
                    }
                }
                """;
        String listener = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.event.EventListener;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.event.TransactionPhase;
                import org.springframework.transaction.event.TransactionalEventListener;

                @Component
                public class AuditListener {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    @Async
                    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true,
                            condition = "!#root.args[0].auditSurvivesRollback()")
                    public void afterCommit(AuditableEvent event) {
                        AUDIT.info("Audit record [action={}]", event.auditAction());
                    }

                    @Async
                    @EventListener(CONDITION)
                    public void survivingRollback(AuditableEvent event) {
                        AUDIT.info("Audit record [action={}]", event.auditAction());
                    }
                }
                """;
        String service = """
                package x;

                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class ShelfService {
                    private final DomainEvents domainEvents;

                    public ShelfService(DomainEvents domainEvents) {
                        this.domainEvents = domainEvents;
                    }

                    @Transactional
                    public void handOver(String shelfId) {
                        domainEvents.publishShelfClosed(this, shelfId, new HandoverAudit(shelfId, "next-shift"));
                    }
                }
                """;
        String handover = "package x;\npublic record HandoverAudit(String shelfId, String to) {\n}\n";
        Map<String, String> unconditional = Map.of(java("HandoverAudit"), handover, java("AuditableEvent"), event, java("ShelfClosedEvent"), closed,
                java("DomainEvents"), publisher, java("AuditListener"), listener.replace("(CONDITION)", ""), java("ShelfService"), service);
        fires(RuleCatalog.AUDIT_BEFORE_COMMIT, unconditional);
        gone(RuleCatalog.AUDIT_BEFORE_COMMIT, "the async sibling runs only when its condition holds", with(unconditional,
                java("AuditListener"), listener.replace("CONDITION", "condition = \"#root.args[0].auditSurvivesRollback()\"")));
    }

    // ---- AUDIT_RECORD_SECRET ---------------------------------------------------------------------------------------

    @Test
    void auditRecordWithoutSecrets() throws IOException {
        String audit = """
                package x;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.springframework.stereotype.Component;

                @Component
                public class AccountAudit {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    public void record(String action, Object details, String outcome) {
                        entries.add(action + " " + details + " " + outcome);
                    }
                }
                """;
        String service = """
                package x;

                import org.springframework.stereotype.Service;

                @Service
                public class AccountService {
                    private final AccountAudit audit;

                    public AccountService(AccountAudit audit) {
                        this.audit = audit;
                    }

                    public void changePassword(String accountId, String newPassword) {
                        String secret = newPassword;
                        audit.record("account.password", DETAILS, "done");
                    }
                }
                """;
        fires(RuleCatalog.AUDIT_RECORD_SECRET, Map.of(java("AccountAudit"), audit, java("AccountService"), service.replace("DETAILS", "secret")));
        gone(RuleCatalog.AUDIT_RECORD_SECRET, "record that it changed, not the value", Map.of(java("AccountAudit"), audit,
                java("AccountService"), service.replace("DETAILS", "accountId")));
        gone(RuleCatalog.AUDIT_RECORD_SECRET, "a derived value: its length", Map.of(java("AccountAudit"), audit,
                java("AccountService"), service.replace("DETAILS", "newPasswordLength(newPassword)")
                        .replace("    }\n}", "    }\n\n    private static int newPasswordLength(String p) {\n        return p.length();\n    }\n}")));
    }

    /**
     * #282: an event's source ({@code this}, the publishing service) and a Spring bean are not record data, and a field
     * named for a secret but holding a collaborator (a password encoder) is not a secret; an object with a String
     * password field still is.
     */
    @Test
    void anEventSourceOrABeanIsNotASecretInTheRecord() throws IOException {
        String audit = """
                package x;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.springframework.stereotype.Component;

                @Component
                public class LoginAudit {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    public void record(String action, Object source, String outcome) {
                        entries.add(action + " " + source + " " + outcome);
                    }
                }
                """;
        String service = """
                package x;

                import java.util.function.UnaryOperator;
                import org.springframework.stereotype.Service;

                @Service
                public class LoginService {
                    private final LoginAudit audit;
                    private final UnaryOperator<String> passwordEncoder;

                    public LoginService(LoginAudit audit, UnaryOperator<String> passwordEncoder) {
                        this.audit = audit;
                        this.passwordEncoder = passwordEncoder;
                    }

                    public void login(String userId, Credentials credentials) {
                        audit.record("login", SOURCE, "done");
                    }
                }
                """;
        String credentials = "package x;\npublic class Credentials {\n    private String password;\n}\n";
        Map<String, String> holdsAPassword = Map.of(java("LoginAudit"), audit, java("Credentials"), credentials,
                java("LoginService"), service.replace("SOURCE", "credentials"));
        fires(RuleCatalog.AUDIT_RECORD_SECRET, holdsAPassword);
        gone(RuleCatalog.AUDIT_RECORD_SECRET, "the service itself as the event source", with(holdsAPassword, java("LoginService"),
                service.replace("SOURCE", "this")));
    }

    // ---- AUDIT_ACTOR_LOST_ASYNC ------------------------------------------------------------------------------------

    @Test
    void auditActorReadBeforeTheHandOver() throws IOException {
        String audit = """
                package x;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelAudit {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    public void recordCurrent(String action, String parcelId) {
                        String actor = org.springframework.security.core.context.SecurityContextHolder.getContext()
                                .getAuthentication().getName();
                        entries.add(actor + " " + action + " " + parcelId);
                    }

                    public void record(String action, String parcelId, String actor) {
                        entries.add(actor + " " + action + " " + parcelId);
                    }
                }
                """;
        String service = """
                package x;

                import java.security.Principal;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Service;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ParcelController {
                    private final ParcelArchive archive;

                    public ParcelController(ParcelArchive archive) {
                        this.archive = archive;
                    }

                    @PostMapping("/parcels/{parcelId}/archive")
                    public void archive(@PathVariable String parcelId, Principal principal) {
                        archive.archive(parcelId, principal.getName());
                    }
                }

                @Service
                class ParcelArchive {
                    private final ParcelAudit audit;

                    ParcelArchive(ParcelAudit audit) {
                        this.audit = audit;
                    }

                    @Async
                    public void archive(String parcelId, String actor) {
                        RECORD
                    }
                }
                """;
        Map<String, String> before = Map.of(java("ParcelAudit"), audit, java("ParcelController"),
                service.replace("RECORD", "audit.recordCurrent(\"parcel.archive\", parcelId);"));
        fires(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC, before);
        gone(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC, "the actor read on the request thread and passed in", with(before, java("ParcelController"),
                service.replace("RECORD", "audit.record(\"parcel.archive\", parcelId, actor);")));
        gone(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC, "a DelegatingSecurityContextAsyncTaskExecutor carries the context", with(before,
                java("AsyncConfig"), """
                        package x;

                        import org.springframework.context.annotation.Bean;
                        import org.springframework.context.annotation.Configuration;
                        import org.springframework.core.task.AsyncTaskExecutor;
                        import org.springframework.core.task.SimpleAsyncTaskExecutor;

                        @Configuration
                        public class AsyncConfig {
                            @Bean
                            AsyncTaskExecutor taskExecutor() {
                                return new org.springframework.security.task.DelegatingSecurityContextAsyncTaskExecutor(
                                        new SimpleAsyncTaskExecutor());
                            }
                        }
                        """));
    }

    // ---- CATCH_ALL_DEFAULT -----------------------------------------------------------------------------------------

    @Test
    void catchAllNoLongerReturnsADefault() throws IOException {
        String client = """
                package x;

                import org.springframework.stereotype.Component;

                @Component
                public class PointsClient {
                    public long balance(String raw) {
                        try {
                            return Long.parseLong(raw);
                        } catch (CAUGHT e) {
                            HANDLED
                        }
                    }
                }
                """;
        fires(RuleCatalog.CATCH_ALL_DEFAULT, Map.of(java("PointsClient"), client.replace("CAUGHT", "Exception").replace("HANDLED", "return 0L;")));
        gone(RuleCatalog.CATCH_ALL_DEFAULT, "catch only what means \"nothing there\"", Map.of(java("PointsClient"),
                client.replace("CAUGHT", "NumberFormatException").replace("HANDLED", "return 0L;")));
        gone(RuleCatalog.CATCH_ALL_DEFAULT, "wrap it", Map.of(java("PointsClient"), client.replace("CAUGHT", "Exception")
                .replace("HANDLED", "throw new IllegalStateException(\"Balance unreadable\", e);")));
    }

    // ---- CAUSE_DROPPED ---------------------------------------------------------------------------------------------

    @Test
    void newExceptionCarriesTheCause() throws IOException {
        String verifier = """
                package x;

                import org.springframework.stereotype.Component;

                @Component
                public class ParcelVerifier {
                    public void verify(String parcelId) {
                        try {
                            check(parcelId);
                        } catch (IllegalStateException e) {
                            THROW
                        }
                    }

                    private void check(String parcelId) {
                        if (parcelId.isBlank()) {
                            throw new IllegalStateException("blank parcel id");
                        }
                    }
                }
                """;
        String rejected = """
                package x;

                public class ParcelRejected extends RuntimeException {
                    public ParcelRejected(String message) {
                        super(message);
                    }
                CAUSE}
                """;
        fires(RuleCatalog.CAUSE_DROPPED, Map.of(java("ParcelVerifier"), verifier.replace("THROW", "throw new ParcelRejected(e.getMessage());"),
                java("ParcelRejected"), rejected.replace("CAUSE", "")));
        gone(RuleCatalog.CAUSE_DROPPED, "a constructor (…, Throwable cause), e passed to it", Map.of(java("ParcelVerifier"),
                verifier.replace("THROW", "throw new ParcelRejected(e.getMessage(), e);"), java("ParcelRejected"), rejected.replace("CAUSE", """

                            public ParcelRejected(String message, Throwable cause) {
                                super(message, cause);
                            }
                        """)));
        gone(RuleCatalog.CAUSE_DROPPED, "initCause(e) before the throw", Map.of(java("ParcelVerifier"), verifier.replace("THROW", """
                ParcelRejected rejected = new ParcelRejected(e.getMessage());
                            rejected.initCause(e);
                            throw rejected;"""), java("ParcelRejected"), rejected.replace("CAUSE", "")));
    }

    // ---- CLIENT_ERROR_AS_SERVER_ERROR, ERROR_DETAILS_EXPOSED -------------------------------------------------------

    private static final String API_ERRORS = """
            package x;

            import org.slf4j.Logger;
            import org.slf4j.LoggerFactory;
            import org.springframework.http.HttpStatus;
            import org.springframework.http.ProblemDetail;
            import org.springframework.http.ResponseEntity;
            import org.springframework.web.bind.annotation.ExceptionHandler;
            import org.springframework.web.bind.annotation.RestControllerAdvice;
            import org.springframework.web.servlet.resource.NoResourceFoundException;

            @RestControllerAdvice
            public class ApiErrors {
                private static final Logger log = LoggerFactory.getLogger(ApiErrors.class);

                @ExceptionHandler(Exception.class)
                public ProblemDetail unexpected(Exception e) {
            UNEXPECTED    }

                @ExceptionHandler(NoResourceFoundException.class)
                public ResponseEntity<String> missing(NoResourceFoundException e) {
                    return ResponseEntity.status(HttpStatus.MISSING).body("not found");
                }
            }
            """;
    private static final String LEAKS = "        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());\n";
    private static final String FIXED_TEXT = """
                    log.error("Request failed", e);
                    return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
            """;

    /** The advice with UNEXPECTED as the catch-all's body and MISSING as the not-found status, and an HTTP endpoint. */
    private static Map<String, String> apiErrors(String unexpected, String missing) {
        return Map.of(java("ApiErrors"), API_ERRORS.replace("UNEXPECTED", unexpected).replace("MISSING", missing),
                java("ParcelController"), """
                        package x;

                        import org.springframework.web.bind.annotation.GetMapping;
                        import org.springframework.web.bind.annotation.PathVariable;
                        import org.springframework.web.bind.annotation.RestController;

                        @RestController
                        public class ParcelController {
                            @GetMapping("/parcels/{parcelId}")
                            public String parcel(@PathVariable String parcelId) {
                                return parcelId;
                            }
                        }
                        """);
    }

    @Test
    void clientErrorAnswers4xx() throws IOException {
        fires(RuleCatalog.CLIENT_ERROR_AS_SERVER_ERROR, apiErrors(FIXED_TEXT, "INTERNAL_SERVER_ERROR"));
        gone(RuleCatalog.CLIENT_ERROR_AS_SERVER_ERROR, "answer 404", apiErrors(FIXED_TEXT, "NOT_FOUND"));
    }

    @Test
    void unexpectedErrorAnswersAFixedText() throws IOException {
        fires(RuleCatalog.ERROR_DETAILS_EXPOSED, apiErrors(LEAKS, "NOT_FOUND"));
        gone(RuleCatalog.ERROR_DETAILS_EXPOSED, "a fixed text, the exception logged", apiErrors(FIXED_TEXT, "NOT_FOUND"));
    }

    // ---- UNMAPPED_EXCEPTION ----------------------------------------------------------------------------------------

    @Test
    void exceptionOnAnHttpPathGetsAStatus() throws IOException {
        String locked = """
                package x;

                IMPORTS
                ANNOTATIONpublic class ParcelLocked extends SUPER {
                    public ParcelLocked(String parcelId) {
                        super(ARGS"parcel locked: " + parcelId);
                    }
                }
                """;
        Map<String, String> before = Map.of(java("ParcelController"), """
                package x;

                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ParcelController {
                    @PostMapping("/parcels/{parcelId}/close")
                    public void close(@PathVariable String parcelId) {
                        if (parcelId.startsWith("L")) {
                            throw new ParcelLocked(parcelId);
                        }
                    }
                }
                """, java("ParcelLocked"), locked.replace("IMPORTS", "").replace("ANNOTATION", "").replace("SUPER", "RuntimeException")
                .replace("ARGS", ""));
        fires(RuleCatalog.UNMAPPED_EXCEPTION, before);
        gone(RuleCatalog.UNMAPPED_EXCEPTION, "@ResponseStatus(HttpStatus.CONFLICT) on the class", with(before, java("ParcelLocked"), locked
                .replace("IMPORTS", "import org.springframework.http.HttpStatus;\nimport org.springframework.web.bind.annotation.ResponseStatus;\n")
                .replace("ANNOTATION", "@ResponseStatus(HttpStatus.CONFLICT)\n").replace("SUPER", "RuntimeException").replace("ARGS", "")));
        gone(RuleCatalog.UNMAPPED_EXCEPTION, "an @ExceptionHandler returning a ProblemDetail", with(before, java("ApiErrors"), """
                package x;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                public class ApiErrors {
                    @ExceptionHandler(ParcelLocked.class)
                    public ProblemDetail locked(ParcelLocked e) {
                        return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, "parcel-locked");
                    }
                }
                """));
        gone(RuleCatalog.UNMAPPED_EXCEPTION, "it extends ResponseStatusException", with(before, java("ParcelLocked"), locked
                .replace("IMPORTS", "import org.springframework.http.HttpStatus;\nimport org.springframework.web.server.ResponseStatusException;\n")
                .replace("ANNOTATION", "").replace("SUPER", "ResponseStatusException").replace("ARGS", "HttpStatus.CONFLICT, ")));
    }

    // ---- DB_NO_TIMEOUT ---------------------------------------------------------------------------------------------

    @Test
    void transactionsWithATimeout() throws IOException {
        String service = """
                package x;

                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class ParcelService {
                    private final JdbcTemplate jdbc;

                    public ParcelService(JdbcTemplate jdbc) {
                        this.jdbc = jdbc;
                    }

                    @TRANSACTIONAL
                    public void close(String parcelId) {
                        jdbc.update("UPDATE parcel SET closed = TRUE WHERE id = ?", parcelId);
                    }
                }
                """;
        // the JdbcTemplate's query timeout (an AUTO order of the same rule) is set in all of them, so only the
        // transaction finding differs
        String config = """
                spring:
                  application:
                    name: remedy
                  jdbc:
                    template:
                      query-timeout: 30s
                """;
        Map<String, String> before = Map.of(java("ParcelService"), service.replace("TRANSACTIONAL", "Transactional"),
                "src/main/resources/application.yml", config);
        fires(RuleCatalog.DB_NO_TIMEOUT, before);
        gone(RuleCatalog.DB_NO_TIMEOUT, "spring.transaction.default-timeout", with(before, "src/main/resources/application.yml",
                config + "  transaction:\n    default-timeout: 30s\n"));
        gone(RuleCatalog.DB_NO_TIMEOUT, "timeout = … on the @Transactional methods",
                with(before, java("ParcelService"), service.replace("TRANSACTIONAL", "Transactional(timeout = 30)")));
        String classLevel = service.replace("@Service\n", "@Service\n@Transactional(timeout = 30)\n");
        gone(RuleCatalog.DB_NO_TIMEOUT, "timeout = … on the class's @Transactional", with(before, java("ParcelService"),
                classLevel.replace("    @TRANSACTIONAL\n", "")));
        // a method's own @Transactional replaces the class's, timeout included
        fires(RuleCatalog.DB_NO_TIMEOUT, with(before, java("ParcelService"), classLevel.replace("TRANSACTIONAL", "Transactional(readOnly = true)")));
        // #85: not only next to a JdbcTemplate; a JPA-only service's transactions have no timeout either
        fires(RuleCatalog.DB_NO_TIMEOUT, with(before, java("ParcelService"), """
                package x;

                import jakarta.persistence.EntityManager;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class ParcelService {
                    private final EntityManager em;

                    public ParcelService(EntityManager em) {
                        this.em = em;
                    }

                    @Transactional
                    public void close(String parcelId) {
                        em.createQuery("UPDATE Parcel p SET p.closed = TRUE WHERE p.id = :id").setParameter("id", parcelId).executeUpdate();
                    }
                }
                """));
    }

    /** #41: a JdbcTemplate made with new is out of spring.jdbc.template.*'s reach; JPA gets its own property. */
    @Test
    void handMadeJdbcTemplateWithAQueryTimeoutAndJpaWithItsProperty() throws IOException {
        String rates = """
                package x;

                import javax.sql.DataSource;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.stereotype.Repository;

                @Repository
                public class RateRepository {
                    private final JdbcTemplate jdbc;

                    public RateRepository(DataSource dataSource) {
                        this.jdbc = new JdbcTemplate(dataSource);
                %s    }

                    public Integer rate(String zone) {
                        return jdbc.queryForObject("SELECT rate FROM rate WHERE zone = ?", Integer.class, zone);
                    }
                }
                """;
        String config = CONFIG + "  jdbc:\n    template:\n      query-timeout: 30s\n";
        Map<String, String> before = Map.of(java("RateRepository"), rates.formatted(""), "src/main/resources/application.yml", config);
        assertThat(scan(before)).filteredOn(o -> o.rule().equals(RuleCatalog.DB_NO_TIMEOUT)).as("the property is set and still")
                .singleElement().satisfies(o -> assertThat(o.title()).startsWith("new JdbcTemplate(..)"));
        gone(RuleCatalog.DB_NO_TIMEOUT, "setQueryTimeout(..) on it", with(before, java("RateRepository"),
                rates.formatted("        this.jdbc.setQueryTimeout(30);\n")));

        // JPA (not on the fixture's classpath: @Entity is known by its import)
        Map<String, String> jpa = Map.of(java("Parcel"), """
                package x;

                import jakarta.persistence.Entity;

                @Entity
                public class Parcel {
                    private String parcelId;
                }
                """);
        // #271: logast's default is only proposed; the team's chosen value is written
        assertThat(scan(jpa)).filteredOn(o -> o.rule().equals(RuleCatalog.DB_NO_TIMEOUT)).singleElement()
                .satisfies(o -> assertThat(o.edits()).isEmpty())
                .satisfies(o -> assertThat(o.suggestion()).contains("Proposed: spring.jpa.properties.jakarta.persistence.query.timeout=300000",
                        "resilience: dbQueryTimeout"));
        assertThat(scan(with(jpa, "logast.yaml", TIMEOUTS_CHOSEN))).filteredOn(o -> o.rule().equals(RuleCatalog.DB_NO_TIMEOUT)).singleElement()
                .satisfies(o -> assertThat(o.edits()).singleElement().satisfies(e ->
                        assertThat(e.text()).contains("jakarta.persistence.query.timeout: 300000")));
        gone(RuleCatalog.DB_NO_TIMEOUT, "spring.jpa.properties.jakarta.persistence.query.timeout", with(jpa, "src/main/resources/application.yml",
                CONFIG + "  jpa:\n    properties:\n      \"[jakarta.persistence.query.timeout]\": 30000\n"));
        assertThat(ResilienceSupport.millis("5m")).isEqualTo(300_000L);
        assertThat(ResilienceSupport.millis("PT30S")).isEqualTo(30_000L);
        assertThat(ResilienceSupport.millis("45")).isEqualTo(45_000L);
        assertThat(ResilienceSupport.millis("500ms")).isEqualTo(500L);
    }

    // ---- TRACING_SAMPLING (#297) ------------------------------------------------------------------------------------

    /** #297: how many traces are exported is a cost the team chooses: proposed, and written only when the policy names it. */
    @Test
    void samplingIsWrittenOnlyWhenThePolicyChoosesIt() throws IOException {
        Map<String, String> app = Map.of(java("ParcelApp"), BOOT_APP);
        assertThat(scan(app)).filteredOn(o -> o.rule().equals(RuleCatalog.TRACING_SAMPLING)).singleElement()
                .satisfies(o -> assertThat(o.edits()).as("not chosen: proposed only").isEmpty())
                .satisfies(o -> assertThat(o.suggestion()).contains("tracing.samplingProbability"));
        assertThat(scan(with(app, "logast.yaml", PACKS + "tracing:\n  samplingProbability: 0.5\n")))
                .filteredOn(o -> o.rule().equals(RuleCatalog.TRACING_SAMPLING)).singleElement()
                .satisfies(o -> assertThat(o.edits()).singleElement().satisfies(e -> assertThat(e.text()).contains("probability: 0.5")));
        gone(RuleCatalog.TRACING_SAMPLING, "the service's own sampling", with(app, "src/main/resources/application.yml",
                "spring:\n  application:\n    name: remedy\nmanagement:\n  tracing:\n    sampling:\n      probability: 1.0\n"));
    }

    // ---- HTTP_CLIENT_NO_TIMEOUT, HTTP_CLIENT_UNTRACED --------------------------------------------------------------

    private static final String STOCK_CLIENT = """
            package x;

            import org.springframework.stereotype.Component;
            import org.springframework.web.client.RestTemplate;
            IMPORTS
            @Component
            public class StockClient {
            MEMBERS
                public String stock(String sku) {
                    return rest.getForObject("http://stock-service/items/{sku}", String.class, sku);
                }
            }
            """;

    private static Map<String, String> stockClient(String imports, String members) {
        return Map.of(java("StockClient"), STOCK_CLIENT.replace("IMPORTS", imports).replace("MEMBERS", members));
    }

    private static final Map<String, String> PLAIN_REST_TEMPLATE = stockClient("",
            "    private final RestTemplate rest = new RestTemplate();\n");
    private static final String BUILT_FROM_BUILDER = """
                private final RestTemplate rest;

                public StockClient(RestTemplateBuilder builder) {
                    this.rest = builder.build();
                }
            """;
    /** Boot 3's RestTemplateBuilder: unresolved on the fixture's Boot 4 classpath unless a stand-in brings it. */
    private static final Map<String, String> BUILT_REST_TEMPLATE = stockClient(
            "import org.springframework.boot.web.client.RestTemplateBuilder;\n", BUILT_FROM_BUILDER);

    @Test
    void httpClientFromTheInjectedBuilderOrWithTimeouts() throws IOException {
        fires(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, PLAIN_REST_TEMPLATE);
        // Boot 4's builder (the fixture's classpath): counted toward the timeout properties, so it needs them set
        Map<String, String> boot4Builder = stockClient("import org.springframework.boot.restclient.RestTemplateBuilder;\n",
                BUILT_FROM_BUILDER);
        fires(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, boot4Builder);
        gone(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, "built from the injected RestTemplateBuilder, spring.http.clients.* timeouts set",
                with(boot4Builder, "src/main/resources/application.yml",
                        CONFIG + "  http:\n    clients:\n      connect-timeout: 5s\n      read-timeout: 30s\n"));
        gone(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, "a requestFactory with connect and read timeouts", stockClient(
                "import org.springframework.http.client.SimpleClientHttpRequestFactory;\n", """
                            private final RestTemplate rest;

                            public StockClient() {
                                SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
                                factory.setConnectTimeout(2000);
                                factory.setReadTimeout(5000);
                                this.rest = new RestTemplate(factory);
                            }
                        """));
    }

    /**
     * #98: Spring Boot 3 has RestTemplateBuilder in org.springframework.boot.web.client (Boot 4: ...boot.restclient).
     * On a Boot 3.5 service, a RestTemplate built from the injected one is counted toward the timeout properties, which
     * get Boot 3.5's names (spring.http.client.*); the tracing fix for a hand-made RestTemplate imports Boot 3's
     * builder, and the advice names Boot 3.5's properties. The fixture's classpath is Boot 4: a stand-in brings Boot 3's
     * builder.
     */
    @Test
    void httpClientsOnSpringBoot3() throws IOException {
        Path boot3 = stubJar(Map.of("org/springframework/boot/web/client/RestTemplateBuilder.java", """
                package org.springframework.boot.web.client;

                import org.springframework.web.client.RestTemplate;

                public class RestTemplateBuilder {
                    public RestTemplate build() {
                        return new RestTemplate();
                    }
                }
                """));
        Map<String, String> build = Map.of("build.gradle.kts", """
                plugins {
                    java
                    id("org.springframework.boot") version "3.5.7"
                }

                dependencies {
                    implementation("org.springframework.boot:spring-boot-starter-web")
                }
                """);
        List<WorkOrder> built = scan(with(with(BUILT_REST_TEMPLATE, "build.gradle.kts", build.get("build.gradle.kts")), "logast.yaml",
                TIMEOUTS_CHOSEN), List.of(boot3));
        assertThat(built).filteredOn(o -> o.rule().equals(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT)).as("the injected Boot 3 builder "
                        + "counts toward the timeout properties, with Boot 3.5's names").singleElement()
                .satisfies(o -> assertThat(o.edits()).singleElement().satisfies(e -> assertThat(e.text())
                        .contains("  http:\n    client:\n      connect-timeout: 5s\n      read-timeout: 30s\n")));

        List<WorkOrder> handMade = scan(with(stockClient("", """
                    private final RestTemplate rest;

                    public StockClient() {
                        this.rest = new RestTemplate();
                    }
                """), "build.gradle.kts", build.get("build.gradle.kts")), List.of(boot3));
        assertThat(handMade).filteredOn(o -> o.rule().equals(RuleCatalog.HTTP_CLIENT_UNTRACED)).singleElement()
                .satisfies(o -> assertThat(o.edits()).extracting(e -> e.text()).anySatisfy(t -> assertThat(t)
                        .contains("import org.springframework.boot.web.client.RestTemplateBuilder;"))
                        .noneSatisfy(t -> assertThat(t).contains("boot.restclient")));
        assertThat(handMade).filteredOn(o -> o.rule().equals(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT)).singleElement()
                .satisfies(o -> assertThat(o.title() + " " + o.suggestion()).contains("spring.http.client.*")
                        .doesNotContain("spring.http.clients"));
    }

    @Test
    void httpClientFromTheInstrumentedBuilder() throws IOException {
        fires(RuleCatalog.HTTP_CLIENT_UNTRACED, PLAIN_REST_TEMPLATE);
        gone(RuleCatalog.HTTP_CLIENT_UNTRACED, "built in the constructor from the injected RestTemplateBuilder", BUILT_REST_TEMPLATE);
    }

    // ---- LOG_AND_RETHROW -------------------------------------------------------------------------------------------

    @Test
    void logAndRethrowOnceTheContextIsInMdc() throws IOException {
        String dispatcher = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelDispatcher {
                    private static final Logger log = LoggerFactory.getLogger(ParcelDispatcher.class);

                    public void dispatch(String parcelId) {
                BODY    }

                    private void send(String parcelId) {
                        if (parcelId.isBlank()) {
                            throw new IllegalStateException("blank parcel id");
                        }
                    }
                }
                """;
        String logged = """
                        try {
                            send(parcelId);
                        } catch (IllegalStateException e) {
                            log.error("Parcel dispatch failed [parcelId={}]", parcelId, e);
                            throw e;
                        }
                """;
        String policy = PACKS + "mdc:\n  keys:\n    parcelId:\n      params: [parcelId]\n";
        Map<String, String> before = Map.of("logast.yaml", policy, java("ParcelDispatcher"), dispatcher.replace("BODY", logged));
        fires(RuleCatalog.LOG_AND_RETHROW, before);
        // #85: the done-when line names both conditions (context in MDC, and a log on every caller path), not only the first
        assertThat(scan(before)).as("it carries parcelId, and nothing calls dispatch: report-only")
                .anyMatch(o -> o.rule().equals(RuleCatalog.LOG_AND_RETHROW) && o.reportOnly() && o.doneWhen().startsWith(
                        "the line logs nothing but the exception and a catch or @ExceptionHandler logs it on the path through ParcelDispatcher.dispatch"));
        gone(RuleCatalog.LOG_AND_RETHROW, "the line deleted", with(before, java("ParcelDispatcher"), dispatcher.replace("BODY", """
                        send(parcelId);
                """)));
        Map<String, String> inMdc = with(before, java("ParcelDispatcher"), dispatcher.replace("BODY",
                "        try (MDC.MDCCloseable scope = MDC.putCloseable(\"parcelId\", parcelId)) {\n" + logged.indent(4) + "        }\n"));
        // D3: in MDC here is not in MDC where the rethrown exception is logged (the scope closes first): the line still
        // carries parcelId, so both conditions stay
        assertThat(scan(inMdc)).as("parcelId in MDC here does not reach whoever logs the exception later")
                .anyMatch(o -> o.rule().equals(RuleCatalog.LOG_AND_RETHROW) && o.reportOnly()
                        && o.doneWhen().startsWith("the line logs nothing but the exception and a catch"));
        // with that condition met too, the finding is the caller's log line logging it again, which logast deletes itself
        Map<String, String> loggedByCaller = with(inMdc, java("DispatchJob"), """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class DispatchJob {
                    private static final Logger log = LoggerFactory.getLogger(DispatchJob.class);
                    private final ParcelDispatcher dispatcher;

                    public DispatchJob(ParcelDispatcher dispatcher) {
                        this.dispatcher = dispatcher;
                    }

                    public void run(String parcelId) {
                        try {
                            dispatcher.dispatch(parcelId);
                        } catch (IllegalStateException e) {
                            log.warn("Parcel dispatch skipped [parcelId={}]", parcelId, e);
                        }
                    }
                }
                """);
        gone(RuleCatalog.LOG_AND_RETHROW, "a caller that logs the failure", loggedByCaller);
        assertThat(scan(loggedByCaller)).as("D3: logged twice, but the line carries parcelId: kept, reported")
                .anyMatch(o -> o.rule().equals(RuleCatalog.EXCEPTION_LOGGED_TWICE) && o.reportOnly());
        // the line that logs nothing but the exception is the duplicate logast deletes itself
        Map<String, String> onlyTheException = with(loggedByCaller, java("ParcelDispatcher"), dispatcher.replace("BODY",
                "        try (MDC.MDCCloseable scope = MDC.putCloseable(\"parcelId\", parcelId)) {\n"
                        + logged.replace("log.error(\"Parcel dispatch failed [parcelId={}]\", parcelId, e);", "log.error(\"Parcel dispatch failed\", e);")
                        .indent(4) + "        }\n"));
        becomesAuto(RuleCatalog.EXCEPTION_LOGGED_TWICE, "a caller that logs the failure, and a line with nothing but the exception", onlyTheException);
    }

    // ---- LOG_HELPER ------------------------------------------------------------------------------------------------

    @Test
    void logHelperInlinedOrMasking() throws IOException {
        String helper = """
                package x;

                import java.util.Collection;
                import org.slf4j.Logger;

                public final class LogSupport {
                    private LogSupport() {
                    }

                    public static void logCollection(Logger log, String label, Collection<?> items) {
                        log.debug("{} [count={}]", label, items.size());
                    }
                }
                """;
        String publisher = """
                package x;

                import java.util.List;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Service;

                @Service
                public class ParcelPublisher {
                    private static final Logger log = LoggerFactory.getLogger(ParcelPublisher.class);

                    public void publish(List<String> parcelIds) {
                        CALL
                    }
                }
                """;
        Map<String, String> before = Map.of(java("LogSupport"), helper,
                java("ParcelPublisher"), publisher.replace("CALL", "LogSupport.logCollection(log, \"Parcels prepared\", parcelIds);"));
        fires(RuleCatalog.LOG_HELPER, before);
        gone(RuleCatalog.LOG_HELPER, "an explicit log statement at the call site", with(before, java("ParcelPublisher"),
                publisher.replace("CALL", "log.debug(\"Parcels prepared [count={}]\", parcelIds.size());")));
        gone(RuleCatalog.LOG_HELPER, "a helper that masks", with(before, java("LogSupport"), helper.replace("logCollection", "logMasked")
                .replace("label, items.size()", "label, items.stream().map(i -> \"***\").toList()"), java("ParcelPublisher"),
                publisher.replace("CALL", "LogSupport.logMasked(log, \"Parcels prepared\", parcelIds);")));
    }

    // ---- LOG_IN_LOOP, LOG_VOLUME -----------------------------------------------------------------------------------

    @Test
    void infoPerItemOfASmallLoop() throws IOException {
        String exporter = """
                package x;

                import java.util.List;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ManifestExporter {
                    private static final Logger log = LoggerFactory.getLogger(ManifestExporter.class);

                    public void export(List<String> manifestIds) {
                MARKER        for (String manifestId : manifestIds) {
                            log.info("Manifest exported [manifestId={}]", manifestId);
                        }
                    }
                }
                """;
        fires(RuleCatalog.LOG_IN_LOOP, Map.of(java("ManifestExporter"), exporter.replace("MARKER", "")));
        gone(RuleCatalog.LOG_IN_LOOP, "// logast:loop-size 10", Map.of(java("ManifestExporter"),
                exporter.replace("MARKER", "        // logast:loop-size 10\n")));
    }

    @Test
    void highVolumeLineAtDebug() throws IOException {
        String controller = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class TrackingController {
                    private static final Logger log = LoggerFactory.getLogger(TrackingController.class);

                    @PostMapping("/parcels/{parcelId}/ping")
                    public void ping(@PathVariable String parcelId) {
                        log.LEVEL("Tracking ping received [parcelId={}]", parcelId);
                    }
                }
                """;
        String traffic = "entrypoints:\n  \"POST /parcels/{parcelId}/ping\": 500000\n";
        fires(RuleCatalog.LOG_VOLUME, Map.of(java("TrackingController"), controller.replace("LEVEL", "info"), ".logast/decisions/traffic.yaml", traffic));
        gone(RuleCatalog.LOG_VOLUME, "moved to DEBUG", Map.of(java("TrackingController"), controller.replace("LEVEL", "debug"),
                ".logast/decisions/traffic.yaml", traffic));
    }

    // ---- MDC_CLEAR -------------------------------------------------------------------------------------------------

    @Test
    void mdcScopedInsteadOfCleared() throws IOException {
        String job = """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.slf4j.MDC;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelSweeper {
                    private static final Logger log = LoggerFactory.getLogger(ParcelSweeper.class);

                    public void sweep(String parcelId) {
                BODY    }
                }
                """;
        fires(RuleCatalog.MDC_CLEAR, Map.of(java("ParcelSweeper"), job.replace("BODY", """
                        MDC.put("parcelId", parcelId);
                        log.info("Parcel swept");
                        MDC.clear();
                """)));
        gone(RuleCatalog.MDC_CLEAR, "a scope, no clear()", Map.of(java("ParcelSweeper"), job.replace("BODY", """
                        try (MDC.MDCCloseable scope = MDC.putCloseable("parcelId", parcelId)) {
                            log.info("Parcel swept");
                        }
                """)));
    }

    // ---- MESSAGE_VAGUE ---------------------------------------------------------------------------------------------

    @Test
    void messageNamesTheOperationAndItsOutcome() throws IOException {
        String publisher = """
                package x;

                import java.util.List;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Service;

                @Service
                public class ParcelPublisher {
                    private static final Logger log = LoggerFactory.getLogger(ParcelPublisher.class);

                    public void publish(List<String> parcelIds) {
                        LINE
                    }
                }
                """;
        fires(RuleCatalog.MESSAGE_VAGUE, Map.of(java("ParcelPublisher"), publisher.replace("LINE", "log.debug(\"Publishing parcels\");")));
        gone(RuleCatalog.MESSAGE_VAGUE, "\"<Subject> completed\"", Map.of(java("ParcelPublisher"), publisher.replace("LINE",
                "log.debug(\"Parcel publication completed [count={}]\", parcelIds.size());")));
    }

    // ---- METRIC_* --------------------------------------------------------------------------------------------------

    private static final String METRICS_CLASS = """
            package x;

            import io.micrometer.core.instrument.Counter;
            import io.micrometer.core.instrument.Gauge;
            import io.micrometer.core.instrument.MeterRegistry;
            import java.util.List;
            import java.util.concurrent.atomic.AtomicInteger;
            import org.springframework.stereotype.Component;

            @Component
            public class ParcelMetrics {
                private final MeterRegistry registry;
            FIELDS
                public ParcelMetrics(MeterRegistry registry) {
                    this.registry = registry;
            INIT    }

            METHODS}
            """;

    private static Map<String, String> metrics(String fields, String init, String methods) {
        return Map.of(java("ParcelMetrics"), METRICS_CLASS.replace("FIELDS", fields).replace("INIT", init).replace("METHODS", methods));
    }

    @Test
    void gaugeOnAStronglyHeldObject() throws IOException {
        fires(RuleCatalog.METRIC_GAUGE_WEAK_REF, metrics("", "", """
                    public void trackQueue() {
                        AtomicInteger queue = new AtomicInteger();
                        registry.gauge("parcel.queue", queue);
                    }
                """));
        gone(RuleCatalog.METRIC_GAUGE_WEAK_REF, "the measured object kept in a field", metrics("    private final AtomicInteger queue;\n",
                "        this.queue = registry.gauge(\"parcel.queue\", new AtomicInteger());\n", ""));
        gone(RuleCatalog.METRIC_GAUGE_WEAK_REF, "Gauge.builder(..).strongReference(true)", metrics("", "", """
                    public void trackQueue() {
                        AtomicInteger queue = new AtomicInteger();
                        Gauge.builder("parcel.queue", queue, AtomicInteger::get).strongReference(true).register(registry);
                    }
                """));
    }

    @Test
    void metricTagWithoutAnId() throws IOException {
        String policy = PACKS + "mdc:\n  keys:\n    parcelId:\n      params: [parcelId]\n";
        fires(RuleCatalog.METRIC_HIGH_CARDINALITY_TAG, with(metrics("", "", """
                    public void delivered(String parcelId, String channel) {
                        registry.counter("parcel.delivered", "parcelId", parcelId, "channel", channel).increment();
                    }
                """), "logast.yaml", policy));
        gone(RuleCatalog.METRIC_HIGH_CARDINALITY_TAG, "the id tag removed", with(metrics("", "", """
                    public void delivered(String parcelId, String channel) {
                        registry.counter("parcel.delivered", "channel", channel).increment();
                    }
                """), "logast.yaml", policy));
    }

    @Test
    void meterCreatedOnce() throws IOException {
        fires(RuleCatalog.METRIC_REGISTERED_PER_CALL, metrics("", "", """
                    public void restocked(List<String> skus) {
                        for (String sku : skus) {
                            registry.counter("parcel.restocked").increment();
                        }
                    }
                """));
        gone(RuleCatalog.METRIC_REGISTERED_PER_CALL, "created once in the constructor, kept in a field", metrics(
                "    private final Counter restocked;\n", "        this.restocked = registry.counter(\"parcel.restocked\");\n", """
                            public void restocked(List<String> skus) {
                                for (String sku : skus) {
                                    restocked.increment();
                                }
                            }
                        """));
    }

    @Test
    void sameTagKeysEverywhere() throws IOException {
        String failed = """
                    public void reservationFailed(String channel, String reason) {
                        Counter.builder("parcel.reserved").tag("channel", channel).tag("reason", reason).register(registry).increment();
                    }
                """;
        fires(RuleCatalog.METRIC_TAG_KEYS_MISMATCH, metrics("", "", """
                    public void reserved(String channel) {
                        Counter.builder("parcel.reserved").tag("channel", channel).register(registry).increment();
                    }

                """ + failed));
        gone(RuleCatalog.METRIC_TAG_KEYS_MISMATCH, "reason=\"none\" on the success counter", metrics("", "", """
                    public void reserved(String channel) {
                        Counter.builder("parcel.reserved").tag("channel", channel).tag("reason", "none").register(registry).increment();
                    }

                """ + failed));
    }

    @Test
    void outcomeTagFromTheVocabulary() throws IOException {
        String policy = PACKS + "metrics:\n  tags:\n    outcome:\n      values: [success, failure]\n";
        fires(RuleCatalog.METRIC_TAG_VALUE, with(metrics("", "", """
                    public void delivered() {
                        registry.counter("parcel.delivered", "outcome", "ok").increment();
                    }
                """), "logast.yaml", policy));
        gone(RuleCatalog.METRIC_TAG_VALUE, "one of [success, failure]", with(metrics("", "", """
                    public void delivered() {
                        registry.counter("parcel.delivered", "outcome", "success").increment();
                    }
                """), "logast.yaml", policy));
    }

    @Test
    void entrypointTimedByItsObservation() throws IOException {
        String controller = """
                package x;

                import io.micrometer.core.instrument.MeterRegistry;
                import io.micrometer.core.instrument.Timer;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class ManifestController {
                    private final MeterRegistry registry;

                    public ManifestController(MeterRegistry registry) {
                        this.registry = registry;
                    }

                    @GetMapping("/manifests/daily")
                    public String daily() {
                BODY    }
                }
                """;
        fires(RuleCatalog.METRIC_DIRECT_REGISTRY, Map.of(java("ManifestController"), controller.replace("BODY", """
                        Timer.Sample sample = Timer.start(registry);
                        try {
                            return "manifest";
                        } finally {
                            sample.stop(registry.timer("manifest.daily"));
                        }
                """)));
        gone(RuleCatalog.METRIC_DIRECT_REGISTRY, "the hand-made timer dropped (http.server.requests times it)", Map.of(java("ManifestController"),
                controller.replace("BODY", "        return \"manifest\";\n")));
    }

    @Test
    void loggedOutcomeIsCounted() throws IOException {
        String courier = """
                package x;

                import io.micrometer.core.instrument.Counter;
                import io.micrometer.core.instrument.MeterRegistry;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class Courier {
                    private static final Logger log = LoggerFactory.getLogger(Courier.class);
                    private final MeterRegistry registry;

                    public Courier(MeterRegistry registry) {
                        this.registry = registry;
                    }

                    public void deliver(String parcelId) {
                        log.info("Parcel delivered [parcelId={}]", parcelId);
                COUNT    }
                }
                """;
        fires(RuleCatalog.METRIC_OUTCOME_UNMEASURED, Map.of(java("Courier"), courier.replace("COUNT", "")));
        gone(RuleCatalog.METRIC_OUTCOME_UNMEASURED, "a counter for the outcome", Map.of(java("Courier"), courier.replace("COUNT",
                "        Counter.builder(\"parcel\").tag(\"outcome\", \"delivered\").register(registry).increment();\n")));
        // the starter's Outcomes is not on the fixture's classpath: the call is recognised by its name
        gone(RuleCatalog.METRIC_OUTCOME_UNMEASURED, "Outcomes.count(..) after the line", Map.of(java("Courier"), courier.replace("COUNT",
                "        Outcomes.count(\"parcel\", \"delivered\");\n"), java("Outcomes"), """
                package x;

                public final class Outcomes {
                    public static void count(String name, String outcome) {
                    }
                }
                """));
    }

    // ---- ROW_BY_ROW_WRITE ------------------------------------------------------------------------------------------

    @Test
    void oneBatchWriteInsteadOfOnePerRow() throws IOException {
        String job = """
                package x;

                import java.util.ArrayList;
                import java.util.List;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelPurge {
                    private final ParcelRepository repository;

                    public ParcelPurge(ParcelRepository repository) {
                        this.repository = repository;
                    }

                    public void purge() {
                BODY    }
                }
                """;
        String repository = """
                package x;

                import java.util.Collection;
                import java.util.List;
                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.springframework.stereotype.Repository;

                @Repository
                public class ParcelRepository {
                    private final Map<String, String> parcels = new ConcurrentHashMap<>();

                    public Collection<String> findAll() {
                        return List.copyOf(parcels.keySet());
                    }

                    public void delete(String parcelId) {
                        parcels.remove(parcelId);
                    }

                    public void deleteAll(Collection<String> parcelIds) {
                        parcelIds.forEach(parcels::remove);
                    }

                    public void deleteEmpty() {
                        parcels.values().removeIf(String::isEmpty);
                    }
                }
                """;
        fires(RuleCatalog.ROW_BY_ROW_WRITE, Map.of(java("ParcelPurge"), job.replace("BODY", """
                        for (String parcelId : repository.findAll()) {
                            if (parcelId.startsWith("E")) {
                                repository.delete(parcelId);
                            }
                        }
                """), java("ParcelRepository"), repository));
        gone(RuleCatalog.ROW_BY_ROW_WRITE, "collected, then one batch write", Map.of(java("ParcelPurge"), job.replace("BODY", """
                        List<String> empty = new ArrayList<>();
                        for (String parcelId : repository.findAll()) {
                            if (parcelId.startsWith("E")) {
                                empty.add(parcelId);
                            }
                        }
                        repository.deleteAll(empty);
                """), java("ParcelRepository"), repository));
        gone(RuleCatalog.ROW_BY_ROW_WRITE, "one bulk statement", Map.of(java("ParcelPurge"), job.replace("BODY", """
                        repository.deleteEmpty();
                """), java("ParcelRepository"), repository));
    }

    // ---- UNBOUNDED_EXECUTOR (Executors factory) --------------------------------------------------------------------

    @Test
    void handMadePoolWithABoundedQueue() throws IOException {
        String jobs = """
                package x;

                import java.util.concurrent.ArrayBlockingQueue;
                import java.util.concurrent.ExecutorService;
                import java.util.concurrent.Executors;
                import java.util.concurrent.ThreadPoolExecutor;
                import java.util.concurrent.TimeUnit;
                import org.springframework.stereotype.Component;

                @Component
                public class ManifestJobs {
                    private final ExecutorService pool = POOL;

                    public void start(Runnable job) {
                        pool.execute(job);
                    }
                }
                """;
        fires(RuleCatalog.UNBOUNDED_EXECUTOR, Map.of(java("ManifestJobs"), jobs.replace("POOL", "Executors.newFixedThreadPool(4)")));
        gone(RuleCatalog.UNBOUNDED_EXECUTOR, "new ThreadPoolExecutor(.., new ArrayBlockingQueue<>(capacity), CallerRunsPolicy)",
                Map.of(java("ManifestJobs"), jobs.replace("POOL", "new ThreadPoolExecutor(4, 4, 60, TimeUnit.SECONDS,\n"
                        + "            new ArrayBlockingQueue<>(100), new ThreadPoolExecutor.CallerRunsPolicy())")));
    }

    // ---- ASYNC_CONTEXT_LOSS (parallel stream), ASYNC_ERROR_LOST ----------------------------------------------------

    @Test
    void sequentialStreamKeepsTheContext() throws IOException {
        String exporter = """
                package x;

                import java.util.List;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ManifestWriter {
                    private static final Logger log = LoggerFactory.getLogger(ManifestWriter.class);

                    public void write(List<String> manifestIds) {
                        manifestIds.STREAM().forEach(this::writeOne);
                    }

                    private void writeOne(String manifestId) {
                        log.debug("Manifest written");
                    }
                }
                """;
        fires(RuleCatalog.ASYNC_CONTEXT_LOSS, Map.of(java("ManifestWriter"), exporter.replace("STREAM", "parallelStream")));
        gone(RuleCatalog.ASYNC_CONTEXT_LOSS, "a sequential stream", Map.of(java("ManifestWriter"), exporter.replace("STREAM", "stream")));
    }

    @Test
    void submittedWorkKeepsItsFailure() throws IOException {
        String sweeper = """
                package x;

                import java.util.concurrent.ExecutorService;
                import java.util.concurrent.Future;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class CacheSweeper {
                    private static final Logger log = LoggerFactory.getLogger(CacheSweeper.class);
                    private final ExecutorService pool;

                    public CacheSweeper(ExecutorService pool) {
                        this.pool = pool;
                    }

                    public RESULT sweepLater() {
                        CALL;
                    }

                    private void sweep() {
                        log.debug("Cache sweep completed");
                    }
                }
                """;
        fires(RuleCatalog.ASYNC_ERROR_LOST, Map.of(java("CacheSweeper"), sweeper.replace("RESULT", "void").replace("CALL", "pool.submit(this::sweep)")));
        gone(RuleCatalog.ASYNC_ERROR_LOST, "execute(…) for fire-and-forget work", Map.of(java("CacheSweeper"),
                sweeper.replace("RESULT", "void").replace("CALL", "pool.execute(this::sweep)")));
        gone(RuleCatalog.ASYNC_ERROR_LOST, "the Future kept (returned to the caller)", Map.of(java("CacheSweeper"),
                sweeper.replace("RESULT", "Future<?>").replace("CALL", "return pool.submit(this::sweep)")));
    }

    // ---- AREA_MDC_MISSING ------------------------------------------------------------------------------------------

    @Test
    void areaKeySetWhereWorkEnters() throws IOException {
        String policy = PACKS + """
                areas:
                  billing:
                    packages: [x.billing]
                    requiredMdc: [parcelId]
                """;
        String controller = """
                package x;

                import org.slf4j.MDC;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;
                import x.billing.Biller;

                @RestController
                public class ParcelController {
                    private final Biller biller;

                    public ParcelController(Biller biller) {
                        this.biller = biller;
                    }

                    @PostMapping("/parcels/{ref}/bill")
                    public void bill(@PathVariable String ref) {
                BODY    }
                }
                """;
        Map<String, String> before = Map.of("logast.yaml", policy, java("ParcelController"),
                controller.replace("BODY", "        biller.bill(ref, 100);\n"), "src/main/java/x/billing/Biller.java", """
                        package x.billing;

                        import org.slf4j.Logger;
                        import org.slf4j.LoggerFactory;
                        import org.springframework.stereotype.Component;

                        @Component
                        public class Biller {
                            private static final Logger log = LoggerFactory.getLogger(Biller.class);

                            public void bill(String ref, long amountCents) {
                                charge(amountCents);
                            }

                            private void charge(long amountCents) {
                                log.info("Charge completed [amountCents={}]", amountCents);
                            }
                        }
                        """);
        fires(RuleCatalog.AREA_MDC_MISSING, before);
        gone(RuleCatalog.AREA_MDC_MISSING, "parcelId set once at the entrypoint", with(before, java("ParcelController"), controller.replace("BODY", """
                        try (MDC.MDCCloseable scope = MDC.putCloseable("parcelId", ref)) {
                            biller.bill(ref, 100);
                        }
                """)));
    }

    // ---- TRACING_EXPORT_UNCONFIGURED -------------------------------------------------------------------------------

    /** #89: the OTLP endpoint is per environment: a profile file or the deployment's environment sets it. */
    @Test
    void tracingExportWithAnEndpointPerEnvironment() throws IOException {
        Map<String, String> before = Map.of(java("RemedyApplication"), """
                package x;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class RemedyApplication {
                }
                """);
        fires(RuleCatalog.TRACING_EXPORT_UNCONFIGURED, before);
        gone(RuleCatalog.TRACING_EXPORT_UNCONFIGURED, "the endpoint in a profile's configuration", with(before,
                "src/main/resources/application-prod.yml", """
                        management:
                          opentelemetry:
                            tracing:
                              export:
                                otlp:
                                  endpoint: http://otel-collector:4318/v1/traces
                        """));
        gone(RuleCatalog.TRACING_EXPORT_UNCONFIGURED, "OTEL_EXPORTER_OTLP_ENDPOINT in the deployment", with(before,
                "deploy/deployment.yaml", """
                        env:
                          - name: OTEL_EXPORTER_OTLP_ENDPOINT
                            value: http://otel-collector:4318
                        """));
    }

    // ---- TRACE_ID_NOT_LOGGED ---------------------------------------------------------------------------------------

    /** #89: a custom logback pattern with the trace id, or with Spring Boot's correlation pattern, is matched to traces. */
    @Test
    void customLogPatternWithTheTraceId() throws IOException {
        String logback = """
                <configuration>
                    <property name="LINE" value="%%d %%-5level %s%%logger{36} - %%msg%%n"/>
                    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
                        <encoder>
                            <pattern>${LINE}</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="CONSOLE"/>
                    </root>
                </configuration>
                """;
        Map<String, String> before = Map.of("logast.yaml", "packs: [tracing]\n", java("RemedyApplication"), """
                package x;

                import org.springframework.boot.autoconfigure.SpringBootApplication;

                @SpringBootApplication
                public class RemedyApplication {
                }
                """, "src/main/resources/logback-spring.xml", logback.formatted(""));
        fires(RuleCatalog.TRACE_ID_NOT_LOGGED, before);
        gone(RuleCatalog.TRACE_ID_NOT_LOGGED, "%X{traceId} in the pattern", with(before,
                "src/main/resources/logback-spring.xml", logback.formatted("[%X{traceId:-},%X{spanId:-}] ")));
        gone(RuleCatalog.TRACE_ID_NOT_LOGGED, "Spring Boot's correlation pattern", with(before,
                "src/main/resources/logback-spring.xml", logback.formatted("${LOG_CORRELATION_PATTERN:-}")));

        // no file of its own: Spring Boot's console pattern replaced by a property
        Map<String, String> property = new LinkedHashMap<>(before);
        property.remove("src/main/resources/logback-spring.xml");
        fires(RuleCatalog.TRACE_ID_NOT_LOGGED, with(property, "src/main/resources/application.yml", """
                spring:
                  application:
                    name: remedy
                logging:
                  pattern:
                    console: "%d %-5level %logger - %msg%n"
                """));
        gone(RuleCatalog.TRACE_ID_NOT_LOGGED, "the correlation pattern in logging.pattern.console", with(property,
                "src/main/resources/application.yml", """
                        spring:
                          application:
                            name: remedy
                        logging:
                          pattern:
                            console: "%d %-5level ${LOG_CORRELATION_PATTERN:-}%logger - %msg%n"
                        """));
    }

    // ---- ERROR_RESPONSE_UNTRACED (#291) ------------------------------------------------------------------------------

    /** #291: a proposal until the service sets logging-support.problem-trace-id.enabled itself; false is a decision too. */
    @Test
    void theTraceIdInErrorBodiesIsDecidedByTheProperty() throws IOException {
        Map<String, String> before = Map.of(java("CrateController"), """
                package x;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class CrateController {
                    @GetMapping("/crates/{crateId}")
                    public String crate(@PathVariable String crateId) {
                        return crateId;
                    }
                }
                """);
        fires(RuleCatalog.ERROR_RESPONSE_UNTRACED, before);
        gone(RuleCatalog.ERROR_RESPONSE_UNTRACED, "decided against in application.yml", with(before, "src/main/resources/application.yml",
                "logging-support:\n  problem-trace-id:\n    enabled: false\n"));
    }

    // ---- SSE_BROADCAST_CONTEXT -------------------------------------------------------------------------------------

    /**
     * #17: a broadcast to the stored emitters whose per-subscriber line names the subscriber, or that leaves the
     * per-subscriber outcome to the emitter's own callback (registered at subscribe, with the subscriber's context).
     */
    @Test
    void broadcastLinesNameTheSubscriber() throws IOException {
        String feed = """
                package x;

                import java.io.IOException;
                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;
                import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

                @Component
                public class Feed {
                    private static final Logger log = LoggerFactory.getLogger(Feed.class);
                    private final Map<String, SseEmitter> emitters = new ConcurrentHashMap<>();

                    public void publish(String item) {
                        emitters.forEach((subscriberId, emitter) -> {
                            try {
                                emitter.send(item);
                            } catch (IOException e) {
                                %s
                            }
                        });
                    }
                }
                """;
        Map<String, String> before = Map.of(java("Feed"), feed.formatted("log.warn(\"Push failed\", e);"));
        fires(RuleCatalog.SSE_BROADCAST_CONTEXT, before);
        gone(RuleCatalog.SSE_BROADCAST_CONTEXT, "the subscriber named in the line",
                with(before, java("Feed"), feed.formatted("log.warn(\"Push to {} failed\", subscriberId, e);")));
        gone(RuleCatalog.SSE_BROADCAST_CONTEXT, "the outcome left to the emitter's onError callback",
                with(before, java("Feed"), feed.formatted("emitters.remove(subscriberId);")));
    }

    // ---- REQUEST_NOT_VALIDATED / #52 library advice ---------------------------------------------------------------

    private static final Map<String, String> LABEL_REQUEST = Map.of(java("LabelRequest"), """
            package x;

            import jakarta.validation.constraints.NotBlank;

            public record LabelRequest(@NotBlank String labelCode) {
            }
            """);

    private static String labelController(String parameter) {
        return """
                package x;

                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class LabelController {
                    @PostMapping("/labels")
                    public String create(%s LabelRequest request) {
                        return request.labelCode();
                    }
                }
                """.formatted(parameter);
    }

    @Test
    void requestBodyValidatedWithValid() throws IOException {
        Map<String, String> before = with(LABEL_REQUEST, java("LabelController"), labelController("@RequestBody"));
        fires(RuleCatalog.REQUEST_NOT_VALIDATED, before);
        gone(RuleCatalog.REQUEST_NOT_VALIDATED, "@Valid on the parameter", with(before, java("LabelController"),
                labelController("@jakarta.validation.Valid @RequestBody")));
        gone(RuleCatalog.REQUEST_NOT_VALIDATED, "@Validated on the parameter", with(before, java("LabelController"),
                labelController("@org.springframework.validation.annotation.Validated @RequestBody")));
    }

    /** #52: the exception is mapped by a @RestControllerAdvice in a library jar, which the sources do not show. */
    @Test
    void exceptionMappedByAnAdviceInALibrary() throws IOException {
        Map<String, String> before = Map.of(java("LabelController"), """
                package x;

                import org.orchardlib.errors.NotFound;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class LabelController {
                    @GetMapping("/labels/{labelCode}")
                    public String label(@PathVariable String labelCode) {
                        throw new LabelMissing(labelCode);
                    }

                    static class LabelMissing extends NotFound {
                        LabelMissing(String labelCode) {
                            super("no label " + labelCode);
                        }
                    }
                }
                """);
        Map<String, String> base = Map.of("org/orchardlib/errors/NotFound.java", """
                package org.orchardlib.errors;

                public class NotFound extends RuntimeException {
                    public NotFound(String message) {
                        super(message);
                    }
                }
                """);
        Path without = stubJar(base);
        assertThat(RuleLedgerTest.mentioned(scan(before, List.of(without)))).as("no handler maps it").contains(RuleCatalog.UNMAPPED_EXCEPTION);
        Files.move(without, dir.resolve("without.jar"));
        deleteTree(dir.resolve("stubs"));
        Path with = stubJar(with(base, "org/orchardlib/errors/PlatformErrors.java", """
                package org.orchardlib.errors;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                public class PlatformErrors {
                    @ExceptionHandler(NotFound.class)
                    ProblemDetail notFound(NotFound e) {
                        return ProblemDetail.forStatus(HttpStatus.NOT_FOUND);
                    }
                }
                """));
        assertThat(RuleLedgerTest.mentioned(scan(before, List.of(with)))).as("the library's advice maps it")
                .doesNotContain(RuleCatalog.UNMAPPED_EXCEPTION);
    }

    private static void deleteTree(Path root) throws IOException {
        try (java.util.stream.Stream<Path> s = Files.walk(root)) {
            for (Path p : s.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}

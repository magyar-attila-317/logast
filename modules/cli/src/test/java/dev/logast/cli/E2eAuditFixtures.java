package dev.logast.cli;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eBase.*;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #398: the code and stubs the audit pack's scenarios write into a service. */
final class E2eAuditFixtures {
    private E2eAuditFixtures() {
    }

    /** #51: a library jar (published OpenAPI interfaces) with a mapped interface and a composed mapping annotation. */
    static final Map<String, String> SHELF_LIBRARY = Map.of(
            "com/example/lib/shelf/ShelfApi.java", """
                    package com.example.lib.shelf;

                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestMapping;

                    @RequestMapping("/shelves")
                    public interface ShelfApi {
                        String SHELF = "/{shelfId}";

                        @ReadOnlyGet(SHELF)
                        String shelf(@PathVariable("shelfId") String shelfId);

                        @PostMapping(path = SHELF + "/restock")
                        String restock(@PathVariable("shelfId") String shelfId);
                    }
                    """,
            "com/example/lib/shelf/ApiController.java", """
                    package com.example.lib.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.web.bind.annotation.RestController;

                    @Target(ElementType.TYPE)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RestController
                    public @interface ApiController {
                    }
                    """,
            "com/example/lib/shelf/ReadOnlyGet.java", """
                    package com.example.lib.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.core.annotation.AliasFor;
                    import org.springframework.web.bind.annotation.RequestMapping;
                    import org.springframework.web.bind.annotation.RequestMethod;

                    @Target(ElementType.METHOD)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RequestMapping(method = RequestMethod.GET)
                    public @interface ReadOnlyGet {
                        @AliasFor(annotation = RequestMapping.class)
                        String[] value() default {};
                    }
                    """);

    /**
     * Stand-ins for Spring Security, Spring Boot Actuator's audit types and Spring Data JPA, which are not on the e2e
     * classpath (adding them would change every scenario): only the types and members the audit scenario uses.
     */
    static final Map<String, String> AUDIT_LIBRARY_STUBS = Map.of(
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
            "org/springframework/security/authorization/event/AuthorizationDeniedEvent.java", """
                    package org.springframework.security.authorization.event;

                    public class AuthorizationDeniedEvent extends AuthorizationEvent {
                        public AuthorizationDeniedEvent(Object source) {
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
                    """,
            "org/springframework/data/jpa/repository/JpaRepository.java", """
                    package org.springframework.data.jpa.repository;

                    public interface JpaRepository<T, ID> extends org.springframework.data.repository.ListCrudRepository<T, ID> {
                    }
                    """,
            "org/springframework/data/jpa/repository/Modifying.java", """
                    package org.springframework.data.jpa.repository;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Modifying {
                    }
                    """,
            "org/springframework/data/jpa/repository/Query.java", """
                    package org.springframework.data.jpa.repository;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Query {
                        String value() default "";
                    }
                    """);

    static final IoAction SHELF_AUDIT = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/shelf");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ShelfSlot.java"), """
                package com.example.e2e.shelf;

                import org.springframework.data.annotation.Id;
                import org.springframework.data.annotation.LastModifiedBy;

                /** Audited: Spring Data fills lastModifiedBy when a slot is saved (table shelf_slot). */
                public class ShelfSlot {
                    @Id
                    private String id;
                    private String status;
                    @LastModifiedBy
                    private String lastModifiedBy;
                }
                """);
        Files.writeString(dir.resolve("ShelfSlotRepository.java"), """
                package com.example.e2e.shelf;

                import org.springframework.data.jpa.repository.JpaRepository;
                import org.springframework.data.jpa.repository.Modifying;
                import org.springframework.data.jpa.repository.Query;

                public interface ShelfSlotRepository extends JpaRepository<ShelfSlot, String> {
                    /** A bulk update: the auditing listener does not run, lastModifiedBy stays as it was. */
                    @Modifying
                    @Query("update ShelfSlot s set s.status = :status where s.id = :id")
                    int markStatus(String id, String status);

                    /** Sets the editor itself: audited. */
                    @Modifying
                    @Query("update ShelfSlot s set s.status = :status, s.lastModifiedBy = :by where s.id = :id")
                    int markStatusBy(String id, String status, String by);

                    /** A delete: no row left to say who changed it last. */
                    @Modifying
                    @Query("delete from ShelfSlot s where s.status = 'EMPTY'")
                    int purgeEmpty();
                }
                """);
        Files.writeString(dir.resolve("ShelfSlotWriter.java"), """
                package com.example.e2e.shelf;

                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.JdbcClient;
                import org.springframework.stereotype.Repository;

                @Repository
                public class ShelfSlotWriter {
                    private static final String ADD_SLOT = "insert into shelf_slot (id, status) values (?, ?)";

                    private final JdbcTemplate jdbc;
                    private final JdbcClient client;

                    public ShelfSlotWriter(JdbcTemplate jdbc, JdbcClient client) {
                        this.jdbc = jdbc;
                        this.client = client;
                    }

                    public int block(String slotId) {
                        return jdbc.update("update shelf_slot set status = 'BLOCKED' where id = ?", slotId);
                    }

                    public int release(String slotId, String by) {
                        return jdbc.update("update shelf_slot set status = 'FREE', last_modified_by = ? where id = ?", by, slotId);
                    }

                    public int add(String slotId) {
                        return client.sql(ADD_SLOT).param(slotId).param("FREE").update();
                    }
                }
                """);
        Files.writeString(dir.resolve("ShelfAuditing.java"), """
                package com.example.e2e.shelf;

                import java.util.Optional;
                import org.springframework.boot.actuate.audit.InMemoryAuditEventRepository;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.context.annotation.Profile;
                import org.springframework.data.domain.AuditorAware;

                @Configuration
                public class ShelfAuditing {
                    @Bean
                    AuditorAware<String> shelfAuditor() {
                        return () -> Optional.of("system");
                    }

                    /** Boot records logins and denied access here: in memory, bounded, gone on restart. */
                    @Bean
                    InMemoryAuditEventRepository auditEvents() {
                        return new InMemoryAuditEventRepository();
                    }

                    /** Only for local runs: what Boot recommends it for. */
                    @Bean
                    @Profile("local")
                    InMemoryAuditEventRepository localAuditEvents() {
                        return new InMemoryAuditEventRepository();
                    }
                }
                """);
        Files.writeString(dir.resolve("ShelfAccessWatch.java"), """
                package com.example.e2e.shelf;

                import java.util.concurrent.atomic.AtomicLong;
                import org.springframework.context.event.EventListener;
                import org.springframework.security.authorization.event.AuthorizationDeniedEvent;
                import org.springframework.stereotype.Component;

                /** Counts denied access, but nothing publishes authorization events. */
                @Component
                public class ShelfAccessWatch {
                    private final AtomicLong denied = new AtomicLong();

                    @EventListener
                    public void onDenied(AuthorizationDeniedEvent event) {
                        denied.incrementAndGet();
                    }
                }
                """);
    };

    /** Stand-ins for Spring Security's SecurityContextHolder, which the badge scenario reads the acting user from. */
    static final Map<String, String> SECURITY_CONTEXT_STUBS = Map.of(
            "org/springframework/security/core/Authentication.java", """
                    package org.springframework.security.core;

                    public interface Authentication extends java.security.Principal {
                    }
                    """,
            "org/springframework/security/core/context/SecurityContext.java", """
                    package org.springframework.security.core.context;

                    public interface SecurityContext {
                        org.springframework.security.core.Authentication getAuthentication();
                    }
                    """,
            "org/springframework/security/core/context/SecurityContextHolder.java", """
                    package org.springframework.security.core.context;

                    public final class SecurityContextHolder {
                        private SecurityContextHolder() {
                        }

                        public static SecurityContext getContext() {
                            return null;
                        }
                    }
                    """);

    static final IoAction BADGE_AUDIT = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/badge");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("BadgeAuditLog.java"), """
                package com.example.e2e.badge;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                /** Writes audit records as log lines on the audit logger: complete, and out the moment they are written. */
                @Component
                public class BadgeAuditLog {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    public void record(String action, String badgeId, String actor, String outcome) {
                        AUDIT.info("Badge audit record [action={}, badgeId={}, actor={}, outcome={}]", action, badgeId, actor, outcome);
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeAuditStore.java"), """
                package com.example.e2e.badge;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.slf4j.MDC;
                import org.springframework.security.core.context.SecurityContextHolder;
                import org.springframework.stereotype.Component;

                /** Writes audit records to a store (here: in memory). */
                @Component
                public class BadgeAuditStore {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    /** Neither the outcome nor the request it belongs to. */
                    public void note(String action, String badgeId, String actor) {
                        entries.add(actor + " " + action + " " + badgeId);
                    }

                    /** Complete: outcome and trace id passed in. */
                    public void record(String action, Object details, String actor, String outcome, String traceId) {
                        entries.add(traceId + " " + actor + " " + action + " " + details + " " + outcome);
                    }

                    /** Complete, reading the actor and the trace id itself. */
                    public void recordCurrent(String action, String badgeId, String outcome) {
                        String actor = SecurityContextHolder.getContext().getAuthentication().getName();
                        entries.add(MDC.get("traceId") + " " + actor + " " + action + " " + badgeId + " " + outcome);
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeRequest.java"), """
                package com.example.e2e.badge;

                /** What the client sends to issue a badge, its PIN included. */
                public record BadgeRequest(String badgeId, String holder, String pin) {
                }
                """);
        Files.writeString(dir.resolve("BadgeService.java"), """
                package com.example.e2e.badge;

                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.slf4j.MDC;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class BadgeService {
                    private final Map<String, String> badges = new ConcurrentHashMap<>();
                    private final BadgeAuditLog auditLog;
                    private final BadgeAuditStore auditStore;

                    public BadgeService(BadgeAuditLog auditLog, BadgeAuditStore auditStore) {
                        this.auditLog = auditLog;
                        this.auditStore = auditStore;
                    }

                    /** The record is a log line, written before the transaction commits. */
                    @Transactional
                    public void revoke(String badgeId, String actor) {
                        badges.remove(badgeId);
                        auditLog.record("badge.revoke", badgeId, actor, "done");
                    }

                    /** The failure is recorded in the catch: the transaction rolls back and the record says so. */
                    @Transactional
                    public void suspend(String badgeId, String actor) {
                        try {
                            badges.put(badgeId, "SUSPENDED");
                        } catch (RuntimeException e) {
                            auditLog.record("badge.suspend", badgeId, actor, "failed");
                            throw e;
                        }
                    }

                    /** A record in the store, not a log line: logast cannot tell it leaves the transaction. */
                    @Transactional
                    public void renew(String badgeId, String actor) {
                        badges.put(badgeId, "ACTIVE");
                        auditStore.record("badge.renew", badgeId, actor, "done", MDC.get("traceId"));
                    }

                    /** Neither outcome nor trace id in the record. */
                    public void lock(String badgeId, String actor) {
                        badges.put(badgeId, "LOCKED");
                        auditStore.note("badge.lock", badgeId, actor);
                    }

                    /** The new PIN and the request holding the PIN go into the record; the token id does not leak it. */
                    public void changePin(String badgeId, String newPin, String tokenId, BadgeRequest request, String actor) {
                        badges.put(badgeId, newPin);
                        auditStore.record("badge.pin", newPin, actor, "done", MDC.get("traceId"));
                        auditStore.record("badge.issue", request, actor, "done", MDC.get("traceId"));
                        auditStore.record("badge.token", tokenId, actor, "done", MDC.get("traceId"));
                    }

                    /** On another thread: the store reads the security context there, which is empty. */
                    @Async
                    public void expire(String badgeId) {
                        badges.remove(badgeId);
                        auditStore.recordCurrent("badge.expire", badgeId, "done");
                    }

                    /** On another thread, with the actor read on the request thread and passed in. */
                    @Async
                    public void archive(String badgeId, String actor) {
                        badges.remove(badgeId);
                        auditStore.record("badge.archive", badgeId, actor, "done", MDC.get("traceId"));
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeController.java"), """
                package com.example.e2e.badge;

                import java.security.Principal;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RequestParam;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class BadgeController {
                    private final BadgeService badges;

                    public BadgeController(BadgeService badges) {
                        this.badges = badges;
                    }

                    @PostMapping("/badges/{badgeId}/revoke")
                    public void revoke(@PathVariable String badgeId, Principal principal) {
                        badges.revoke(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/suspend")
                    public void suspend(@PathVariable String badgeId, Principal principal) {
                        badges.suspend(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/renew")
                    public void renew(@PathVariable String badgeId, Principal principal) {
                        badges.renew(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/lock")
                    public void lock(@PathVariable String badgeId, Principal principal) {
                        badges.lock(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/pin")
                    public void changePin(@PathVariable String badgeId, @RequestParam String newPin, @RequestParam String tokenId,
                                          @RequestBody BadgeRequest request, Principal principal) {
                        badges.changePin(badgeId, newPin, tokenId, request, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/expire")
                    public void expire(@PathVariable String badgeId) {
                        badges.expire(badgeId);
                    }

                    @PostMapping("/badges/{badgeId}/archive")
                    public void archive(@PathVariable String badgeId, Principal principal) {
                        badges.archive(badgeId, principal.getName());
                    }
                }
                """);
        Path resources = app.resolve("src/main/resources");
        // the service's own logback file (a file appender, so the logging pack keeps it): no logger for "audit"
        Files.writeString(resources.resolve("logback-spring.xml"), """
                <configuration>
                    <appender name="FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
                        <file>logs/service.log</file>
                        <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
                            <fileNamePattern>logs/service.%d.log</fileNamePattern>
                        </rollingPolicy>
                        <encoder>
                            <pattern>%d %level %logger %msg%n</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="FILE"/>
                    </root>
                </configuration>
                """);
        // the records are written at INFO
        Files.writeString(resources.resolve("application.properties"), "logging.level.audit=WARN\n");
    };

    static void assertBadgeFindings(String findings) {
        assertThat(findings).as("item 2: no outcome, no trace id")
                .contains("The audit records BadgeAuditStore.note writes (1 call) do not say whether the action succeeded, "
                        + "nor which request they belong to")
                .as("both passed in, or read").doesNotContain("records BadgeAuditStore.record ")
                .doesNotContain("records BadgeAuditStore.recordCurrent").doesNotContain("records BadgeAuditLog.record");
        assertThat(findings).as("item 5: a log line inside the transaction")
                .contains("The audit record record(…) in BadgeService.revoke is written inside the transaction of BadgeService.revoke")
                .as("the failure in a catch; a store").doesNotContain("in BadgeService.suspend is written inside")
                .doesNotContain("in BadgeService.renew is written inside");
        assertThat(findings).as("item 6: no logger for audit in logback-spring.xml; its level above the records")
                .contains("logback-spring.xml has no <logger name=\"audit\">")
                .contains("logging.level.audit is WARN, but audit records are written at INFO");
        assertThat(findings).as("item 7: a PIN, a request holding one; not a token id")
                .contains("in BadgeService.changePin holds a secret: newPin")
                .contains("holds a secret: request (its pin)")
                .doesNotContain("holds a secret: tokenId");
        assertThat(findings).as("item 3: the security context read on an @Async thread; not the actor passed in")
                .contains("The audit record recordCurrent(…) in BadgeService.expire reads the acting user from the security "
                        + "context on another thread")
                .doesNotContain("in BadgeService.archive reads the acting user");
    }
}

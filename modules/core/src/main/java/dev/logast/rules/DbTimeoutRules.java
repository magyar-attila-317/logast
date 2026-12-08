package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class DbTimeoutRules extends ResilienceSupport {
    DbTimeoutRules(RuleContext ctx) {
        super(ctx);
    }

    /**
     * DB_NO_TIMEOUT: JdbcTemplate (and NamedParameterJdbcTemplate / JdbcClient, which Boot builds on it) without a query
     * timeout: spring.jdbc.template.query-timeout has no default, the driver's usually means none, so a hanging query
     * holds its connection and thread forever. AUTO, with a generous policy value. A transaction timeout
     * (spring.transaction.default-timeout, also no default) applies to every @Transactional: reported only.
     */
    void dbTimeouts() {
        Map<String, String> props = ctx.a.springProperties;
        List<String[]> users = new ArrayList<>();
        for (ClassInfo c : ctx.methodsOwners()) {
            for (Statement s : c.decl().getBody().getStatements()) {
                if (s instanceof J.VariableDeclarations vd && JDBC_TYPES.stream().anyMatch(t -> TypeUtils.isAssignableTo(t, vd.getType()))) {
                    users.add(new String[]{c.file().relPath(), String.valueOf(Pos.line(vd))});
                }
            }
        }
        if (!users.isEmpty() && !props.containsKey("spring.jdbc.template.query-timeout")) {
            String[] first = users.getFirst();
            String timeout = ctx.policy.resilience().dbQueryTimeout();
            OrderBuilder b = ctx.order(RuleCatalog.DB_NO_TIMEOUT, "jdbc-query-timeout").at(first[0], Integer.parseInt(first[1]))
                    .title("JdbcTemplate without a query timeout: Spring Boot sets none and the driver's default is usually none, "
                            + "so a hanging query holds its connection and thread forever")
                    .suggestion("Sets spring.jdbc.template.query-timeout=" + timeout + " (policy resilience.dbQueryTimeout): "
                            + "generous on purpose, to stop \"forever\" without cutting off long batch queries; lower it where "
                            + "queries are known to be short.");
            if (proposedOnly(b, "dbQueryTimeout", "spring.jdbc.template.query-timeout=" + timeout)) {
                ServiceYaml.merge(ctx, b, "spring:\n  jdbc:\n    template:\n      query-timeout: " + timeout + "\n");
            }
            users.stream().skip(1).forEach(u -> b.location(u[0], Integer.parseInt(u[1]), RuleCatalog.DB_NO_TIMEOUT));
        }
        jpaQueryTimeout();
        // not tied to a JdbcTemplate: a JPA-only service's transactions have no timeout either (#85)
        List<MethodInfo> untimed = ctx.methods().stream().filter(m -> TRANSACTIONAL.stream().anyMatch(m::hasAnnotation))
                .filter(m -> !transactionTimeout(m)).toList();
        if (!untimed.isEmpty() && !props.containsKey("spring.transaction.default-timeout")) {
            ctx.order(RuleCatalog.DB_NO_TIMEOUT, "transaction-timeout").at(ServiceYaml.path(ctx), 1)
                    .title("Transactions without a timeout: spring.transaction.default-timeout has no default, so a transaction "
                            + "waiting on a lock or a slow statement holds its connection indefinitely")
                    .suggestion("Decide a default (spring.transaction.default-timeout) above the longest legitimate transaction, "
                            + "or set timeout = … on the @Transactional methods that need one. Not applied automatically: it "
                            + "applies to every @Transactional, batch jobs included.")
                    .basis("@Transactional methods without timeout = … exist (" + untimed.getFirst().label()
                            + (untimed.size() > 1 ? " and " + (untimed.size() - 1) + " more" : "")
                            + ") and no Spring configuration file sets spring.transaction.default-timeout")
                    .doneWhen("spring.transaction.default-timeout is set in the Spring configuration, or every @Transactional "
                            + "method (or its class) has a timeout");
        }
    }

    /**
     * DB_NO_TIMEOUT for JPA (#41): Spring Boot passes spring.jpa.properties.* on "(the prefix is stripped before adding
     * them to the entity manager)", Spring Boot reference, "SQL Databases", "Creating and Dropping JPA Databases"
     * (docs.spring.io/spring-boot/reference/data/sql.html); Hibernate keeps jakarta.persistence.query.timeout
     * (milliseconds) from there as a default session property and sets it as the timeout hint of every query a session
     * creates (SessionFactoryOptionsBuilder#initializeDefaultSessionProperties, SessionImpl#applyQuerySettingsAndHints:
     * the same in Hibernate 6.2, 6.6 and 7.1, i.e. Spring Boot 3.1+ and 4.x). It has no default. AUTO, with the
     * policy's generous DB timeout. It does not cover {@code find()} or the statements a flush runs; the transaction
     * timeout (reported below) does.
     */
    private void jpaQueryTimeout() {
        if (property("spring.jpa.properties.jakarta.persistence.query.timeout")
                || property("spring.jpa.properties.javax.persistence.query.timeout")) {
            return;
        }
        List<ClassInfo> jpa = ctx.methodsOwners().stream().filter(this::usesJpa)
                .sorted(Comparator.comparing((ClassInfo c) -> c.file().relPath()).thenComparingInt(c -> Pos.line(c.decl().getName())))
                .toList();
        Long millis = millis(ctx.policy.resilience().dbQueryTimeout());
        if (jpa.isEmpty() || millis == null) {
            return;
        }
        ClassInfo first = jpa.getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.DB_NO_TIMEOUT, "jpa-query-timeout").at(first.file().relPath(), Pos.line(first.decl().getName()))
                .title("JPA queries without a timeout: jakarta.persistence.query.timeout has no default, so a hanging query "
                        + "holds its connection and thread forever")
                .suggestion("Sets spring.jpa.properties.jakarta.persistence.query.timeout=" + millis + " (milliseconds, policy "
                        + "resilience.dbQueryTimeout): Hibernate applies it to every query a session creates. Generous on "
                        + "purpose; lower it where queries are known to be short.");
        if (proposedOnly(b, "dbQueryTimeout", "spring.jpa.properties.jakarta.persistence.query.timeout=" + millis)) {
            ServiceYaml.merge(ctx, b, "spring:\n  jpa:\n    properties:\n      jakarta.persistence.query.timeout: " + millis + "\n");
        }
        jpa.stream().skip(1).forEach(c -> b.location(c.file().relPath(), Pos.line(c.decl().getName()), RuleCatalog.DB_NO_TIMEOUT));
    }

    /**
     * The method's Spring @Transactional (its own, else its class's) sets a timeout. jakarta.transaction.Transactional
     * has no timeout attribute.
     */
    private static boolean transactionTimeout(MethodInfo m) {
        J.Annotation a = m.decl().getLeadingAnnotations().stream().filter(x -> TRANSACTIONAL.stream().anyMatch(t -> Annotations.is(x, t)))
                .findFirst().orElse(m.owner().decl().getLeadingAnnotations().stream()
                        .filter(x -> TRANSACTIONAL.stream().anyMatch(t -> Annotations.is(x, t))).findFirst().orElse(null));
        return a != null && Annotations.is(a, TRANSACTIONAL.getFirst()) && Annotations.attribute(a, "timeout", "timeoutString")
                .map(e -> e.printTrimmed()).filter(t -> !t.equals("-1") && !t.endsWith("TIMEOUT_DEFAULT") && !t.equals("\"\"")).isPresent();
    }
}

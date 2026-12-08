package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class AuditCommitRules extends AuditSupport {
    AuditCommitRules(AuditSupport.State state) {
        super(state);
    }


    // ---- audit record vs transaction outcome (#92 item 5) ---------------------------------------

    private static final List<String> TRANSACTIONAL = List.of("org.springframework.transaction.annotation.Transactional",
            "jakarta.transaction.Transactional");
    /** Senders whose message leaves at once, whatever the database transaction does. */
    private static final List<String> MESSAGING = List.of("org.springframework.kafka.core.KafkaOperations",
            "org.springframework.amqp.core.AmqpTemplate", "org.springframework.jms.core.JmsOperations",
            "org.springframework.cloud.stream.function.StreamBridge");

    /**
     * AUDIT_BEFORE_COMMIT (report): an audit call inside a transaction (a {@code @Transactional} method, or reached from
     * one on the same thread) whose audit method writes outside it: a log line, a message, an HTTP call, a method of its
     * own transaction (REQUIRES_NEW) or another thread. When the transaction rolls back, the record says the action
     * happened. A call in a catch block records the failure and is left alone; a record written through the same
     * database (a repository, JdbcTemplate) commits or rolls back with the action.
     */
    void beforeCommit() {
        Map<String, MethodInfo> inTx = new HashMap<>();   // method → the @Transactional method whose transaction it runs in
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() != null && transactional(m)) {
                Deque<Map.Entry<MethodInfo, Integer>> todo = new ArrayDeque<>(List.of(Map.entry(m, 0)));
                while (!todo.isEmpty()) {
                    var e = todo.poll();
                    if (inTx.putIfAbsent(e.getKey().key(), m) != null && e.getKey() != m || e.getValue() >= 3) {
                        continue;
                    }
                    for (var edge : ctx.a.graph.out(e.getKey())) {
                        if (edge.async() == dev.logast.graph.CallGraph.Async.NONE && !requiresNew(edge.to())) {
                            todo.add(Map.entry(edge.to(), e.getValue() + 1));
                        }
                    }
                }
            }
        }
        for (AuditCall c : auditCalls()) {
            MethodInfo tx = inTx.get(c.m().key());
            if (tx == null || c.inCatch() || c.deferred() || c.async() || ctx.ignored(c.m().file(), c.line(), RuleCatalog.AUDIT_BEFORE_COMMIT)) {
                continue;
            }
            String outside = targets(c.mi()).stream().map(t -> outsideWrite(t, 1)).filter(Objects::nonNull).findFirst().orElse(null);
            if (outside == null) {
                continue;
            }
            ctx.orderNth(RuleCatalog.AUDIT_BEFORE_COMMIT, c.m(), c.line(), "audit-before-commit")
                    .title("The audit record " + c.mi().getSimpleName() + "(…) in " + c.m().label() + " is written inside the "
                            + "transaction of " + tx.label() + " but goes out at once (" + outside + "): if the transaction "
                            + "rolls back, the record says the action happened")
                    .suggestion("Record it when the outcome is known: publish an event and record it in a "
                            + "@TransactionalEventListener (phase AFTER_COMMIT, and AFTER_ROLLBACK for the failure), or "
                            + "register a TransactionSynchronization; or write the record through the transaction's own "
                            + "database, so it rolls back with the action.")
                    .basis("the audit call is " + recognised(c.mi()))
                    .doneWhen("the audit call runs after commit (a @TransactionalEventListener, TransactionSynchronization), "
                            + "sits in a catch block, or its audit method writes only through the database");
        }
    }

    private static boolean transactional(MethodInfo m) {
        List<J.Annotation> all = new ArrayList<>(m.decl().getLeadingAnnotations());
        all.addAll(m.owner().decl().getLeadingAnnotations());
        for (J.Annotation a : all) {
            if (TRANSACTIONAL.stream().anyMatch(t -> Annotations.is(a, t))) {
                String p = Annotations.rawAttribute(a, "propagation").orElse("") + Annotations.rawAttribute(a, "value").orElse("");
                return !p.contains("NOT_SUPPORTED") && !p.contains("NEVER") && !p.contains("SUPPORTS");
            }
        }
        return false;
    }

    private static boolean requiresNew(MethodInfo m) {
        return m.decl().getLeadingAnnotations().stream().anyMatch(a -> TRANSACTIONAL.stream().anyMatch(t -> Annotations.is(a, t))
                && (Annotations.rawAttribute(a, "propagation").orElse("") + Annotations.rawAttribute(a, "value").orElse(""))
                .contains("REQUIRES_NEW"));
    }

    /** What the audit method (or a method it calls) writes outside the caller's transaction; null if nothing. */
    private String outsideWrite(MethodInfo t, int depth) {
        if (t.hasAnnotation("org.springframework.scheduling.annotation.Async")) {
            return t.label() + " runs @Async";
        }
        if (requiresNew(t)) {
            return t.label() + " commits on its own (REQUIRES_NEW)";
        }
        Set<String> fields = auditLoggerFields(t.owner());
        if (t.facts().logs.stream().anyMatch(lc -> lc.level() == dev.logast.model.Level.INFO || onAuditLogger(lc.call(), fields))) {
            return "a log line in " + t.label();
        }
        for (var site : t.facts().calls) {
            JavaType.FullyQualified owner = site.type().getDeclaringType();
            if (MESSAGING.stream().anyMatch(o -> TypeUtils.isAssignableTo(o, owner)) && site.type().getName().matches("send.*|convertAndSend.*")) {
                return "a message sent by " + t.label();
            }
            if (HTTP.stream().anyMatch(o -> TypeUtils.isAssignableTo(o, owner) || owner.getFullyQualifiedName().startsWith(o + "$"))
                    && !site.type().getName().matches("builder|create|mutate.*")) {
                return "an HTTP call in " + t.label();
            }
        }
        if (depth > 0) {
            for (var e : ctx.a.graph.out(t)) {
                if (conditional(e.to())) {
                    continue;   // #282: a listener picked by a SpEL condition may not run for this event: no proof
                }
                if (e.async() != dev.logast.graph.CallGraph.Async.NONE) {
                    return t.label() + " hands it to another thread";
                }
                String inner = e.to().decl().getBody() == null ? null : outsideWrite(e.to(), depth - 1);
                if (inner != null) {
                    return inner;
                }
            }
        }
        return null;
    }

    /**
     * #282: an event listener with a {@code condition} (SpEL, evaluated per event at runtime): logast cannot tell whether
     * it runs for a given event. Sibling listeners on one event interface, each picked by a condition on the event, are a
     * common way to route events (sync, async, after commit).
     */
    private static boolean conditional(MethodInfo m) {
        for (J.Annotation a : m.decl().getLeadingAnnotations()) {
            if ((dev.logast.model.Annotations.is(a, "org.springframework.context.event.EventListener")
                    || dev.logast.model.Annotations.is(a, "org.springframework.transaction.event.TransactionalEventListener"))
                    && dev.logast.model.Annotations.rawAttribute(a, "condition").isPresent()) {
                return true;
            }
        }
        return false;
    }
}

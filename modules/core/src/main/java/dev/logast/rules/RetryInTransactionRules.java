package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.J;

import java.util.*;
import java.util.stream.Stream;

final class RetryInTransactionRules extends ResilienceSupport {
    RetryInTransactionRules(RuleContext ctx) {
        super(ctx);
    }

    // ---- retries inside an outer transaction ----------------------------------------------------

    /**
     * RETRY_IN_TRANSACTION (#90 item 4 follow-up): retry is always applied outside {@code @Transactional}, so "Each
     * retry attempt starts a fresh transaction" (Framework reference, "Resilience Features"). That holds only when the
     * method starts the transaction: called from inside another transaction, with the default propagation it joins that
     * one, and "a rollback-only marker set in the inner transaction scope does affect the outer transaction's chance to
     * actually commit" (Framework reference, "Transaction Propagation", PROPAGATION_REQUIRED). Every attempt then runs
     * in the one transaction the first failure already marked rollback-only, and the caller's commit ends in an
     * UnexpectedRollbackException. Reported for a {@code @Retryable} (Framework 7 or Spring Retry) method whose own
     * {@code @Transactional} joins (not REQUIRES_NEW / NESTED / NOT_SUPPORTED / NEVER), reached through a bean call
     * (another class: the proxy applies) from a transactional method, up to 4 calls out.
     */
    void retryInTransaction() {
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() == null || !retryable(m) || !joinsTransaction(m)
                    || ctx.ignored(m.file(), m.line(), RuleCatalog.RETRY_IN_TRANSACTION)) {
                continue;
            }
            List<String> path = outerTransaction(m);
            if (path == null) {
                continue;
            }
            ctx.order(RuleCatalog.RETRY_IN_TRANSACTION, m, m.line(), "retry-in-tx")
                    .title(m.label() + " is @Retryable and @Transactional, but runs inside the transaction of "
                            + String.join(" → ", path) + ": its attempts join that transaction, so after the first failure "
                            + "they retry in a transaction already marked rollback-only, and the caller's commit fails with "
                            + "UnexpectedRollbackException")
                    .suggestion("Retry the whole transaction: put @Retryable on the method that starts it (retry wraps "
                            + "@Transactional, so each attempt gets a fresh transaction), or give " + m.label()
                            + " @Transactional(propagation = Propagation.REQUIRES_NEW) so each attempt commits or rolls back "
                            + "on its own (it takes a second connection while the caller's is held).")
                    .doneWhen("the method is no longer reached from another transactional method, or its @Transactional "
                            + "uses REQUIRES_NEW, NESTED or NOT_SUPPORTED");
        }
    }

    private boolean retryable(MethodInfo m) {
        return Stream.concat(m.decl().getLeadingAnnotations().stream(), m.owner().decl().getLeadingAnnotations().stream())
                .map(a -> annotationFqn(a, m.file()))
                .anyMatch(f -> (RESILIENCE_PKG + "Retryable").equals(f) || (SPRING_RETRY_PKG + "Retryable").equals(f));
    }

    private static String propagation(J.Annotation a) {
        return (Annotations.is(a, TRANSACTIONAL.getFirst()) ? Annotations.attribute(a, "propagation")
                : Annotations.attribute(a, "value")).map(e -> e.printTrimmed()).orElse("REQUIRED");
    }

    /** @Transactional whose propagation joins a caller's transaction. */
    private static boolean joinsTransaction(MethodInfo m) {
        J.Annotation a = transactional(m);
        String p = a == null ? "" : propagation(a);
        return a != null && Stream.of("REQUIRES_NEW", "NESTED", "NOT_SUPPORTED", "NEVER").noneMatch(p::endsWith);
    }

    /** @Transactional that holds a transaction for what it calls (not SUPPORTS / NOT_SUPPORTED / NEVER). */
    private static boolean holdsTransaction(MethodInfo m) {
        J.Annotation a = transactional(m);
        String p = a == null ? "" : propagation(a);
        return a != null && Stream.of("SUPPORTS", "NOT_SUPPORTED", "NEVER").noneMatch(p::endsWith);
    }

    /**
     * The nearest transactional caller of {@code m} on the same thread, up to 4 calls out, as a path of labels from it
     * to {@code m}; null when there is none. The call into {@code m} must come from another class (a self-call skips
     * the proxy, so neither retry nor transaction apply to it).
     */
    private List<String> outerTransaction(MethodInfo m) {
        Deque<List<MethodInfo>> todo = new ArrayDeque<>(List.of(List.of(m)));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            List<MethodInfo> path = todo.poll();
            MethodInfo callee = path.getFirst();
            if (!seen.add(callee.key()) || path.size() > 5) {
                continue;
            }
            for (var e : ctx.a.graph.in(callee)) {
                MethodInfo caller = e.from();
                if (e.async() != dev.logast.graph.CallGraph.Async.NONE
                        || callee.key().equals(m.key()) && caller.owner().fqn().equals(m.owner().fqn())) {
                    continue;
                }
                List<MethodInfo> next = new ArrayList<>(path);
                next.addFirst(caller);
                if (holdsTransaction(caller)) {
                    return next.stream().map(MethodInfo::label).toList();
                }
                todo.add(next);
            }
        }
        return null;
    }
}

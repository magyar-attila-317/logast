package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class ScheduledLockRules extends ResilienceSupport {
    ScheduledLockRules(RuleContext ctx) {
        super(ctx);
    }

    // ---- scheduled jobs on several instances ----------------------------------------------------

    /** Locks that keep a scheduled run to one instance (ShedLock; others by name). */
    private static final List<String> SCHEDULER_LOCKS = List.of("net.javacrumbs.shedlock.spring.annotation.SchedulerLock",
            "net.javacrumbs.shedlock.core.SchedulerLock");

    private static final java.util.regex.Pattern LOCK_METHOD = java.util.regex.Pattern.compile(
            "runExclusive|executeWithLock|withLock|runLocked|lockAndRun|runWithLock|doInLock|executeLocked");

    /**
     * #298: the job's work goes through the team's own lock ({@code jobLock.runExclusive(TASK, this::runSweep)}, ShedLock's
     * {@code LockingTaskExecutor.executeWithLock(…)}): a call that takes the work as a lambda or method reference, named
     * like a lock call or made on a type whose name says lock; also inside a hand-off lambda.
     */
    static boolean runsThroughALock(MethodInfo m) {
        if (m.decl().getBody() == null) {
            return false;
        }
        boolean[] found = {false};
        new org.openrewrite.java.JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                boolean takesWork = mi.getArguments().stream().anyMatch(a -> a instanceof J.Lambda || a instanceof J.MemberReference);
                String receiver = mi.getSelect() == null || mi.getSelect().getType() == null ? ""
                        : String.valueOf(org.openrewrite.java.tree.TypeUtils.asFullyQualified(mi.getSelect().getType()) == null ? ""
                        : org.openrewrite.java.tree.TypeUtils.asFullyQualified(mi.getSelect().getType()).getClassName());
                if (takesWork && (LOCK_METHOD.matcher(mi.getSimpleName()).matches() || receiver.contains("Lock"))) {
                    found[0] = true;
                }
                return super.visitMethodInvocation(mi, p);
            }
        }.visit(m.decl().getBody(), 0);
        return found[0];
    }

    /**
     * SCHEDULED_WITHOUT_LOCK (report): @Scheduled methods without a lock run on every instance at the same time once the
     * service is scaled out (double processing, duplicate sends). One finding for all of them; policy
     * resilience.singleInstance: true says the service never runs more than once.
     */
    void scheduledWithoutLock() {
        List<MethodInfo> unlocked = ctx.a.entrypoints.stream().filter(ep -> ep.kind() == Entrypoint.Kind.SCHEDULED)
                .map(Entrypoint::method)
                .filter(m -> SCHEDULER_LOCKS.stream().noneMatch(m::hasAnnotation))
                .filter(m -> !runsThroughALock(m))
                .filter(m -> !ctx.ignored(m.file(), m.line(), RuleCatalog.SCHEDULED_WITHOUT_LOCK))
                .sorted(Comparator.comparing((MethodInfo m) -> m.file().relPath()).thenComparingInt(MethodInfo::line)).toList();
        if (unlocked.isEmpty()) {
            return;
        }
        MethodInfo first = unlocked.getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.SCHEDULED_WITHOUT_LOCK, "scheduled-lock").at(first.file().relPath(), first.line())
                .title(unlocked.size() + " @Scheduled job(s) without a lock: with more than one instance each runs on every "
                        + "instance at the same time (" + String.join(", ", unlocked.stream().map(MethodInfo::label).toList()) + ")")
                .suggestion("Add a lock that keeps a run to one instance (ShedLock: @SchedulerLock(name = …) with a LockProvider), "
                        + "or set resilience.singleInstance: true in logast.yaml if the service never runs more than once.")
                .doneWhen("every @Scheduled method has @SchedulerLock, or logast.yaml sets resilience.singleInstance: true");
        unlocked.stream().skip(1).forEach(m -> b.location(m.file().relPath(), m.line(), RuleCatalog.SCHEDULED_WITHOUT_LOCK));
    }
}

package dev.logast.rules;

import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.orders.LogCoverage;
import org.openrewrite.java.tree.JavaType;

import java.util.*;

/**
 * Log coverage: the events that should leave a log line but don't. Each finding adds the line (NEEDS TEXT: logast
 * picks place, level and values, someone writes the sentence), and the counts form the service's log coverage.
 * <ul>
 *   <li>JOB_OUTCOME_MISSING: a job, listener or batch runner without a "started" or an outcome line; the completion
 *       line carries counts (loops it ran, the size or value it returns: {@code return compute();} becomes
 *       {@code var result = compute(); log..; return result;});</li>
 *   <li>SKIP_UNLOGGED: an early {@code return} in a job (or what it calls directly) that says nothing: why did nothing
 *       happen?</li>
 *   <li>STATE_CHANGE_UNLOGGED: a repository save/delete in a method that logs nothing;</li>
 *   <li>BATCH_SUMMARY_MISSING: a loop doing work on a job path with no summary line after it.</li>
 * </ul>
 * HTTP requests are left out of the job rules: access logs and http.server.requests cover them.
 */
final class CoverageRules extends CoverageSupport {
    CoverageRules(RuleContext ctx) {
        super(ctx, new LinkedHashMap<>());
    }

    /** Each rule is a class of its own; they share the coverage counts. */
    LogCoverage run() {
        JobOutcomeRules outcomes = new JobOutcomeRules(ctx, parts);
        SkipRules skips = new SkipRules(ctx, parts);
        StateChangeRules stateChanges = new StateChangeRules(ctx, parts);
        BatchSummaryRules loops = new BatchSummaryRules(ctx, parts);
        Set<String> runMethods = new HashSet<>();      // scheduled / batch runs (INFO for their skips)
        Set<String> jobMethods = new HashSet<>();      // entrypoint methods of jobs/listeners
        Set<String> nearJob = new HashSet<>();         // ... and what they call directly
        Set<String> jobPaths = new HashSet<>();        // everything reachable from a job
        Set<String> anyPath = new HashSet<>();
        for (Entrypoint ep : ctx.a.entrypoints) {
            anyPath.addAll(ctx.a.paths.reachableFrom(ep));
            if (ep.kind().is(Entrypoint.Trait.JOB) && !ep.method().owner().fqn().startsWith(ctx.a.supportPackage + ".")) {
                jobMethods.add(ep.method().key());
                if (ep.kind().is(Entrypoint.Trait.RUN) && !ctx.lifecycle().frequentRun(ep)) {   // #272: a sweep's skips at DEBUG
                    runMethods.add(ep.method().key());
                }
                nearJob.add(ep.method().key());
                ctx.a.graph.out(ep.method()).forEach(e -> nearJob.add(e.to().key()));
                jobPaths.addAll(ctx.a.paths.reachableFrom(ep));
            }
        }
        for (Entrypoint ep : ctx.a.entrypoints) {
            if (jobMethods.contains(ep.method().key()) && ep.method().decl().getBody() != null) {
                outcomes.jobOutcome(ep);
            } else if (ep.kind() == Entrypoint.Kind.HTTP) {
                count("http", logsAtInfo(ctx.a.paths.reachableFrom(ep)));
            }
        }
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() == null) {
                continue;
            }
            boolean command = m.type().getReturnType() == JavaType.Primitive.Void;
            if (nearJob.contains(m.key()) && command) {
                skips.skips(m, runMethods.contains(m.key()));   // a value-returning method's early return is logic, not a skip
            }
            if (anyPath.contains(m.key())) {
                stateChanges.stateChange(m);
            }
            if (jobPaths.contains(m.key()) && !jobMethods.contains(m.key()) && (command || countResult(m))) {
                loops.loops(m);
            }
        }
        return new LogCoverage(parts);
    }
}

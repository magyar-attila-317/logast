package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.orders.Edit;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;

import java.util.*;
import java.util.stream.Stream;
final class JobOutcomeRules extends CoverageSupport {
    JobOutcomeRules(RuleContext ctx, Map<String, int[]> parts) {
        super(ctx, parts);
    }

    // ---- JOB_OUTCOME_MISSING --------------------------------------------------------------------

    void jobOutcome(Entrypoint ep) {
        MethodInfo m = ep.method();
        // who owns which line is decided in one place (LifecyclePlan); this rule adds what the plan says is missing
        LifecyclePlan.Flow flow = ctx.lifecycle().flow(ep);
        boolean run = flow.kind() == LifecyclePlan.Kind.RUN;
        count("jobs", (!run || flow.started()) && flow.outcome());
        boolean addStart = flow.missing().contains("started");
        boolean addOutcome = flow.missing().contains("completed");
        if (!addStart && !addOutcome || !ctx.enabled(RuleCatalog.JOB_OUTCOME_MISSING) || ctx.ignored(m.file(), m.line(), RuleCatalog.JOB_OUTCOME_MISSING)) {
            return;
        }
        SourceFileInfo f = m.file();
        String text = f.text();
        J.Block block = innermost(m.decl().getBody());
        int[] inner = JavaEdits.blockInner(text, block);
        JavaEdits.LoggerPlan logger = ctx.logger(m);
        if (inner == null || logger.name() == null || block.getStatements().isEmpty()) {
            return;
        }
        String indent = Text.indentAt(text, Pos.start(block.getStatements().getFirst()));
        OrderBuilder b = ctx.order(RuleCatalog.JOB_OUTCOME_MISSING, m, m.line(), "outcome")
                .title(title(ep, addStart, addOutcome, run))
                .context(ctx.context(m, inner[0], Text.oneLine(ep.label(), 160), "MSG"));
        b.edits(logger.edits());
        // generated wording from the job's name, applied right away and marked for rewording (MESSAGE_SUGGESTED)
        String subject = jobSubject(m);
        // #312: after the leading guards (if (!active) return;): a run that returns there did not start
        int guards = LifecyclePlan.guards(block.getStatements());
        int startAt = guards == 0 || guards >= block.getStatements().size() ? inner[0]
                : Text.lineStart(text, Pos.start(block.getStatements().get(guards)));
        // #334: a job that runs more often than hourly logs its lifecycle at DEBUG
        boolean debug = ctx.lifecycle().debugRun(ep);
        String doneLevel = debug ? "debug" : "info";
        Edit startEdit = addStart ? Edit.insert(f.relPath(), startAt, indent + logger.name() + "."
                + (debug ? "debug" : ctx.policy.logging().entryLevel()) + "(" + Text.javaString(phrase("started", subject)) + "); " + DbRules.WORDING_MARKER + "\n")
                : null;
        if (addOutcome) {
            Statement last = block.getStatements().getLast();
            List<String[]> values = loopCounts(b, m, block);
            String completeLine = "{{MSG}}";
            if (last instanceof J.Return ret && ret.getExpression() != null) {
                insertBeforeReturn(b, m, ret, values, logger.name(), doneLevel, completeLine);
            } else if (!(last instanceof J.Throw)) {
                b.edit(Edit.insert(f.relPath(), inner[1], indent + logLine(logger.name(), doneLevel, completeLine, values) + "\n"));
            } else {
                ctx.drop(b);
                return;
            }
            // the keys of the values become the [k={}] suffix; the line is marked for rewording
            String done = phrase("completed", subject) + MessageTemplate.suffix(values.stream().map(v -> v[0]).toList());
            b.rewriteEdits("\"{{MSG}}\"", Text.javaString(done)).rewriteEdits("{{ARGS}});", "); " + DbRules.WORDING_MARKER);
            afterCommit(b, m, logger.name() + "." + doneLevel + "(" + Text.javaString(done));
        }
        if (startEdit != null) {
            b.edit(startEdit);   // added last: at the same offset as an extracted variable it then lands first
        }
    }

    private static String title(Entrypoint ep, boolean addStart, boolean addOutcome, boolean run) {
        return ep.label() + " has no " + (addStart && addOutcome ? "'started' and no outcome log: " : addStart ? "'started' log: "
                : "outcome log: ")
                + (run ? "a run that did nothing looks the same as a run that never happened"
                : "nothing shows that the message was handled, or what it changed");
    }

    /** What the completion line counts: the size of each collection the job's body loops over ({key, expression}). */
    private List<String[]> loopCounts(OrderBuilder b, MethodInfo m, J.Block block) {
        List<String[]> values = new ArrayList<>();
        for (Statement s : block.getStatements()) {
            if (s instanceof J.ForEachLoop loop && countable(loop.getControl().getIterable())) {
                String counted = counted(b, m, loop);
                values.add(new String[]{key(countKeyFor(loop.getControl().getIterable(), counted)), counted + ".size()"});
            }
        }
        return values;
    }

    /**
     * #248: in a transaction the run's result is only true once it commits: the completion line {@code call} is logged
     * then (dropped on rollback), when the support classes have AfterCommit.
     */
    private void afterCommit(OrderBuilder b, MethodInfo m, String call) {
        SourceFileInfo f = m.file();
        if (transactional(m) && ctx.a.project.probe().hasClass("org.springframework.transaction.support.TransactionSynchronizationManager")
                && ctx.supportHas("AfterCommit") && ctx.supportNameFree("AfterCommit", f)) {
            b.rewriteEdits(call, "AfterCommit.log(() -> " + call).rewriteEdits("); " + DbRules.WORDING_MARKER, ")); " + DbRules.WORDING_MARKER);
            b.edits(JavaEdits.imports(f, ctx.support("AfterCommit")));
            ctx.dependOnStarter(b);
        }
    }

    private static boolean transactional(MethodInfo m) {
        return Stream.of(m.decl().getLeadingAnnotations(), m.owner().decl().getLeadingAnnotations())
                .flatMap(List::stream).anyMatch(an -> Annotations.is(an, "org.springframework.transaction.annotation.Transactional")
                        || Annotations.is(an, "jakarta.transaction.Transactional"));
    }

    // ---- helpers --------------------------------------------------------------------------------

    /**
     * "PledgeCleanupJob" → "Pledge cleanup"; a bare "Job"/"Task" class → its method name. #307: an acronym keeps its
     * capitals ("NTAKReportingJob" → "NTAK reporting"); a listener of an event that names what happened
     * ("SeatingOpenedListener") → "Seating opened event handling"; a class with several such entrypoints names the
     * method too, so two jobs of one class do not log the same line.
     */
    String jobSubject(MethodInfo m) {
        String raw = m.owner().simpleName();
        String cls = raw.replaceAll("(Job|Task|Scheduler|Runner|Listener|Handler|Executor|Worker|Service)$", "");
        String base = Wording.phrase(cls.isBlank() ? m.name() : cls);
        // a startup check in a listener class (@EventListener(ApplicationReadyEvent.class)) handles no event of its own
        boolean oneShot = ctx.a.entrypoints.stream().anyMatch(e -> e.method().key().equals(m.key())
                && dev.logast.graph.EntrypointFinder.oneShot(e));
        if (!oneShot && raw.matches(".*(Listener|Handler)$") && (base.endsWith("ed") || base.endsWith(" event"))) {
            base = (base.endsWith(" event") ? base : base + " event") + " handling";
        }
        // annotated entrypoints of this class (not executor tasks): #312, a 300 s sweep next to a 60 s poller is not the poller
        long siblings = ctx.a.entrypoints.stream().filter(e -> e.method().owner().fqn().equals(m.owner().fqn())
                && !e.method().decl().getLeadingAnnotations().isEmpty()).count();
        if (siblings > 1 && !cls.isBlank()) {
            base = base + " (" + Wording.phrase(m.name().replaceFirst("^(on|handle)(?=[A-Z])", "")) + ")";
        }
        return Wording.capital(base);
    }

    private String phrase(String event, String subject) {
        String canonical = ctx.phrasing.canonicalOf(event);
        return canonical == null ? subject + " " + event : canonical.replace("{subject}", subject);
    }
}

package dev.logast.rules;

import dev.logast.Analysis;
import dev.logast.orders.Edit;
import dev.logast.orders.ScanResult;
import dev.logast.orders.WorkOrder;
import dev.logast.parse.Hashing;
import dev.logast.policy.Policy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static dev.logast.catalog.RuleCatalog.*;

public final class Rules {

    /** A selected pack's fixes use the core support set (more than the single classes of SUPPORT_SINGLE_CLASS). */
    static boolean coreSupportSelected(Policy policy) {
        return SUPPORT_USERS.stream().filter(r -> !SUPPORT_SINGLE_CLASS.containsKey(r))
                .anyMatch(r -> packsOf(r).stream().anyMatch(policy::packSelected));
    }

    /** Enabled in the policy and one of its packs is selected. */
    public static boolean enabled(Policy policy, String rule) {
        return policy.ruleEnabled(rule) && packsOf(rule).stream().anyMatch(policy::packSelected);
    }

    /**
     * A scope of {@code op}'s key in {@code m} sets provably the value the caller already scoped, so MDC_NESTED_KEY
     * unwraps it; a derived value is only reported (#79).
     */
    public static boolean nestedScopeRepeatsCallerValue(dev.logast.Analysis a, dev.logast.model.MethodInfo m, dev.logast.model.MdcOp op) {
        return op.key() != null && MdcRules.valueOf(op) != null && MdcRules.repeatsCallerValue(a, m, op.key(), MdcRules.valueOf(op));
    }

    private Rules() {
    }

    public static String severityOf(Policy policy, String rule) {
        return severity(policy, rule);
    }

    static String severity(Policy policy, String rule) {
        return policy.severity(rule, defaultSeverity(rule));
    }

    /** METRIC_OUTCOME_UNMEASURED: outcomes the logs report and no metric counts; a person or LLM picks the ones to count. */
    private static void outcomeGaps(RuleContext ctx) {
        Map<String, Integer> seen = new HashMap<>();
        List<OrderBuilder> builders = new ArrayList<>();
        List<MetricsMap.Gap> gaps = MetricsMap.of(ctx.a, ctx.entry.observedAnnotationsActive()).gaps();
        List<dev.logast.apply.MetricsFile.Spot> spots = new ArrayList<>();
        for (MetricsMap.Gap g : gaps) {
            MetricsMap.Unmeasured u = g.outcome();
            // not the message text: a reworded line (messages.yaml, a key moved to MDC) keeps its id and its decision
            String anchor = u.file() + "|" + u.method() + "|" + u.event();
            int n = seen.merge(anchor, 1, Integer::sum);   // the same event twice in one method: number the repeats
            OrderBuilder b = ctx.order(METRIC_OUTCOME_UNMEASURED, n == 1 ? anchor : anchor + "|" + n).at(u.file(), u.line())
                    .title("\"" + u.message() + "\" is logged but not counted (outcome=" + u.event() + ", frequency " + u.frequency() + ")")
                    .data("name", g.name()).data("outcome", u.event()).data("event", u.event())
                    .data("message", u.level().toUpperCase(java.util.Locale.ROOT) + " \"" + u.message() + "\"")
                    .data("frequency", u.frequency()).data("paths", u.paths()).data("tagAvailable", g.tagAvailable())
                    .doneWhen("a metric counts this outcome, or its decision in " + dev.logast.apply.MetricsFile.PATH
                            + " is applied (logast apply .)");
            if (!ctx.policy.metrics().amounts().equals("off") && !g.amounts().isEmpty()) {
                b.data("amounts", List.copyOf(g.amounts().keySet()));   // numbers the line logs: metrics.yaml offers them
            }
            b.method = u.method();
            builders.add(b);
            spots.add(new dev.logast.apply.MetricsFile.Spot(b.id(), u.file(), b.method == null ? "" : b.method, u.event()));
        }
        var decisions = dev.logast.apply.MetricsFile.match(dev.logast.apply.MetricsFile.read(ctx.a.project.root()), spots);
        Map<String, String> amountMeters = new HashMap<>();   // name.amount → total | per-run: one meter type per name
        for (int i = 0; i < gaps.size(); i++) {
            MetricsMap.Gap g = gaps.get(i);
            MetricsMap.Unmeasured u = g.outcome();
            OrderBuilder b = builders.get(i);
            String advice = "Decide in " + dev.logast.apply.MetricsFile.PATH + ": count: counter (Outcomes.count(\"" + g.name()
                    + "\", \"" + u.event() + "\"))" + (g.tagAvailable() ? ", tag (Outcomes.tag(\"" + u.event() + "\") on the running timer)" : "")
                    + " or skip; then logast apply . Count it only if a dashboard or alert needs it.";
            dev.logast.apply.MetricsFile.Decision d = decisions.get(b.id());
            String marker = null;
            String category = d == null ? defaultCategory(ctx, g) : null;
            if (category != null) {
                // counted by default (metrics.defaults), best effort: marked for review, with how sure the name is
                d = new dev.logast.apply.MetricsFile.Decision("counter", "", "", u.file(), u.method(), u.event(),
                        category.equals("db-writes") && !ctx.policy.metrics().amounts().equals("off") ? "rows" : "", "");
                // #273: no review comment in the code: the review list is .logast/reports/metrics-review.txt
                b.data("review", g.name() + "{" + (g.kind().isEmpty() ? "" : "kind=" + g.kind() + ", ") + "outcome=" + u.event()
                        + "}, confidence: " + confidence(ctx, g));
            }
            String why = decide(ctx, b, g, d, amountMeters, marker);
            if (why != null && category == null && d != null) {
                b.data("problem", why);   // shown next to the decision in metrics.yaml
            }
            if (category != null && why == null) {
                b.data("auto", true);   // decided by default: not an entry to decide in metrics.yaml
            } else if (category != null) {
                b.clearEdits();   // could not be written by default: it waits in metrics.yaml like any other
            }
            b.suggestion(why != null ? why + " " + advice : advice);
        }
    }

    /** Turns a metrics.yaml decision into edits; returns a problem to report, or null. */
    /** Calls that run a lambda they get only in one case: a log line in it is not logged on every run. */
    private static final Set<String> CONDITIONAL_CALLBACKS = Set.of("ifPresent", "ifPresentOrElse", "orElseGet", "orElseThrow",
            "or", "computeIfAbsent", "computeIfPresent", "removeIf", "filter", "takeWhile", "dropWhile", "anyMatch", "allMatch",
            "noneMatch", "exceptionally", "exceptionallyCompose", "onErrorResume", "onErrorReturn",
            "onErrorMap", "onErrorContinue", "doOnError", "doOnCancel", "doOnDiscard", "switchIfEmpty", "defaultIfEmpty", "recover",
            "fallback", "onFailure", "onTimeout");

    /**
     * The log call sits in a lambda inside {@code stmt}, under an if / switch / ternary / catch within that lambda, or in
     * a lambda that only runs in one case ({@link #CONDITIONAL_CALLBACKS}).
     */
    static boolean conditionalInLambda(org.openrewrite.java.tree.J stmt, org.openrewrite.java.tree.J.MethodInvocation call) {
        boolean[] found = {false};
        new org.openrewrite.java.JavaIsoVisitor<Integer>() {
            int lambdas;
            int conditions;

            @Override
            public org.openrewrite.java.tree.J.Lambda visitLambda(org.openrewrite.java.tree.J.Lambda l, Integer p) {
                lambdas++;
                int outer = conditions;
                // #337: a lambda that only runs in one case (ifPresentOrElse's else, orElseGet, doOnError) is a condition itself
                org.openrewrite.java.tree.J.MethodInvocation passedTo = getCursor().getParentTreeCursor().getValue()
                        instanceof org.openrewrite.java.tree.J.MethodInvocation mi ? mi : null;
                conditions = passedTo != null && CONDITIONAL_CALLBACKS.contains(passedTo.getSimpleName()) ? 1 : 0;
                try {
                    return super.visitLambda(l, p);
                } finally {
                    conditions = outer;
                    lambdas--;
                }
            }

            @Override
            public org.openrewrite.java.tree.J.If visitIf(org.openrewrite.java.tree.J.If i, Integer p) {
                conditions++;
                try {
                    return super.visitIf(i, p);
                } finally {
                    conditions--;
                }
            }

            @Override
            public org.openrewrite.java.tree.J.Ternary visitTernary(org.openrewrite.java.tree.J.Ternary t, Integer p) {
                conditions++;
                try {
                    return super.visitTernary(t, p);
                } finally {
                    conditions--;
                }
            }

            @Override
            public org.openrewrite.java.tree.J.Case visitCase(org.openrewrite.java.tree.J.Case c, Integer p) {
                conditions++;
                try {
                    return super.visitCase(c, p);
                } finally {
                    conditions--;
                }
            }

            @Override
            public org.openrewrite.java.tree.J.Try.Catch visitCatch(org.openrewrite.java.tree.J.Try.Catch c, Integer p) {
                conditions++;
                try {
                    return super.visitCatch(c, p);
                } finally {
                    conditions--;
                }
            }

            @Override
            public org.openrewrite.java.tree.J.MethodInvocation visitMethodInvocation(org.openrewrite.java.tree.J.MethodInvocation mi, Integer p) {
                if (mi == call || mi.getId().equals(call.getId())) {
                    found[0] = lambdas > 0 && conditions > 0;
                }
                return super.visitMethodInvocation(mi, p);
            }
        }.visit(stmt, 0);
        return found[0];
    }

    /** The metrics.defaults category a logged outcome falls into, or null. */
    private static String defaultCategory(RuleContext ctx, MetricsMap.Gap g) {
        List<String> on = ctx.policy.metrics().defaults();
        String event = g.outcome().event();
        if (on.contains("db-writes") && g.amounts().containsKey("rows") && Set.of("inserted", "updated", "deleted", "saved").contains(event)) {
            return "db-writes";
        }
        if (on.contains("failures") && event.equals("failed")) {
            return "failures";
        }
        if (on.contains("skips") && event.equals("skipped")) {
            return "skips";
        }
        if (on.contains("jobs") && Set.of("completed", "failed", "skipped").contains(event) && jobFlow(ctx).contains(g.method().key())) {
            return "jobs";
        }
        return null;
    }

    /**
     * Methods that are a job's or listener's own flow: the entrypoint and what it calls up to
     * {@link EntrypointRules#OWN_FLOW_DEPTH} levels down (an executor's abstract step lands in each job's doExecute).
     */
    private static Set<String> jobFlow(RuleContext ctx) {
        if (ctx.jobFlow == null) {
            Set<String> out = new HashSet<>();
            Deque<Map.Entry<dev.logast.model.MethodInfo, Integer>> todo = new ArrayDeque<>();
            // #272: a one-shot that starts no work completes once per boot: nothing a counter would show
            ctx.a.entrypoints.stream().filter(ep -> ep.kind().is(dev.logast.model.Entrypoint.Trait.ONE_OUTCOME)
                    && !ctx.idleOneShot(ep)).forEach(ep -> todo.add(Map.entry(ep.method(), 0)));
            while (!todo.isEmpty()) {
                var cur = todo.poll();
                if (!out.add(cur.getKey().key()) || cur.getValue() >= EntrypointRules.OWN_FLOW_DEPTH) {
                    continue;
                }
                ctx.a.graph.out(cur.getKey()).forEach(e -> todo.add(Map.entry(e.to(), cur.getValue() + 1)));
            }
            ctx.jobFlow = out;
        }
        return ctx.jobFlow;
    }


    /**
     * How sure the metric name is: high when every word of it is a vocabulary term, low when the log line's wording was
     * generated by logast (the name then comes from class or method names), medium otherwise.
     */
    private static String confidence(RuleContext ctx, MetricsMap.Gap g) {
        String line = g.method().file().lineText(dev.logast.parse.Pos.line(g.log().call()));
        if (line != null && line.contains(DbRules.WORDING_MARKER)) {
            return "low";
        }
        Set<String> terms = new HashSet<>();
        ctx.policy.terms().forEach(t -> terms.add(t.toLowerCase(java.util.Locale.ROOT)));
        boolean known = Arrays.stream(g.name().split("\\.")).allMatch(w -> terms.contains(w)
                || w.endsWith("s") && terms.contains(w.substring(0, w.length() - 1)));
        return known ? "high" : "medium";
    }

    private static String decide(RuleContext ctx, OrderBuilder b, MetricsMap.Gap g, dev.logast.apply.MetricsFile.Decision d,
                                 Map<String, String> amountMeters, String marker) {
        if (d == null) {
            return null;
        }
        dev.logast.parse.SourceFileInfo f = g.method().file();
        org.openrewrite.java.tree.J stmt = StateChangeRules.enclosingStatement(g.method(), g.log().call());
        if (stmt == null) {
            return "Cannot place a line next to this log call automatically (not a plain statement).";
        }
        if (g.log().offThread()) {
            // the lambda runs later, on another thread: a line after the statement counts the hand-off, not the outcome
            return "The log line runs in a lambda on another thread, later: a counting line after the statement would count "
                    + "when the work is handed off, not when it happens; count it inside the lambda, or mark it skip.";
        }
        if (conditionalInLambda(stmt, g.log().call())) {
            // a line after the statement would count every run, not the failures the lambda logs (whenComplete, doOnError)
            return "The log line runs inside a lambda, only under a condition: a counting line after the statement would "
                    + "count every run; count it inside the lambda, next to the log line, or mark it skip.";
        }
        if (stmt instanceof org.openrewrite.java.tree.J.Return || stmt instanceof org.openrewrite.java.tree.J.Throw) {
            // a line after it would never run (the log call sits in a lambda of the returned pipeline, e.g. doOnError)
            return "The log line is part of a return/throw statement: a counting line after it would never run; count it "
                    + "where it happens (inside the lambda) or mark it skip.";
        }
        String text = f.text();
        int[] lines = JavaEdits.statementLines(text, stmt);
        String indent = Text.indentAt(text, dev.logast.parse.Pos.start(stmt));
        // a family's shared name only with the kind tag (an older support library: the call site's own name)
        String name = !d.name().isBlank() ? d.name() : !g.kind().isEmpty() && !ctx.supportHasKinds()
                ? MetricsMap.familyMember(g) : g.name();
        String outcome = d.outcome().isBlank() ? g.outcome().event() : d.outcome();
        switch (d.count()) {
            case "skip" -> {
                int eol = lines[1] - 1;   // before the newline that ends the statement
                b.edit(dev.logast.orders.Edit.insert(f.relPath(), eol, " // logast:ignore " + METRIC_OUTCOME_UNMEASURED));
                return null;
            }
            case "counter", "tag" -> {
                if (!name.matches("[a-z][a-z0-9_]*(\\.[a-z0-9_]+)*") || !outcome.matches("[a-z][a-z0-9_.-]*")) {
                    return "metrics.yaml: name and outcome must be lower case words joined by dots (got \"" + name + "\", \"" + outcome + "\").";
                }
                if (d.count().equals("tag") && !g.tagAvailable()) {
                    return "metrics.yaml: \"tag\" needs an observation running here and none is known; use \"counter\".";
                }
                if (!ctx.supportHas("Outcomes") || !ctx.a.project.probe().hasClass("io.micrometer.core.instrument.Metrics")) {
                    return "Needs Micrometer and a logging-support version with Outcomes.";
                }
                String call = d.count().equals("tag") ? "Outcomes.tag(\"" + outcome + "\");" : "Outcomes.count(\"" + name + "\", \"" + outcome + "\");";
                // #273: one of a family of call sites (same shape, same package): the shared metric, told apart by kind
                if (d.count().equals("counter") && d.name().isBlank() && d.amount().isBlank() && !g.kind().isEmpty() && ctx.supportHasKinds()) {
                    call = "Outcomes.countKind(\"" + name + "\", \"" + g.kind() + "\", \"" + outcome + "\");";
                }
                if (!d.amount().isBlank()) {
                    String problem = amountProblem(ctx, g, d);
                    if (problem != null) {
                        return problem;
                    }
                    String as = d.as().isBlank() ? ctx.policy.metrics().amounts() : d.as();
                    String meter = meterWord(d.amount());
                    String other = amountMeters.putIfAbsent(name + "." + meter, as);
                    if (other != null && !other.equals(as)) {
                        return "metrics.yaml: " + name + "." + meter + " is a " + other + " elsewhere; one meter name takes one \"as\".";
                    }
                    call = "Outcomes." + (as.equals("per-run") ? "record" : "count") + "(\"" + name + "\", \"" + outcome + "\", \""
                            + meter + "\", " + g.amounts().get(d.amount()).printTrimmed() + ");";
                }
                b.edit(dev.logast.orders.Edit.insert(f.relPath(), lines[1], indent + call + (marker == null ? "" : " " + marker) + "\n"));
                b.edits(JavaEdits.imports(f, ctx.support("Outcomes")));
                ctx.dependOnStarter(b);
                return null;
            }
            default -> {
                return "metrics.yaml: \"count\" must be counter, tag or skip (got \"" + d.count() + "\").";
            }
        }
    }

    /**
     * Why a metrics.yaml "amount" cannot be written, or null. The logged value is evaluated a second time in the
     * counting line, so it must be one without side effects: a variable, a field, or a size/length/getter/record
     * accessor called on one.
     */
    private static String amountProblem(RuleContext ctx, MetricsMap.Gap g, dev.logast.apply.MetricsFile.Decision d) {
        if (ctx.policy.metrics().amounts().equals("off")) {
            return "metrics.yaml: \"amount\" is set, but metrics.amounts is off in logast.yaml.";
        }
        if (!d.count().equals("counter")) {
            return "metrics.yaml: \"amount\" needs count: counter (a tag carries no number).";
        }
        if (!d.as().isBlank() && !d.as().equals("total") && !d.as().equals("per-run")) {
            return "metrics.yaml: \"as\" must be total or per-run (got \"" + d.as() + "\").";
        }
        org.openrewrite.java.tree.Expression e = g.amounts().get(d.amount());
        if (e == null) {
            return "metrics.yaml: the line logs no number named \"" + d.amount() + "\" (it logs: "
                    + (g.amounts().isEmpty() ? "none" : String.join(", ", g.amounts().keySet())) + ").";
        }
        if (!sideEffectFree(e)) {
            return "metrics.yaml: the logged value " + e.printTrimmed() + " would be evaluated twice; put it in a variable first.";
        }
        return null;
    }

    private static boolean sideEffectFree(org.openrewrite.java.tree.Expression e) {
        if (e instanceof org.openrewrite.java.tree.J.Identifier) {
            return true;
        }
        if (e instanceof org.openrewrite.java.tree.J.FieldAccess fa) {
            return sideEffectFree(fa.getTarget());
        }
        if (e instanceof org.openrewrite.java.tree.J.MethodInvocation mi && mi.getArguments().stream()
                .allMatch(a -> a instanceof org.openrewrite.java.tree.J.Empty) && mi.getSelect() != null && sideEffectFree(mi.getSelect())) {
            String n = mi.getSimpleName();
            org.openrewrite.java.tree.JavaType.Method mt = mi.getMethodType();
            boolean accessor = mt != null && mt.getDeclaringType().getKind() == org.openrewrite.java.tree.JavaType.FullyQualified.Kind.Record;
            return n.equals("size") || n.equals("length") || n.matches("get[A-Z]\\w*") || accessor;
        }
        return false;
    }

    /** The meter-name word for a logged key: rows → rows, totalRows → total.rows. */
    static String meterWord(String key) {
        return key.replaceAll("([a-z0-9])([A-Z])", "$1.$2").replace('_', '.').toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * What one rule run produced: its findings, and the plans behind them that reports and `logast explain` print (the
     * lifecycle plan, the MDC decisions). Returned, not kept: scans run in parallel in a fleet refresh (#226).
     */
    public record Run(ScanResult result, LifecyclePlan lifecycle, List<RepeatedValueRules.Decision> mdcDecisions) {
    }

    public static ScanResult scan(Analysis a) {
        return run(a).result();
    }

    public static Run run(Analysis a) {
        RuleContext ctx = new RuleContext(a);
        new SetupRules(ctx).run();
        new TracingRules(ctx).run();
        new ReactiveRules(ctx).run();
        new EntrypointRules(ctx).run();
        ctx.entry.freeze();   // the entry phase ends: what it planned is read by every later rule, written by none
        ctx.freezePlan();
        new RepeatedValueRules(ctx).run();
        ctx.mdc.freeze();     // the MDC phase ends
        ctx.freezePlan();
        new ExceptionRules(ctx).run();
        new LogCallRules(ctx).run();
        new LogArgumentRules(ctx).run();
        new MessageRules(ctx).run();
        new LogOutputRules(ctx).run();
        dev.logast.orders.LogCoverage measured = new CoverageRules(ctx).run();
        // the logging pack's measure: a run without it does not report it (#88)
        dev.logast.orders.LogCoverage coverage = ctx.policy.packSelected("logging") ? measured : null;
        new DbRules(ctx).run();
        new FamilyRules(ctx).run();
        new RowLoopRules(ctx).run();
        new MdcRules(ctx).run();
        new AsyncRules(ctx).run();
        new AreaRules(ctx).run();
        new MetricRules(ctx).run();
        new EventMetricRules(ctx).run();
        new CatalogRules(ctx).run();
        MetricRules.tagKeyMismatch(ctx);
        if (ctx.enabled(METRIC_OUTCOME_UNMEASURED)) {
            outcomeGaps(ctx);
        }
        new ResilienceRules(ctx).run();
        new ErrorRules(ctx).run();
        new AsyncErrorRules(ctx).run();
        new CauseRules(ctx).run();
        new CatchAllDefaultRules(ctx).run();
        new AuditRules(ctx).run();
        new VolumeRules(ctx).run();
        new KeyConflictRules(ctx).run();
        new LogIdRules(ctx).run();

        numberOrdinals(ctx.orders);
        Set<String> ids = new HashSet<>();
        List<WorkOrder> orders = new ArrayList<>();
        Map<String, String> subjects = new HashMap<>();
        for (OrderBuilder b : ctx.orders) {
            WorkOrder o = b.build();
            String base = b.anchor;
            for (int n = 2; !ids.add(o.id()); n++) {
                // two findings with one anchor (a rule's oversight) or a hash collision: never lose or crash on one;
                // the suffix follows the scan order, which is deterministic
                System.err.println("logast: internal warning: duplicate order id " + o.id() + " (anchor " + base + ")");
                b.anchor = base + "|dup" + n;
                o = b.build();
            }
            orders.add(o);
            if (b.subject != null) {
                subjects.put(o.id(), b.subject);
            }
        }
        orders.removeIf(o -> !enabled(a.policy, o.rule()));
        orders = relate(orders, subjects);
        orders.sort(Comparator.comparingInt((WorkOrder o) -> -rank(o.severity()))
                .thenComparing(WorkOrder::file).thenComparingInt(WorkOrder::line).thenComparing(WorkOrder::id));

        Map<String, String> fingerprints = new TreeMap<>();
        for (WorkOrder o : orders) {
            for (Edit e : o.edits()) {
                fingerprints.computeIfAbsent(e.file(), file -> fingerprint(a.project.root().resolve(file)));
            }
        }
        return new Run(new ScanResult(1, a.project.root().toString(), a.stats(), fingerprints, orders, coverage),
                ctx.lifecycle(), ctx.mdcDecisions);
    }

    /** Links orders about the same code construct (one catch, one call) to each other, by id (#57). */
    static List<WorkOrder> relate(List<WorkOrder> orders, Map<String, String> subjects) {
        Map<String, List<String>> bySubject = new HashMap<>();
        for (WorkOrder o : orders) {
            String s = subjects.get(o.id());
            if (s != null) {
                bySubject.computeIfAbsent(s, k -> new ArrayList<>()).add(o.id());
            }
        }
        List<WorkOrder> out = new ArrayList<>(orders.size());
        for (WorkOrder o : orders) {
            List<String> same = bySubject.getOrDefault(subjects.get(o.id()), List.of());
            out.add(same.size() < 2 ? o : o.withRelated(same.stream().filter(id -> !id.equals(o.id())).toList()));
        }
        return out;
    }

    static String fingerprint(Path p) {
        try {
            return Files.exists(p) ? Hashing.sha256(dev.logast.parse.SourceText.read(p)) : "absent";
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Numbers orderNth orders within their group in source order: line, then the order they were found in. */
    static void numberOrdinals(List<OrderBuilder> builders) {
        Map<String, List<OrderBuilder>> groups = new LinkedHashMap<>();
        for (OrderBuilder b : builders) {
            if (b.ordinalGroup != null) {
                groups.computeIfAbsent(b.ordinalGroup, k -> new ArrayList<>()).add(b);
            }
        }
        for (List<OrderBuilder> g : groups.values()) {
            List<OrderBuilder> sorted = new ArrayList<>(g);
            sorted.sort(Comparator.comparingInt(b -> b.ordinalLine));   // stable: same line keeps the finding order
            for (int i = 0; i < sorted.size(); i++) {
                OrderBuilder b = sorted.get(i);
                b.anchor = b.anchor.substring(0, b.anchor.length() - 1) + (i + 1);
            }
        }
    }
}

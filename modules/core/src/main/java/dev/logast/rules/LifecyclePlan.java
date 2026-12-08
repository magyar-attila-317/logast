package dev.logast.rules;

import dev.logast.graph.CallGraph;
import dev.logast.model.Entrypoint;
import dev.logast.model.Level;
import dev.logast.model.LogCall;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.tree.J;

import java.util.*;

/**
 * Which lifecycle lines every flow has and who owns them, decided in one place (docs/pipeline-plan.md, "Ownership").
 * The rules that add start/outcome lines read it instead of each deciding on their own; `logast lifecycle` prints it.
 * <ul>
 *   <li>a run (@Scheduled, batch): started and completed in its own method;</li>
 *   <li>a message or event: one outcome; an observation wrapper's runtime line (completed/failed with duration) is it;</li>
 *   <li>an HTTP endpoint: access logs and http.server.requests are its outcome; a change-making endpoint whose own flow
 *       logs nothing gets a started line (ENTRYPOINT_SILENT);</li>
 *   <li>implementations of one abstract/interface method log the same lifecycle, each in its own body.</li>
 * </ul>
 * Lines count by role (first / last INFO statement) or by wording ("X started", "X completed").
 */
public final class LifecyclePlan {
    public enum Kind { RUN, MESSAGE, HTTP }

    /**
     * @param startOwner   who writes the started line: "the method", "ENTRYPOINT_SILENT", or "not needed"
     * @param outcomeOwner who writes the outcome: "the method", "observation wrapper (runtime line)", "access log (HTTP)"
     * @param missing      lines a rule will add: "started", "completed"
     */
    public record Flow(String label, String method, String location, Kind kind, boolean started, boolean outcome,
                       String startOwner, String outcomeOwner, List<String> missing) {
    }

    /** Implementations of one abstract method and the lifecycle lines each has (event → subject) and misses. */
    public record Family(String base, Map<String, Map<String, String>> has, Map<String, List<String>> missing) {
    }

    static final List<String> EVENTS = List.of("started", "completed");

    private final RuleContext ctx;

    LifecyclePlan(RuleContext ctx) {
        this.ctx = ctx;
    }

    public static Kind kindOf(Entrypoint ep) {
        if (ep.kind().is(Entrypoint.Trait.RUN)) {
            return Kind.RUN;
        }
        return switch (ep.kind()) {
            // gRPC: the call ends with onCompleted, which may come later than the method; its status and the server
            // observation are the outcome, like an HTTP access log (#15)
            case HTTP, GRPC -> Kind.HTTP;
            default -> Kind.MESSAGE;
        };
    }

    /** The flow of one entrypoint: what it has, who owns what, what is missing. */
    public Flow flow(Entrypoint ep) {
        MethodInfo m = ep.method();
        Kind kind = kindOf(ep);
        Set<String> roles = roles(m);
        boolean debug = debugRun(ep);   // #334: its lines are DEBUG; a DEBUG line counts
        boolean hasStart = roles.contains("started") || m.facts().logs.stream().anyMatch(l -> "started".equals(event(l)) && (debug || info(l)));
        boolean hasOutcome = roles.contains("completed") || m.facts().logs.stream()
                .anyMatch(l -> event(l) != null && Set.of("completed", "failed", "skipped").contains(event(l)) && (debug || info(l)));
        boolean wrapper = wrapperLogsOutcome(m);
        boolean silent = ctx.entry.silent().contains(m.key());
        String startOwner;
        String outcomeOwner;
        List<String> missing = new ArrayList<>();
        if (frequentRun(ep)) {
            // #272: a sweep running more often than once a minute logs no line per run: the scheduler's observation
            // (tasks.scheduled.execution, a span per run) is its outcome, its failures are logged by the scheduler
            return new Flow(ep.label(), m.label(), m.file().relPath() + ":" + m.line(), kind, true, true,
                    "not needed (runs more often than once a minute)", "scheduler observation (tasks.scheduled.execution)", List.of());
        }
        if (noLoggingWanted(m)) {
            return new Flow(ep.label(), m.label(), m.file().relPath() + ":" + m.line(), kind, true, true,
                    "not wanted (its comment asks for no logging)", "not wanted (its comment asks for no logging)", List.of());
        }
        if (handsOff(m)) {
            // #312: the run only hands its work to an executor: a "completed" line here would say the work finished when
            // it was only queued; the task logs its own lines
            return new Flow(ep.label(), m.label(), m.file().relPath() + ":" + m.line(), kind, true, true,
                    "not needed (hands its work off)", "the task it hands off", List.of());
        }
        switch (kind) {
            case RUN -> {
                startOwner = silent ? "ENTRYPOINT_SILENT" : "the method";
                outcomeOwner = wrapper ? "observation wrapper (runtime line)" : "the method";
                if (!hasStart && !silent) {
                    missing.add("started");   // a wrapper covers the outcome, not the start of a run
                }
                if (!hasOutcome && !wrapper) {
                    missing.add("completed");
                }
            }
            case MESSAGE -> {
                startOwner = "not needed (one outcome per message)";
                // #312: an application event listener runs as often as its publishers: an INFO outcome per event only
                // with a known, quiet rate (like its started line, #306)
                boolean unmeasured = ep.kind() == Entrypoint.Kind.EVENT && !dev.logast.graph.EntrypointFinder.oneShot(ep)
                        && !ctx.policy.levels().addedInfo(ctx.a.traffic.perDay(ep))
                        // C4: a startup check that starts no work (a warning, a cache primed): its own lines say what it
                        // did; a "completed" per boot is noise, and tests count startup log events
                        || ctx.idleOneShot(ep);
                outcomeOwner = wrapper ? "observation wrapper (runtime line)" : unmeasured ? "not needed (no known rate)" : "the method";
                if (!hasOutcome && !wrapper && !unmeasured) {
                    missing.add("completed");
                }
            }
            default -> {
                startOwner = silent ? "ENTRYPOINT_SILENT" : "not needed";
                outcomeOwner = "access log / http.server.requests";
            }
        }
        return new Flow(ep.label(), m.label(), m.file().relPath() + ":" + m.line(), kind, hasStart,
                hasOutcome || wrapper || kind == Kind.HTTP,   // HTTP: the access log is the outcome
                startOwner, outcomeOwner, missing);
    }

    /**
     * #272, #306: a {@code @Scheduled} job whose runs a day exceed levels.addedInfoMaxPerDay (once a minute is 1,440):
     * an INFO line per run would be noise. A job whose schedule cannot be read is not frequent.
     */
    boolean frequentRun(Entrypoint ep) {
        Double perDay = ctx.a.traffic.perDay(ep);
        return ep.kind() == Entrypoint.Kind.SCHEDULED && perDay != null
                && (dev.logast.ScheduleRate.frequent(perDay) || !ctx.policy.levels().addedInfo(perDay));
    }

    /**
     * #334: a {@code @Scheduled} job that runs more often than levels.jobInfoMaxPerDay (24: hourly; every 10 minutes is
     * 144) gets its started / completed lines at DEBUG: a pair at INFO per run is noise next to the scheduler's
     * observation, and the lines it logs itself ("Deleted 3 expired") say what a run did.
     */
    boolean debugRun(Entrypoint ep) {
        Double perDay = ctx.a.traffic.perDay(ep);
        return ep.kind() == Entrypoint.Kind.SCHEDULED && perDay != null && perDay > ctx.policy.levels().jobInfoMaxPerDay();
    }

    private static final java.util.regex.Pattern NO_LOGGING = java.util.regex.Pattern.compile(
            "(?i)\\bno\\s+(?:added\\s+)?logging\\b|\\bdo\\s+not\\s+log\\b|\\bdon't\\s+log\\b|\\bmust\\s+not\\s+log\\b");

    /**
     * #334: the code says it wants no logging, in the comment right above the method or its class ("No logging by
     * owner rule.", "Do not log here"): logast adds no lifecycle lines there.
     */
    static boolean noLoggingWanted(MethodInfo m) {
        String text = m.file().text();
        return asksForNoLogging(Text.commentBefore(text, Pos.start(m.decl())))
                || asksForNoLogging(Text.commentBefore(text, Pos.start(m.owner().decl())));
    }

    /** #334: a comment's text asks for no logging; the shape export keeps that much of a comment. */
    public static boolean asksForNoLogging(String comment) {
        return NO_LOGGING.matcher(comment).find();
    }

    private static final Set<String> HAND_OFF = Set.of("submit", "execute", "runAsync", "supplyAsync", "schedule", "handOff",
            "dispatch", "enqueue", "executeAsync", "submitListenable", "submitCompletable");

    /**
     * #312: after its leading guards the body only passes work (a lambda or method reference) to an executor call
     * ({@code executor.submit(this::run)}, {@code handOff(task, () -> ...)}): the run ends when the work is queued.
     */
    static boolean handsOff(MethodInfo m) {
        if (m.decl().getBody() == null) {
            return false;
        }
        List<org.openrewrite.java.tree.Statement> body = m.decl().getBody().getStatements();
        int i = guards(body);
        if (i >= body.size()) {
            return false;
        }
        for (org.openrewrite.java.tree.Statement s : body.subList(i, body.size())) {
            if (!(s instanceof J.MethodInvocation mi) || !HAND_OFF.contains(mi.getSimpleName())
                    || mi.getArguments().stream().noneMatch(a -> a instanceof J.Lambda || a instanceof J.MemberReference)) {
                return false;
            }
        }
        return true;
    }

    /** #312: how many statements at the top of a body are guards: {@code if (…) return;} without an else. */
    static int guards(List<org.openrewrite.java.tree.Statement> body) {
        int i = 0;
        while (i < body.size() && body.get(i) instanceof J.If guard && guard.getElsePart() == null
                && (guard.getThenPart() instanceof J.Return r && r.getExpression() == null
                || guard.getThenPart() instanceof J.Block blk && blk.getStatements().size() == 1
                && blk.getStatements().getFirst() instanceof J.Return r2 && r2.getExpression() == null)) {
            i++;
        }
        return i;
    }

    /** Implementation families whose members log their lifecycle unevenly. */
    public List<Family> families() {
        List<Family> out = new ArrayList<>();
        Set<String> done = new HashSet<>();
        for (MethodInfo base : ctx.a.index.methods()) {
            if (base.hasBody() || base.decl().getMethodType() == null) {
                continue;   // only abstract / interface methods define a family
            }
            List<MethodInfo> impls = ctx.a.index.resolve(base.decl().getMethodType()).stream()
                    .filter(m -> !m.key().equals(base.key()) && m.decl().getBody() != null && done.add(m.key()))
                    .filter(m -> !m.owner().fqn().startsWith(ctx.a.supportPackage + "."))
                    // an abstract class passes the step on to its subclasses: they own the lifecycle, not it
                    .filter(m -> !m.owner().decl().hasModifier(J.Modifier.Type.Abstract))
                    .toList();
            if (impls.size() < 2) {
                continue;
            }
            Map<String, Map<String, String>> has = new LinkedHashMap<>();   // impl -> event -> subject
            impls.forEach(m -> has.put(m.key(), events(m)));
            Set<String> wanted = new LinkedHashSet<>();
            has.values().forEach(ev -> wanted.addAll(ev.keySet()));
            if (wanted.isEmpty()) {
                continue;   // none of them logs a lifecycle: nothing to even out
            }
            Map<String, List<String>> missing = new LinkedHashMap<>();
            for (MethodInfo m : impls) {
                List<String> miss = EVENTS.stream().filter(wanted::contains).filter(e -> !has.get(m.key()).containsKey(e)).toList();
                if (!miss.isEmpty()) {
                    missing.put(m.key(), miss);
                }
            }
            out.add(new Family(base.key(), has, missing));
        }
        return out;
    }

    /** Lifecycle events the method logs at INFO+ on its normal path, with their subject (by role or by wording). */
    Map<String, String> events(MethodInfo m) {
        Map<String, String> out = new LinkedHashMap<>();
        roles(m).forEach(role -> out.put(role, ""));
        if (ctx.entry.generatedStart().containsKey(m.key())) {
            out.put("started", ctx.entry.generatedStart().get(m.key()));   // #231: written in this pass
        }
        for (LogCall lc : m.facts().logs) {
            if (!info(lc) || lc.inCatch() != null || !(lc.template() instanceof J.Literal l) || !(l.getValue() instanceof String raw)) {
                continue;
            }
            String text = MessageTemplate.compliantBase(raw).strip();
            String event = ctx.phrasing.eventOf(text);
            if (event != null && EVENTS.contains(event)) {
                String subject = ctx.phrasing.subjectOf(text);
                out.merge(event, subject == null ? "" : subject, (had, now) -> had.isBlank() ? now : had);
            }
        }
        return out;
    }

    /** Lines by role: the first INFO statement is "started", the last (or the one before a final return) "completed". */
    static Set<String> roles(MethodInfo m) {
        return CoverageSupport.roles(m);
    }

    /** An ObservedContext wrapper (existing, or planned in this scan) logs the outcome itself, unless it is quiet. */
    boolean wrapperLogsOutcome(MethodInfo m) {
        String body = m.decl().getBody() == null ? "" : m.file().slice(Pos.start(m.decl().getBody()), Pos.end(m.decl().getBody()));
        return ctx.entry.observedWrapped().contains(m.key()) || body.contains("ObservedContext.entrypoint(") && !body.contains(".quiet()");
    }

    /**
     * Whether the entrypoint's own flow logs at {@code min}+: a line on the normal path of the method or of a method at
     * most {@link EntrypointRules#OWN_FLOW_DEPTH} calls below it. Deeper lines sit in shared code many flows reach.
     */
    static boolean ownFlowLogs(RuleContext ctx, MethodInfo root, Level min) {
        Deque<Map.Entry<MethodInfo, Integer>> queue = new ArrayDeque<>(List.of(Map.entry(root, 0)));
        Set<String> seen = new HashSet<>();
        while (!queue.isEmpty()) {
            var cur = queue.poll();
            MethodInfo m = cur.getKey();
            if (!seen.add(m.key())) {
                continue;
            }
            if (m.facts().logs.stream().anyMatch(l -> l.level().compareTo(min) >= 0 && l.inCatch() == null)) {
                return true;
            }
            if (cur.getValue() < EntrypointRules.OWN_FLOW_DEPTH) {
                for (CallGraph.Edge e : ctx.a.graph.out(m)) {
                    queue.add(Map.entry(e.to(), cur.getValue() + 1));
                }
            }
        }
        return false;
    }

    private static boolean info(LogCall l) {
        return l.level().compareTo(Level.INFO) >= 0;
    }

    private String event(LogCall lc) {
        String text = MessageTemplate.text(lc.template());
        if (text == null) {
            return null;
        }
        String plain = MessageTemplate.compliantKeys(text) != null ? MessageTemplate.compliantBase(text) : MessageTemplate.stripPlaceholders(text);
        return ctx.phrasing.eventOf(plain);
    }
}

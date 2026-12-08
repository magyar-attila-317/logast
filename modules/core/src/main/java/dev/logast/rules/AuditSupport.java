package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import dev.logast.policy.Policy;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.regex.Pattern;

/**
 * #398: what the {@code audit} pack's rules share: how an audit call is recognised, where the calls sit, the audit
 * logger, the action patterns. One {@link State} per pass holds what is computed once for all of them.
 */
abstract class AuditSupport {

    /** One pass's shared results, computed on first use. */
    static final class State {
        final RuleContext ctx;
        /** Audit methods (in the code) that read the security context themselves. */
        final Set<String> selfActor = new HashSet<>();
        boolean selfActorKnown;
        List<AuditCall> auditCalls;

        State(RuleContext ctx) {
            this.ctx = ctx;
        }
    }

    final RuleContext ctx;
    final Policy.Audit cfg;
    final State state;

    AuditSupport(State state) {
        this.state = state;
        this.ctx = state.ctx;
        this.cfg = ctx.policy.audit();
    }

    static boolean logger(J.MethodInvocation mi) {
        return mi.getMethodType() != null && TypeUtils.isAssignableTo("org.slf4j.Logger", mi.getMethodType().getDeclaringType());
    }

    /**
     * Fields of {@code c} holding the audit logger: {@code LoggerFactory.getLogger("audit")} (the policy's audit.logger,
     * or "audit"), or Lombok's {@code log} under {@code @Slf4j(topic = "audit")}.
     */
    Set<String> auditLoggerFields(ClassInfo c) {
        Set<String> out = new HashSet<>();
        for (Statement s : c.decl().getBody().getStatements()) {
            if (s instanceof J.VariableDeclarations vd && TypeUtils.isAssignableTo("org.slf4j.Logger", vd.getType())) {
                for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                    if (auditLoggerCall(v.getInitializer())) {
                        out.add(v.getSimpleName());
                    }
                }
            }
        }
        for (J.Annotation a : c.decl().getLeadingAnnotations()) {
            if (a.getSimpleName().equals("Slf4j") && a.getArguments() != null && a.getArguments().stream().anyMatch(arg ->
                    arg instanceof J.Assignment as && as.getVariable() instanceof J.Identifier k && k.getSimpleName().equals("topic")
                            && auditLoggerName(as.getAssignment()))) {
                out.add("log");
            }
        }
        return out;
    }

    /** A log call whose logger (the root of the select chain) is an audit logger field or {@code getLogger("audit")}. */
    boolean onAuditLogger(J.MethodInvocation call, Set<String> auditFields) {
        Expression root = call.getSelect();
        while (root instanceof J.MethodInvocation inner && !inner.getSimpleName().equals("getLogger")) {
            root = inner.getSelect();
        }
        String field = root instanceof J.Identifier id ? id.getSimpleName() : root instanceof J.FieldAccess fa ? fa.getSimpleName() : null;
        return field != null && auditFields.contains(field) || auditLoggerCall(root);
    }

    boolean auditLoggerCall(Expression e) {
        return e instanceof J.MethodInvocation init && init.getSimpleName().equals("getLogger")
                && init.getArguments().size() == 1 && auditLoggerName(init.getArguments().getFirst());
    }

    boolean auditLoggerName(Expression e) {
        return e instanceof J.Literal l && l.getValue() instanceof String n
                && (n.equalsIgnoreCase(cfg.logger()) || n.equalsIgnoreCase("audit"));
    }

    OrderBuilder order(ClassInfo c, int line) {
        return ctx.orderNth(RuleCatalog.AUDIT_LOG_MIXED, c.fqn(), c.file().relPath(), line, "audit-logger")
                .title(c.simpleName() + " records audit events but logs through a logger named after the class: its lines mix "
                        + "with the application log")
                .suggestion("Logs through the logger \"" + cfg.logger() + "\" (policy audit.logger) instead, so the log "
                        + "pipeline can route audit lines apart (their own index, longer retention).");
    }

    Set<String> selfActor() {
        if (!state.selfActorKnown) {
            state.selfActorKnown = true;
            for (MethodInfo m : ctx.a.index.methods()) {
                if (m.decl().getBody() != null && readsSecurityContext(body(m))) {
                    state.selfActor.add(m.key());
                }
            }
        }
        return state.selfActor;
    }

    static String body(MethodInfo m) {
        return m.file().slice(Pos.start(m.decl().getBody()), Pos.end(m.decl().getBody()));
    }

    /** The argument, and the parts of a record built in it: constructor arguments, a builder chain's arguments. */
    static void parts(Expression a, List<Expression> out) {
        Expression v = ValueTrace.unwrap(a);
        if (v instanceof J.Empty) {
            return;
        }
        out.add(v);
        if (v instanceof J.NewClass nc && nc.getArguments() != null) {
            nc.getArguments().forEach(x -> parts(x, out));
        } else if (v instanceof J.MethodInvocation call && builtByBuilder(call)) {
            for (Expression e = call; e instanceof J.MethodInvocation step; e = step.getSelect()) {
                step.getArguments().forEach(x -> parts(x, out));
            }
        }
    }

    static boolean builtByBuilder(J.MethodInvocation call) {
        for (Expression e = call; e instanceof J.MethodInvocation step; e = step.getSelect()) {
            if (step.getMethodType() != null && builderStep(step.getMethodType())) {
                return true;
            }
        }
        return false;
    }

    /** Only jobs, batches or messages reach the method: there is no user to record. */
    boolean noUser(MethodInfo m) {
        List<Entrypoint> eps = ctx.a.paths.entrypointsReaching(m);
        return !eps.isEmpty() && eps.stream().allMatch(ep -> ep.kind().is(Entrypoint.Trait.NO_USER));
    }

    static boolean readsSecurityContext(String code) {
        return code.contains("SecurityContextHolder") || code.contains("getUserPrincipal(") || code.contains("getRemoteUser(");
    }

    static boolean matches(Policy.AuditAction a, Entrypoint ep, Set<String> terms) {
        if (a.http() != null && ep.labels().stream().anyMatch(l -> glob(a.http()).matcher(l).matches())) {
            return true;
        }
        if (a.method() != null && Pattern.compile(a.method()).matcher(ep.method().name()).matches()) {
            return true;
        }
        if (a.term() != null) {
            String t = a.term().toLowerCase(Locale.ROOT);
            String words = (ep.label() + " " + ep.method().name()).replaceAll("([a-z0-9])([A-Z])", "$1 $2").toLowerCase(Locale.ROOT);
            return Arrays.asList(words.split("[^a-z0-9]+")).contains(t) || Arrays.asList(words.split("[^a-z0-9]+")).contains(t + "s");
        }
        return false;
    }

    /** {@code "* /admin/**"}: * matches within a path segment (or the verb), ** across segments. */
    static Pattern glob(String g) {
        StringBuilder re = new StringBuilder();
        for (int i = 0; i < g.length(); i++) {
            char c = g.charAt(i);
            if (c == '*' && i + 1 < g.length() && g.charAt(i + 1) == '*') {
                re.append(".*");
                i++;
            } else if (c == '*') {
                re.append("[^/]*");
            } else {
                re.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.compile(re.toString());
    }

    boolean emitter(J.MethodInvocation mi) {
        return recognised(mi) != null;
    }

    /** Why the call counts as an audit record (shown as the finding's basis, #57), or null when it is none. */
    String recognised(J.MethodInvocation mi) {
        JavaType.Method mt = mi.getMethodType();
        if (mt == null) {
            return null;
        }
        String owner = mt.getDeclaringType().getFullyQualifiedName();
        if (!cfg.emitters().isEmpty()) {
            return cfg.emitters().stream().anyMatch(e -> e.contains("#")
                    ? e.equals(owner + "#" + mt.getName())
                    : e.equals(owner) || TypeUtils.isAssignableTo(e, mt.getDeclaringType())) ? "listed in audit.emitters" : null;
        }
        if (owner.equals("org.springframework.boot.actuate.audit.AuditEventRepository")) {
            return "Spring Boot's AuditEventRepository";
        }
        if (builderStep(mt) || logger(mi)) {
            return null;   // AuditEntry.builder().actor(…): a part of one record, not a record (#50)
        }
        List<Expression> args = mi.getArguments().stream().filter(a -> !(a instanceof J.Empty)).toList();
        String simple = ownName(owner);
        if (simple.contains("Audit") && !simple.contains("Logger") && !args.isEmpty()) {
            // a call that passes something to an audit type; entry.getActor() or build() records nothing
            return "a call on " + simple + ", recognised by its name (audit.emitters is empty)";
        }
        boolean publish = mt.getName().startsWith("publish");
        for (Expression arg : args) {
            JavaType.FullyQualified t = TypeUtils.asFullyQualified(arg.getType());
            if (t == null) {
                continue;
            }
            // an AuditAction value or an AuditEvent handed to a non-JDK call; an event published whose type implements
            // AuditableDomainEvent. Not an entity whose superclass is AbstractAuditable: repository.save(order) (#50)
            if (ownName(t.getFullyQualifiedName()).contains("Audit") && !owner.startsWith("java.")
                    || publish && auditType(t, new HashSet<>())) {
                return "it is given a " + ownName(t.getFullyQualifiedName()) + ", recognised by its type name (audit.emitters is empty)";
            }
        }
        return null;
    }

    /** A builder's setter, its build() or the builder() factory: returns a *Builder or the declaring type itself. */
    static boolean builderStep(JavaType.Method mt) {
        JavaType.FullyQualified ret = TypeUtils.asFullyQualified(mt.getReturnType());
        return ret != null && (ownName(ret.getFullyQualifiedName()).endsWith("Builder")
                || ret.getFullyQualifiedName().equals(mt.getDeclaringType().getFullyQualifiedName()));
    }

    /** The type's own simple name, also for a nested class ({@code AuditEntry$Builder} is a Builder). */
    static String ownName(String fqn) {
        return fqn.substring(Math.max(fqn.lastIndexOf('.'), fqn.lastIndexOf('$')) + 1);
    }

    /** The type, a supertype or an interface is named *Audit*. */
    static boolean auditType(JavaType.FullyQualified t, Set<String> seen) {
        if (t == null || !seen.add(t.getFullyQualifiedName()) || t.getFullyQualifiedName().startsWith("java.")) {
            return false;
        }
        if (t.getClassName().contains("Audit")) {
            return true;
        }
        if (auditType(t.getSupertype(), seen)) {
            return true;
        }
        return t.getInterfaces().stream().anyMatch(i -> auditType(i, seen));
    }

    // ---- audit calls, with where they sit -------------------------------------------------------

    /**
     * An audit call in the code: in a catch block (it records the failure), inside a lambda or an anonymous class
     * (deferred: a callback, a task), and its call site (async: handed to an executor).
     */
    record AuditCall(MethodInfo m, J.MethodInvocation mi, boolean inCatch, boolean deferred, boolean async) {
        int line() {
            return Pos.line(mi);
        }
    }

    List<AuditCall> auditCalls() {
        if (state.auditCalls != null) {
            return state.auditCalls;
        }
        state.auditCalls = new ArrayList<>();
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() == null) {
                continue;
            }
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    if (mi.getMethodType() != null && emitter(mi)) {
                        boolean inCatch = false;
                        boolean deferred = false;
                        for (org.openrewrite.Cursor c = getCursor(); c != null; c = c.getParent()) {
                            inCatch |= c.getValue() instanceof J.Try.Catch;
                            deferred |= c.getValue() instanceof J.Lambda || c.getValue() instanceof J.NewClass nc && nc.getBody() != null;
                        }
                        boolean async = m.facts().calls.stream().anyMatch(s -> s.tree() == mi && s.async());
                        state.auditCalls.add(new AuditCall(m, mi, inCatch, deferred, async));
                    }
                    return super.visitMethodInvocation(mi, p);
                }
            }.visit(m.decl().getBody(), 0, new org.openrewrite.Cursor(new org.openrewrite.Cursor(null, org.openrewrite.Cursor.ROOT_VALUE), m.decl()));
        }
        return state.auditCalls;
    }

    /** The emitter's implementations in the code (with a body); empty for a library emitter. */
    List<MethodInfo> targets(J.MethodInvocation mi) {
        return ctx.a.index.resolve(mi.getMethodType()).stream().filter(t -> t.decl().getBody() != null).toList();
    }

    List<Expression> args(AuditCall c) {
        List<Expression> out = new ArrayList<>();
        c.mi().getArguments().forEach(a -> parts(a, out));
        return out;
    }

    static List<String> words(String name) {
        return DomainValues.words(name);
    }
    static final List<String> HTTP = List.of("org.springframework.web.client.RestOperations",
            "org.springframework.web.client.RestClient", "java.net.http.HttpClient");
}

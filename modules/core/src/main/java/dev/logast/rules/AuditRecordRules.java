package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.regex.Pattern;

final class AuditRecordRules extends AuditSupport {
    AuditRecordRules(AuditSupport.State state) {
        super(state);
    }


    // ---- who and what in every record ------------------------------------------------------------

    /** A name the actor goes by: only a fallback for a plain value whose origin says nothing (#50). */
    private static final String ACTOR = "(?i).*(principal|actor|user(name|id)?|currentuser|authentication|operator|initiator|performedby)";
    /** A name the record's id goes by: {@code id}, {@code pledgeId}, {@code getKey()}; not {@code paid} or {@code valid}. */
    private static final String TARGET = "(id|ids|key|code|number|uuid)|.*(Id|ID|Ids|IDs|Key|Code|Number|Uuid|UUID)";
    private static final List<String> ACTOR_TYPES = List.of("java.security.Principal",
            "org.springframework.security.core.Authentication", "org.springframework.security.core.userdetails.UserDetails",
            "org.springframework.security.core.AuthenticatedPrincipal", "org.springframework.security.oauth2.jwt.Jwt");
    private static final String AUTHENTICATION_PRINCIPAL =
            "org.springframework.security.core.annotation.AuthenticationPrincipal";
    /** Parameters whose value the client sends: whoever it names is who the client claims to be. */
    private static final List<String> CLIENT_INPUT = List.of("org.springframework.web.bind.annotation.RequestHeader",
            "org.springframework.web.bind.annotation.RequestParam", "org.springframework.web.bind.annotation.RequestBody",
            "org.springframework.web.bind.annotation.PathVariable", "org.springframework.web.bind.annotation.CookieValue",
            "org.springframework.web.bind.annotation.RequestPart", "org.springframework.web.bind.annotation.ModelAttribute");

    private List<MethodInfo> listeners;

    /** Methods that receive application events: @EventListener, @TransactionalEventListener, onApplicationEvent. */
    private List<MethodInfo> listeners() {
        if (listeners == null) {
            listeners = new ArrayList<>();
            for (MethodInfo m : ctx.a.index.methods()) {
                boolean annotated = m.decl().getLeadingAnnotations().stream().anyMatch(a -> a.getSimpleName().equals("EventListener")
                        || a.getSimpleName().equals("TransactionalEventListener"));
                if ((annotated || m.decl().getSimpleName().equals("onApplicationEvent")) && m.decl().getBody() != null
                        && !m.decl().getParameters().isEmpty() && m.decl().getParameters().getFirst() instanceof J.VariableDeclarations) {
                    listeners.add(m);
                }
            }
        }
        return listeners;
    }

    /**
     * #282: a published audit event whose listener fills in the acting user itself (central enrichment: the listener
     * builds the record and reads the security context, or calls a method that does). The publisher only names the
     * action and the record; judging it alone would report every call site of the service.
     */
    private boolean enrichedByListener(J.MethodInvocation mi) {
        if (!mi.getMethodType().getName().startsWith("publish")) {
            return false;
        }
        for (Expression arg : mi.getArguments()) {
            for (MethodInfo l : listenersOf(arg.getType())) {
                if (readsActor(l, 2, new HashSet<>())) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The listeners an event of this type reaches (their parameter type is the type or a supertype). */
    private List<MethodInfo> listenersOf(JavaType type) {
        JavaType.FullyQualified event = TypeUtils.asFullyQualified(type);
        if (event == null) {
            return List.of();
        }
        List<MethodInfo> out = new ArrayList<>();
        for (MethodInfo l : listeners()) {
            JavaType.FullyQualified param = TypeUtils.asFullyQualified(((J.VariableDeclarations) l.decl().getParameters().getFirst()).getType());
            if (param != null && !param.getFullyQualifiedName().equals("java.lang.Object")
                    && TypeUtils.isAssignableTo(param.getFullyQualifiedName(), event)) {
                out.add(l);
            }
        }
        return out;
    }

    /**
     * #282: every listener of the published event builds its record from chosen fields: what it hands on from the
     * event (to a call or a constructor) is a plain value not named as a secret, never the event or an object on it.
     * An entity on such an event is not serialised into the record, so its password field is not in it.
     */
    private boolean recordBuiltFromChosenFields(J.MethodInvocation mi) {
        if (mi.getMethodType() == null || !mi.getMethodType().getName().startsWith("publish")) {
            return false;
        }
        boolean any = false;
        for (Expression arg : mi.getArguments()) {
            for (MethodInfo l : listenersOf(arg.getType())) {
                any = true;
                if (!picksFields(l)) {
                    return false;
                }
            }
        }
        return any;
    }

    private boolean picksFields(MethodInfo l) {
        String param = ((J.VariableDeclarations) l.decl().getParameters().getFirst()).getVariables().getFirst().getSimpleName();
        boolean[] whole = {false};
        new JavaIsoVisitor<Integer>() {
            private void handedOn(List<Expression> args) {
                for (Expression a : args) {
                    Expression root = a;
                    String last = null;
                    while (root instanceof J.MethodInvocation call && call.getSelect() != null || root instanceof J.FieldAccess) {
                        if (root instanceof J.MethodInvocation call) {
                            last = last == null ? call.getSimpleName().replaceFirst("^get(?=[A-Z])", "") : last;
                            root = call.getSelect();
                        } else {
                            J.FieldAccess fa = (J.FieldAccess) root;
                            last = last == null ? fa.getSimpleName() : last;
                            root = fa.getTarget();
                        }
                    }
                    if (root instanceof J.Identifier id && id.getSimpleName().equals(param)) {
                        JavaType.FullyQualified t = TypeUtils.asFullyQualified(a.getType());
                        boolean enumValue = t != null && t.getKind() == JavaType.FullyQualified.Kind.Enum;
                        if (!(valueType(a.getType()) || enumValue) || last != null && DomainValues.isSecretName(last)) {
                            whole[0] = true;
                        }
                    }
                }
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Integer p) {
                handedOn(call.getArguments());
                return super.visitMethodInvocation(call, p);
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass nc, Integer p) {
                handedOn(nc.getArguments());
                return super.visitNewClass(nc, p);
            }
        }.visit(l.decl().getBody(), 0);
        return !whole[0];
    }

    /** The method reads the security context, or calls (up to {@code depth} calls away) a method that does. */
    private boolean readsActor(MethodInfo m, int depth, Set<String> seen) {
        if (!seen.add(m.key()) || m.decl().getBody() == null) {
            return false;
        }
        if (selfActor().contains(m.key())) {
            return true;
        }
        if (depth == 0) {
            return false;
        }
        boolean[] found = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation call, Integer p) {
                if (!found[0] && call.getMethodType() != null) {
                    for (MethodInfo t : ctx.a.index.resolve(call.getMethodType())) {
                        if (readsActor(t, depth - 1, seen)) {
                            found[0] = true;
                            break;
                        }
                    }
                }
                return found[0] ? call : super.visitMethodInvocation(call, p);
            }
        }.visit(m.decl().getBody(), 0);
        return found[0];
    }

    /**
     * AUDIT_RECORD_INCOMPLETE (report): an audit call without the acting user or without the id of the record acted on.
     * A record that does not say who did it, or to what, proves nothing. The parts of a record built in the call
     * ({@code new AuditEntry(…)}, a builder chain) count as its arguments. The actor counts as present when a value
     * comes from the security context: followed back through locals and callers to a {@code Principal},
     * {@code Authentication} or {@code @AuthenticationPrincipal} value, a call on one, {@code SecurityContextHolder}, or
     * a method that reads it; or when the audit method reads it itself. A name like {@code userId} only counts for a
     * plain value (a string, a number) whose origin says nothing, e.g. a field or a library call: the fallback where
     * types and origin cannot tell. A value the client sends (a header, a parameter) gets its own finding. Paths that
     * only jobs, batches and messages reach have no user to record.
     */
    void incompleteRecords() {
        selfActor();
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() == null) {
                continue;
            }
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    if (emitter(mi) && mi.getMethodType() != null) {
                        check(m, mi);
                    }
                    return super.visitMethodInvocation(mi, p);
                }
            }.visit(m.decl().getBody(), 0);
        }
    }

    private void check(MethodInfo m, J.MethodInvocation mi) {
        List<Expression> args = new ArrayList<>();
        mi.getArguments().forEach(a -> parts(a, args));
        J.Annotation client = null;
        boolean actor = ctx.a.index.resolve(mi.getMethodType()).stream().anyMatch(t -> state.selfActor.contains(t.key())) || noUser(m)
                || enrichedByListener(mi);
        for (Expression a : args) {
            if (actor) {
                break;
            }
            Origin o = origin(a, m, 2);
            if (o.security()) {
                actor = true;
            } else if (plain(a.getType()) && named(a, ACTOR)) {
                if (o.client() == null) {
                    actor = true;   // named like the actor, nothing known about where it comes from: taken at its word
                } else {
                    client = o.client();
                }
            }
        }
        boolean target = args.stream().anyMatch(a -> ctx.domain.keyOf(a).isPresent()
                || named(a, TARGET) && a.getType() != JavaType.Primitive.Boolean);
        if (actor && target) {
            return;
        }
        int line = Pos.line(mi);
        if (ctx.ignored(m.file(), line, RuleCatalog.AUDIT_RECORD_INCOMPLETE)) {
            return;
        }
        String record = "The audit record " + mi.getSimpleName() + "(…) in " + m.label();
        String basis = "the audit call is " + recognised(mi);
        String done = String.join("; and ", java.util.stream.Stream.of(
                actor ? null : "an argument comes from the security context (a Principal / Authentication parameter, "
                        + "@AuthenticationPrincipal, SecurityContextHolder), or the audit method reads it itself",
                target ? null : "an argument is the record's id (a domain key, or named id, …Id, …Key, …Code, …Number)")
                .filter(Objects::nonNull).toList());
        if (!actor && client != null) {
            ctx.orderNth(RuleCatalog.AUDIT_RECORD_INCOMPLETE, m, line, "audit-record")
                    .title(record + " takes the acting user from the request (" + client.printTrimmed()
                            + "): the client can name anyone" + (target ? "" : ", and it does not say to which record"))
                    .suggestion("Record the authenticated user instead (SecurityContextHolder, a Principal / Authentication "
                            + "parameter, @AuthenticationPrincipal); the user the request names can be kept as a separate "
                            + "field. " + (!target ? "Pass the id of the record acted on. " : "") + "A record without them proves nothing.")
                    .basis(basis).doneWhen(done);
            return;
        }
        String missing = !actor && !target ? "who did it and to which record" : !actor ? "who did it" : "to which record";
        ctx.orderNth(RuleCatalog.AUDIT_RECORD_INCOMPLETE, m, line, "audit-record")
                .title(record + " does not say " + missing)
                .suggestion((!actor ? "Pass the acting user (from the security context: SecurityContextHolder / the "
                        + "authenticated principal), or let the audit method read it itself. " : "")
                        + (!target ? "Pass the id of the record acted on. " : "")
                        + "A record without them proves nothing.")
                .basis(basis).doneWhen(done);
    }

    /** Where a value comes from, as far as it tells who acts: the security context, or the client (and how). */
    private record Origin(boolean security, J.Annotation client) {
        static final Origin NONE = new Origin(false, null);
    }

    private Origin origin(Expression e, MethodInfo m, int depth) {
        J.Annotation client = null;
        for (ValueTrace.Source s : ctx.values().sources(e, m)) {
            Origin o = sourceOrigin(s, depth);
            if (o.security()) {
                return o;
            }
            client = client != null ? client : o.client();
        }
        return new Origin(false, client);
    }

    private Origin sourceOrigin(ValueTrace.Source s, int depth) {
        Expression v = s.value();
        if (actorType(v.getType()) || readsSecurityContext(v.printTrimmed())) {
            return new Origin(true, null);
        }
        if (s.param() != null) {
            if (actorType(s.param().getType()) || s.param().getLeadingAnnotations().stream()
                    .anyMatch(a -> dev.logast.model.Annotations.is(a, AUTHENTICATION_PRINCIPAL))) {
                return new Origin(true, null);
            }
            return s.param().getLeadingAnnotations().stream()
                    .filter(a -> CLIENT_INPUT.stream().anyMatch(c -> dev.logast.model.Annotations.is(a, c)))
                    .findFirst().map(a -> new Origin(false, a)).orElse(Origin.NONE);
        }
        if (v instanceof J.MethodInvocation call && call.getMethodType() != null
                && ctx.a.index.resolve(call.getMethodType()).stream().anyMatch(t -> state.selfActor.contains(t.key()))) {
            return new Origin(true, null);   // currentUserId(): a method that reads the security context
        }
        Expression receiver = v instanceof J.MethodInvocation call ? call.getSelect() : v instanceof J.FieldAccess fa ? fa.getTarget() : null;
        if (receiver != null && depth > 0) {
            return origin(receiver, s.in(), depth - 1);   // principal.getName(), request.userId()
        }
        return Origin.NONE;
    }

    private static boolean actorType(JavaType t) {
        return t != null && ACTOR_TYPES.stream().anyMatch(a -> TypeUtils.isAssignableTo(a, t));
    }

    /** A string, a number, a UUID or an unresolved type: a domain object named {@code user} is not the acting user. */
    private static boolean plain(JavaType t) {
        if (t == null || t instanceof JavaType.Unknown || t instanceof JavaType.Primitive) {
            return true;
        }
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        return fq == null || fq.getFullyQualifiedName().startsWith("java.lang.") || fq.getFullyQualifiedName().equals("java.util.UUID");
    }

    /** The argument's own name (a variable, a field, or the accessor called last) matches. */
    private static boolean named(Expression a, String regex) {
        String name = a instanceof J.Identifier id ? id.getSimpleName()
                : a instanceof J.FieldAccess fa ? fa.getSimpleName()
                : a instanceof J.MethodInvocation call ? call.getSimpleName().replaceFirst("^get(?=[A-Z])", "") : null;
        return name != null && name.matches(regex);
    }

    // ---- outcome and correlation id in every record (#92 item 2) --------------------------------

    /** Words of a name or a value that state an outcome: {@code outcome}, {@code status}, {@code "parcel.delete.failed"}. */
    private static final Set<String> OUTCOME_WORDS = Set.of("outcome", "result", "status", "state", "success", "successful",
            "succeeded", "failed", "failure", "error", "exception", "cause", "reason", "granted", "denied", "allowed",
            "accepted", "rejected", "refused", "aborted", "done", "ok", "completed", "attempted", "attempt", "requested",
            "started");
    /** Code that reads the current request's trace or correlation id. */
    private static final Pattern CORRELATION_READ = Pattern.compile("MDC\\.get\\(|Tracer\\b|currentSpan\\(|Span\\.current\\(|"
            + "currentTraceContext|traceparent|(?i:trace_?id|correlation_?id|request_?id|span_?id)");
    private static final Set<String> CORRELATION_WORDS = Set.of("trace", "traceparent", "correlation", "request", "span");

    /**
     * AUDIT_RECORD_INCOMPLETE, outcome and correlation id (#92 item 2): an audit method in the code whose records cannot
     * say whether the action succeeded (no parameter or record field for it, nor every caller passing one) or which
     * request it belongs to (no trace / correlation id passed, read from MDC or the tracer, or carried by a log line,
     * which holds the MDC's trace id). OWASP's Logging Cheat Sheet lists both among the attributes of every security
     * event ("Result status", "Interaction identifier"). Reported once, at the audit method; library emitters are left
     * alone (logast cannot see what they record).
     */
    void recordFields() {
        Map<String, List<AuditCall>> byTarget = new LinkedHashMap<>();
        Map<String, MethodInfo> methods = new HashMap<>();
        for (AuditCall c : auditCalls()) {
            for (MethodInfo t : targets(c.mi())) {
                byTarget.computeIfAbsent(t.key(), k -> new ArrayList<>()).add(c);
                methods.put(t.key(), t);
            }
        }
        for (Map.Entry<String, List<AuditCall>> e : byTarget.entrySet()) {
            MethodInfo t = methods.get(e.getKey());
            List<AuditCall> calls = e.getValue();
            boolean outcome = statesOutcome(t) || calls.stream().allMatch(c -> args(c).stream().anyMatch(this::outcomeValue));
            boolean correlation = carriesCorrelation(t, 1) || calls.stream().allMatch(c -> args(c).stream()
                    .anyMatch(a -> correlationValue(a, c.m())));
            if (outcome && correlation || ctx.ignored(t.file(), t.line(), RuleCatalog.AUDIT_RECORD_INCOMPLETE)) {
                continue;
            }
            String missing = !outcome && !correlation ? "whether the action succeeded, nor which request they belong to"
                    : !outcome ? "whether the action succeeded" : "which request they belong to (no trace or correlation id)";
            ctx.orderNth(RuleCatalog.AUDIT_RECORD_INCOMPLETE, t, t.line(), "audit-record-fields")
                    .title("The audit records " + t.label() + " writes (" + calls.size() + " call" + (calls.size() == 1 ? "" : "s")
                            + ") do not say " + missing)
                    .suggestion((!outcome ? "Record the outcome (succeeded, failed, denied; with the failure's reason): an "
                            + "outcome parameter or field, filled at each call. " : "")
                            + (!correlation ? "Record the trace or correlation id of the request (MDC.get(\"traceId\"), the "
                            + "Tracer's current span), so the record leads to the request's logs and spans. " : "")
                            + "OWASP's Logging Cheat Sheet lists both among the attributes of every security event.")
                    .basis("its calls are audit calls (" + recognised(calls.getFirst().mi()) + ")")
                    .doneWhen(String.join("; and ", java.util.stream.Stream.of(
                            outcome ? null : "a parameter (or a field of the record it takes) is named or typed as an "
                                    + "outcome (outcome, status, success, a boolean, an exception, an …Outcome enum), or every "
                                    + "call passes one",
                            correlation ? null : "it, or a method it calls, reads the trace / correlation id (MDC.get, the "
                                    + "Tracer, Span.current()) or writes the record as a log line, or every call passes one")
                            .filter(Objects::nonNull).toList()));
        }
    }

    /** The audit method takes an outcome: by a parameter, a field of a record type it takes, or its own name. */
    private boolean statesOutcome(MethodInfo t) {
        if (words(t.name()).stream().anyMatch(w -> OUTCOME_WORDS.contains(w) || w.equals("succeed") || w.equals("fail")
                || w.equals("deny"))) {
            return true;
        }
        for (Statement p : t.decl().getParameters()) {
            if (p instanceof J.VariableDeclarations vd && (outcomeType(vd.getType())
                    || vd.getVariables().stream().anyMatch(v -> outcomeName(v.getSimpleName()))
                    || recordField(vd.getType(), this::outcomeName))) {
                return true;
            }
        }
        return false;
    }

    private boolean outcomeValue(Expression a) {
        if (outcomeType(a.getType())) {
            return true;
        }
        if (a instanceof J.Literal l && l.getValue() instanceof String v) {
            String[] segments = v.split("[._:\\- ]+");
            return segments.length > 0 && OUTCOME_WORDS.contains(segments[segments.length - 1].toLowerCase(Locale.ROOT));
        }
        String name = DomainValues.derivedKey(a);
        return name != null && outcomeName(name);
    }

    private boolean outcomeName(String name) {
        return words(name).stream().anyMatch(OUTCOME_WORDS::contains);
    }

    /** A boolean, an exception, or a type named …Outcome / …Result / …Status. */
    private static boolean outcomeType(JavaType t) {
        if (t == JavaType.Primitive.Boolean || TypeUtils.isOfClassType(t, "java.lang.Boolean")
                || TypeUtils.isAssignableTo("java.lang.Throwable", t)) {
            return true;
        }
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        return fq != null && !fq.getFullyQualifiedName().startsWith("java.")
                && ownName(fq.getFullyQualifiedName()).matches(".*(Outcome|Result|Status)");
    }

    /** A class in the code (an audit entry the method takes) has a field whose name passes. */
    private boolean recordField(JavaType t, java.util.function.Predicate<String> name) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        ClassInfo c = fq == null ? null : ctx.a.index.clazz(fq.getFullyQualifiedName());
        if (c == null) {
            return false;
        }
        for (Statement s : c.decl().getBody().getStatements()) {
            if (s instanceof J.VariableDeclarations vd && vd.getVariables().stream().anyMatch(v -> name.test(v.getSimpleName()))) {
                return true;
            }
        }
        // a record's components
        return c.decl().getPrimaryConstructor() != null && c.decl().getPrimaryConstructor().stream().anyMatch(p ->
                p instanceof J.VariableDeclarations vd && vd.getVariables().stream().anyMatch(v -> name.test(v.getSimpleName())));
    }

    /**
     * The audit method (or a method it calls, {@code depth} levels down) carries the request's correlation: a parameter
     * or record field for it, a read of MDC or the tracer, or the record written as a log line (the line carries the
     * MDC's trace id).
     */
    private boolean carriesCorrelation(MethodInfo t, int depth) {
        for (Statement p : t.decl().getParameters()) {
            if (p instanceof J.VariableDeclarations vd && (vd.getVariables().stream().anyMatch(v -> correlationName(v.getSimpleName()))
                    || recordField(vd.getType(), this::correlationName))) {
                return true;
            }
        }
        if (CORRELATION_READ.matcher(body(t)).find() || t.facts().logs.stream().anyMatch(lc -> lc.level().compareTo(dev.logast.model.Level.WARN) < 0)) {
            return true;
        }
        if (depth > 0) {
            for (var e : ctx.a.graph.out(t)) {
                if (e.to().decl().getBody() != null && carriesCorrelation(e.to(), depth - 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean correlationValue(Expression a, MethodInfo m) {
        String name = DomainValues.derivedKey(a);
        if (name != null && correlationName(name)) {
            return true;
        }
        return ctx.values().sources(a, m).stream().anyMatch(s -> CORRELATION_READ.matcher(s.value().printTrimmed()).find());
    }

    private boolean correlationName(String name) {
        List<String> w = words(name);
        return w.stream().anyMatch(CORRELATION_WORDS::contains) && (w.contains("id") || w.contains("traceparent")
                || w.size() == 1 && w.getFirst().equals("trace"));
    }

    // ---- secrets in audit records (#92 item 7) --------------------------------------------------

    /**
     * AUDIT_RECORD_SECRET (report): a password, token, secret, full card number or IBAN passed to an audit call: as an
     * argument or a part of the record built in it, followed back through locals and callers as AUDIT_RECORD_INCOMPLETE
     * does; or an object whose class (in the code) holds such a field, which its toString or serialisation writes
     * into the record. The name matching is PII_IN_LOG's (whole words), with the secret terms; derived values
     * (tokenId, maskedIban, passwordHash) and constants are not secrets. Audit records are kept long and read widely.
     */
    void secrets() {
        for (AuditCall c : auditCalls()) {
            Set<String> found = new LinkedHashSet<>();
            boolean chosen = recordBuiltFromChosenFields(c.mi());
            for (Expression a : args(c)) {
                if (ctx.domain.isSecret(a) || ctx.values().sources(a, c.m()).stream().anyMatch(s -> ctx.domain.isSecret(s.value()))) {
                    found.add(a.printTrimmed());
                } else if (!chosen && !(a instanceof J.NewClass) && !(a instanceof J.MethodInvocation call && builtByBuilder(call))
                        && !(a instanceof J.Identifier id && id.getSimpleName().equals("this"))) {   // #282: an event's source
                    String field = secretField(a.getType());
                    if (field != null) {
                        found.add(a.printTrimmed() + " (its " + field + ")");
                    }
                }
            }
            if (found.isEmpty() || ctx.ignored(c.m().file(), c.line(), RuleCatalog.AUDIT_RECORD_SECRET)) {
                continue;
            }
            ctx.orderNth(RuleCatalog.AUDIT_RECORD_SECRET, c.m(), c.line(), "audit-record-secret")
                    .title("The audit record " + c.mi().getSimpleName() + "(…) in " + c.m().label() + " holds a secret: "
                            + Text.oneLine(String.join(", ", found), 160))
                    .suggestion("Leave the secret out of the record (record that it changed, not its value), or mask it "
                            + "(the last four digits of a card or IBAN). Audit records are kept for years and read by many.")
                    .basis("the audit call is " + recognised(c.mi()))
                    .doneWhen("no argument of the audit call (nor a part of the record built in it) is named as a password, "
                            + "token, secret, card number or IBAN, nor holds a field so named");
        }
    }

    /** A field of the class (in the code, not a JDK type) named as a secret; null if none. */
    private String secretField(JavaType t) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        ClassInfo c = fq == null || fq.getFullyQualifiedName().startsWith("java.") ? null : ctx.a.index.clazz(fq.getFullyQualifiedName());
        if (c == null || BEANS.stream().anyMatch(b -> c.decl().getLeadingAnnotations().stream().anyMatch(a -> dev.logast.model.Annotations.is(a, b)))) {
            return null;   // #282: a Spring bean is not serialised into a record: its fields are collaborators
        }
        List<Statement> members = new ArrayList<>(c.decl().getBody().getStatements());
        if (c.decl().getPrimaryConstructor() != null) {
            members.addAll(c.decl().getPrimaryConstructor());
        }
        for (Statement s : members) {
            if (s instanceof J.VariableDeclarations vd && !vd.hasModifier(J.Modifier.Type.Static)
                    && !vd.hasModifier(J.Modifier.Type.Transient) && valueType(vd.getType())) {
                for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                    if (DomainValues.isSecretName(v.getSimpleName())) {
                        return v.getSimpleName();
                    }
                }
            }
        }
        return null;
    }

    private static final List<String> BEANS = List.of("org.springframework.stereotype.Component", "org.springframework.stereotype.Service",
            "org.springframework.stereotype.Repository", "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController", "org.springframework.context.annotation.Configuration");

    /**
     * #282: a field that can hold a secret's value (a String, char[] / byte[], a CharSequence, a number); a
     * {@code passwordEncoder} or {@code tokenRepository} is a collaborator whose name merely contains the word.
     */
    private static boolean valueType(JavaType t) {
        if (t == null || t instanceof JavaType.Primitive) {
            return true;
        }
        if (t instanceof JavaType.Array arr) {
            return arr.getElemType() == JavaType.Primitive.Char || arr.getElemType() == JavaType.Primitive.Byte;
        }
        return TypeUtils.isAssignableTo("java.lang.CharSequence", t) || TypeUtils.isAssignableTo("java.lang.Number", t);
    }
}

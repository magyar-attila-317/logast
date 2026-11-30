package dev.logast.graph;

import dev.logast.model.Annotations;
import dev.logast.model.CallSite;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

public final class CallGraph {
    public enum Async { NONE, MANAGED, RAW }

    /** @param ambiguous the call site dispatches to more than one source implementation */
    public record Edge(MethodInfo from, MethodInfo to, CallSite site, boolean ambiguous, Async async) {
    }

    private final Map<String, List<Edge>> out = new HashMap<>();
    private final Map<String, List<Edge>> in = new HashMap<>();
    private int ambiguousSites;
    private int edgeCount;
    private final List<MethodInfo> roots = new ArrayList<>();

    public static CallGraph build(CodeIndex index) {
        CallGraph g = new CallGraph();
        for (MethodInfo m : index.methods()) {
            for (CallSite site : m.facts().calls) {
                List<MethodInfo> targets = index.resolve(site.type());
                if (targets.size() > 1) {
                    g.ambiguousSites++;
                }
                for (MethodInfo t : targets) {
                    Async async = site.async() ? (site.asyncManaged() ? Async.MANAGED : Async.RAW)
                            : t.hasAnnotation("org.springframework.scheduling.annotation.Async") ? Async.MANAGED : Async.NONE;
                    Edge e = new Edge(m, t, site, targets.size() > 1, async);
                    g.out.computeIfAbsent(m.key(), k -> new ArrayList<>()).add(e);
                    g.in.computeIfAbsent(t.key(), k -> new ArrayList<>()).add(e);
                    g.edgeCount++;
                }
            }
        }
        g.events(index);
        for (MethodInfo m : index.methods()) {
            if (g.out.containsKey(m.key()) && !g.in.containsKey(m.key())) {
                g.roots.add(m);
            }
        }
        return g;
    }

    private static final String PUBLISHER = "org.springframework.context.ApplicationEventPublisher";
    private static final String EVENT_LISTENER = "org.springframework.context.event.EventListener";
    private static final String TX_LISTENER = "org.springframework.transaction.event.TransactionalEventListener";

    /**
     * Spring's event dispatch, which is not a call in the code: {@code publisher.publishEvent(new OrderPlaced(…))}
     * reaches every {@code @EventListener} whose parameter type the event fits. Synchronous listeners run in the
     * publisher's thread (its MDC and span); {@code @Async} ones on another thread, through the TaskDecorator.
     * A {@code @TransactionalEventListener} runs when the transaction commits (AFTER_COMMIT by default), after the
     * publisher's scopes may have closed: not part of the publisher's flow, unless its phase is BEFORE_COMMIT.
     */
    private void events(CodeIndex index) {
        List<MethodInfo> listeners = index.methods().stream()
                .filter(l -> l.hasBody() && !l.type().getParameterTypes().isEmpty()
                        && l.decl().getLeadingAnnotations().stream().anyMatch(x -> Annotations.is(x, EVENT_LISTENER)
                        || Annotations.is(x, TX_LISTENER) && Annotations.rawAttribute(x, "phase").orElse("").contains("BEFORE_COMMIT")))
                .toList();
        if (listeners.isEmpty()) {
            return;
        }
        for (MethodInfo m : index.methods()) {
            for (CallSite site : m.facts().calls) {
                if (!site.type().getName().equals("publishEvent") || !(site.tree() instanceof J.MethodInvocation mi)
                        || !TypeUtils.isAssignableTo(PUBLISHER, site.type().getDeclaringType())) {
                    continue;
                }
                List<Expression> args = mi.getArguments().stream().filter(a -> !(a instanceof J.Empty)).toList();
                JavaType event = args.isEmpty() ? null : args.getFirst().getType();
                if (event == null || event instanceof JavaType.Unknown) {
                    continue;
                }
                int forwarded = args.getFirst() instanceof J.Identifier id ? parameterIndex(m, id.getSimpleName()) : -1;
                if (forwarded >= 0) {
                    // #341: a wrapper (publish(Event e) { publisher.publishEvent(e); }) passes on what its callers give
                    // it: each caller publishes the type of its own argument, not the wrapper's parameter type
                    boolean any = false;
                    for (Edge call : new ArrayList<>(in(m))) {
                        if (call.site().tree() instanceof J.MethodInvocation ci) {
                            List<Expression> given = ci.getArguments().stream().filter(a -> !(a instanceof J.Empty)).toList();
                            if (given.size() > forwarded && given.get(forwarded).getType() != null
                                    && !(given.get(forwarded).getType() instanceof JavaType.Unknown)) {
                                dispatch(call.from(), call.site(), given.get(forwarded).getType(), listeners);
                                any = true;
                            }
                        }
                    }
                    if (any) {
                        continue;
                    }
                }
                dispatch(m, site, event, listeners);
            }
        }
    }

    /** The edges from {@code m} to every listener the {@code event} type fits. */
    private void dispatch(MethodInfo m, CallSite site, JavaType event, List<MethodInfo> listeners) {
        List<MethodInfo> targets = listeners.stream().filter(l -> TypeUtils.isAssignableTo(
                Types.erasure(l.type().getParameterTypes().getFirst()), event)).toList();
        for (MethodInfo t : targets) {
            Async async = t.hasAnnotation("org.springframework.scheduling.annotation.Async") ? Async.MANAGED : Async.NONE;
            Edge e = new Edge(m, t, site, targets.size() > 1, async);
            out.computeIfAbsent(m.key(), k -> new ArrayList<>()).add(e);
            in.computeIfAbsent(t.key(), k -> new ArrayList<>()).add(e);
            edgeCount++;
        }
    }

    /** The index of {@code m}'s parameter so named; -1 if none. */
    private static int parameterIndex(MethodInfo m, String name) {
        int i = 0;
        for (var p : m.decl().getParameters()) {
            if (p instanceof J.VariableDeclarations vd) {
                if (vd.getVariables().stream().anyMatch(v -> v.getSimpleName().equals(name))) {
                    return i;
                }
                i++;
            }
        }
        return -1;
    }

    public List<Edge> out(MethodInfo m) {
        return out.getOrDefault(m.key(), List.of());
    }

    /** Methods that call others and that nothing in the analysed code calls: where unknown flows start. */
    public List<MethodInfo> roots() {
        return roots;
    }

    public List<Edge> in(MethodInfo m) {
        return in.getOrDefault(m.key(), List.of());
    }

    public int edgeCount() {
        return edgeCount;
    }

    public int ambiguousSites() {
        return ambiguousSites;
    }
}

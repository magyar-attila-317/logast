package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class AuditAsyncRules extends AuditSupport {
    AuditAsyncRules(AuditSupport.State state) {
        super(state);
    }


    // ---- the actor on another thread (#92 item 3) -----------------------------------------------

    /**
     * AUDIT_ACTOR_LOST_ASYNC (report): the audit record takes the acting user from the security context, read on a
     * thread the request handed work to (an {@code @Async} method, an executor, {@code CompletableFuture.*Async}).
     * "By default, SecurityContextHolder uses a ThreadLocal" (Spring Security reference, Servlet Authentication
     * Architecture), and "when work is done on a new Thread, the SecurityContext is lost" (Concurrency Support): the
     * record names no one, or whoever last ran on a pooled thread. Not reported when the context travels: a
     * DelegatingSecurityContext* executor or runnable, a TaskDecorator that copies it, or Micrometer context
     * propagation with Spring Security's SecurityContextHolderThreadLocalAccessor (6.5+) on the classpath and a
     * propagating decorator or executor in use. Reading the user before the hop and passing it on is fine.
     */
    void actorLostAsync() {
        if (securityContextTravels()) {
            return;
        }
        for (AuditCall c : auditCalls()) {
            if (noUser(c.m())) {
                continue;
            }
            boolean emitterReads = ctx.a.index.resolve(c.mi().getMethodType()).stream().anyMatch(t -> selfActor().contains(t.key()));
            String hop;
            if (c.async()) {
                // the audit call itself is the task: only a read inside it happens on the other thread
                hop = emitterReads || readsHere(c, true) ? "the task " + c.m().label() + " hands to an executor" : null;
            } else {
                hop = emitterReads || readsHere(c, false) ? offThread(c.m()) : null;
            }
            if (hop == null || ctx.ignored(c.m().file(), c.line(), RuleCatalog.AUDIT_ACTOR_LOST_ASYNC)) {
                continue;
            }
            ctx.orderNth(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC, c.m(), c.line(), "audit-actor-async")
                    .title("The audit record " + c.mi().getSimpleName() + "(…) in " + c.m().label() + " reads the acting user from "
                            + "the security context on another thread (" + hop + "): Spring Security keeps it per thread, so "
                            + "the record names no one, or the user who last ran on that pooled thread")
                    .suggestion("Read the user on the request thread and pass it along (a parameter of the async method or "
                            + "task), or let the context travel: DelegatingSecurityContextAsyncTaskExecutor / "
                            + "DelegatingSecurityContextExecutor around the executor. MODE_INHERITABLETHREADLOCAL only "
                            + "reaches threads the request creates, not pooled ones.")
                    .basis("the audit call is " + recognised(c.mi()))
                    .doneWhen("the actor is read before the hand-over and passed in, or a DelegatingSecurityContext* "
                            + "executor / runnable (or a TaskDecorator copying the SecurityContext) is used");
        }
    }

    /** The audit call's own arguments read the security context in its method (inline, if {@code inline}). */
    private boolean readsHere(AuditCall c, boolean inline) {
        for (Expression a : args(c)) {
            for (ValueTrace.Source s : ctx.values().sources(a, c.m())) {
                if (s.in() != c.m()) {
                    continue;   // read by a caller and passed in: on the caller's thread
                }
                boolean read = readsSecurityContext(s.value().printTrimmed()) || s.value() instanceof J.MethodInvocation call
                        && call.getMethodType() != null && ctx.a.index.resolve(call.getMethodType()).stream()
                        .anyMatch(t -> selfActor().contains(t.key()));
                if (read && (!inline || Pos.start(s.value()) >= Pos.start(c.mi()) && Pos.end(s.value()) <= Pos.end(c.mi()))) {
                    return true;
                }
            }
        }
        return false;
    }

    /** How the method is reached on another thread (a same-thread chain from an async hand-over); null if never. */
    private String offThread(MethodInfo m) {
        Deque<Map.Entry<MethodInfo, Integer>> todo = new ArrayDeque<>(List.of(Map.entry(m, 0)));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            var e = todo.poll();
            if (!seen.add(e.getKey().key()) || e.getValue() > 4) {
                continue;
            }
            for (var edge : ctx.a.graph.in(e.getKey())) {
                if (edge.async() != dev.logast.graph.CallGraph.Async.NONE) {
                    return edge.to().hasAnnotation("org.springframework.scheduling.annotation.Async")
                            ? "@Async " + edge.to().label() + ", called from " + edge.from().label()
                            : edge.from().label() + " runs " + edge.to().label() + " on an executor";
                }
                todo.add(Map.entry(edge.from(), e.getValue() + 1));
            }
        }
        return null;
    }

    /** The SecurityContext is carried to other threads somewhere in the service. */
    private boolean securityContextTravels() {
        var probe = ctx.a.project.probe();
        boolean propagationLibrary = probe.hasClass("org.springframework.security.core.context.SecurityContextHolderThreadLocalAccessor")
                && probe.hasClass("io.micrometer.context.ContextSnapshot");
        boolean logastSupport = probe.hasClass("dev.logast.support.ContextPropagation");
        for (ClassInfo c : ctx.a.index.classes()) {
            String text = c.file().text();
            if (text.contains("DelegatingSecurityContext")
                    || TypeUtils.isAssignableTo("org.springframework.core.task.TaskDecorator", c.type()) && readsSecurityContext(text)
                    || propagationLibrary && (logastSupport || c.fqn().startsWith(ctx.a.supportPackage + ".")
                    || text.contains("ContextPropagatingTaskDecorator") || text.contains("ContextSnapshot"))) {
                return true;
            }
        }
        return false;
    }
}

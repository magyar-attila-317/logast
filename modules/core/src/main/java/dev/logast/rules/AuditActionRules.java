package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.graph.Types;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import dev.logast.policy.Policy;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;

import java.util.*;

final class AuditActionRules extends AuditSupport {
    AuditActionRules(AuditSupport.State state) {
        super(state);
    }


    // ---- auditable actions ----------------------------------------------------------------------

    void missing() {
        if (cfg.actions().isEmpty()) {
            return;
        }
        Set<String> emitting = new HashSet<>();
        for (MethodInfo m : ctx.a.index.methods()) {
            if (m.decl().getBody() != null && emits(m)) {
                emitting.add(m.key());
            }
        }
        Set<String> terms = new HashSet<>();
        ctx.policy.terms().forEach(t -> terms.add(t.toLowerCase(Locale.ROOT)));
        for (Entrypoint ep : ctx.a.entrypoints) {
            if (!write(ep)) {
                continue;
            }
            Policy.AuditAction action = cfg.actions().stream().filter(a -> matches(a, ep, terms)).findFirst().orElse(null);
            if (action == null) {
                continue;
            }
            if (ctx.a.paths.reachableFrom(ep).stream().anyMatch(emitting::contains)) {
                if (ctx.enabled(RuleCatalog.AUDIT_FAILURES_UNRECORDED) && !failuresAudited(ep, emitting)) {
                    failuresUnrecorded(ep, action);
                }
                continue;
            }
            MethodInfo m = ep.method();
            if (!ctx.enabled(RuleCatalog.AUDIT_MISSING) || ctx.ignored(m.file(), m.line(), RuleCatalog.AUDIT_MISSING)) {
                continue;
            }
            ctx.order(RuleCatalog.AUDIT_MISSING, m, m.line(), "audit")
                    .title(ep.label() + " is an auditable action (" + describe(action) + ") but records no audit event: "
                            + "who did what to which record is only in the logs, if at all")
                    .suggestion("Record an audit event on the success path with actor, tenant and the affected id"
                            + (cfg.emitters().isEmpty() ? "" : " (" + String.join(", ", cfg.emitters()) + ")")
                            + "; or mark it // logast:ignore AUDIT_MISSING if it is not auditable.")
                    .doneWhen("an audit call is reachable from it")
                    .context(ctx.context(m, dev.logast.parse.Pos.start(m.decl()), Text.oneLine(ep.label(), 160), null));
        }
    }

    /**
     * AUDIT_FAILURES_UNRECORDED (report): the action records an audit event, but only on its success path. A rejected
     * or failed attempt (denied, invalid, an error halfway) leaves no record, and those are what an audit is for.
     */
    private void failuresUnrecorded(Entrypoint ep, Policy.AuditAction action) {
        MethodInfo m = ep.method();
        if (ctx.ignored(m.file(), m.line(), RuleCatalog.AUDIT_FAILURES_UNRECORDED)) {
            return;
        }
        ctx.order(RuleCatalog.AUDIT_FAILURES_UNRECORDED, m, m.line(), "audit-failures")
                .title(ep.label() + " records an audit event only when it succeeds: a rejected or failed attempt leaves no "
                        + "record (" + describe(action) + ")")
                .suggestion("Record the attempt's outcome either way: an audit call in a catch (with the failure) or in a "
                        + "finally (with the outcome), or record the attempt before the work starts.")
                .doneWhen("an audit call it reaches sits in a catch or finally block, or comes before the other work");
    }

    /**
     * Failed attempts are recorded, or there is no failure to miss: some audit call reachable from the action sits in a
     * catch or finally block, or no audit call comes after other work (the audit call is the action, or comes first).
     */
    private boolean failuresAudited(Entrypoint ep, Set<String> emitting) {
        boolean afterWork = false;
        for (String key : ctx.a.paths.reachableFrom(ep)) {
            MethodInfo m = ctx.a.index.method(key);
            if (m == null || !emitting.contains(key) || m.decl().getBody() == null) {
                continue;
            }
            boolean[] found = {false};
            boolean[] work = {false};
            boolean[] auditAfterWork = {false};
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    if (emitter(mi)) {
                        // its own arguments (principal.getName(), order.getId()) are part of the record, not work (#50)
                        if (inCatchOrFinally()) {
                            found[0] = true;
                        } else if (work[0]) {
                            auditAfterWork[0] = true;
                        }
                        return mi;
                    }
                    J.MethodInvocation r = super.visitMethodInvocation(mi, p);   // arguments first: they run before the call
                    if (!logger(mi) && !support(mi)) {
                        work[0] = true;
                    }
                    return r;
                }

                private static Object enclosingTree(org.openrewrite.Cursor c) {
                    for (org.openrewrite.Cursor p = c.getParent(); p != null; p = p.getParent()) {
                        if (p.getValue() instanceof org.openrewrite.Tree t) {
                            return t;
                        }
                    }
                    return null;
                }

                private boolean inCatchOrFinally() {
                    for (org.openrewrite.Cursor c = getCursor(); c != null; c = c.getParent()) {
                        if (c.getValue() instanceof J.Try.Catch) {
                            return true;
                        }
                        // the finally block's direct cursor parent is the JLeftPadded around it, not the J.Try (#85)
                        if (c.getValue() instanceof J.Block b && enclosingTree(c) instanceof J.Try t && t.getFinally() == b) {
                            return true;
                        }
                    }
                    return false;
                }
            }.visit(m.decl().getBody(), 0, new org.openrewrite.Cursor(new org.openrewrite.Cursor(null, org.openrewrite.Cursor.ROOT_VALUE), m.decl()));
            if (found[0]) {
                return true;
            }
            afterWork |= auditAfterWork[0];
        }
        return !afterWork;
    }

    /** logast's own support code (MdcScope, ObservedContext, Outcomes) and metrics catalogs: not the action's work. */
    private static final Set<String> SUPPORT_NAMES = Set.of("MdcScope", "ObservedContext", "Outcomes", "ContextExecutors", "AfterCommit");

    private boolean support(J.MethodInvocation mi) {
        if (mi.getMethodType() == null) {
            // the starter not on logast's classpath (dependency mode): its calls are recognised by name
            for (org.openrewrite.java.tree.Expression e = mi; e instanceof J.MethodInvocation call; e = call.getSelect()) {
                if (call.getSelect() instanceof J.Identifier id && SUPPORT_NAMES.contains(id.getSimpleName())) {
                    return true;
                }
            }
            return false;
        }
        String owner = Types.owner(mi);
        dev.logast.model.ClassInfo c = ctx.a.index.clazz(owner);
        return owner.startsWith(ctx.a.supportPackage + ".") || owner.startsWith(ctx.policy.support().packageName() + ".")
                || c != null && c.file().text().contains(CatalogRules.MARKER);
    }

    /** Reads are not audited by default; every other entrypoint kind changes something. */
    private static boolean write(Entrypoint ep) {
        return switch (ep.kind()) {
            case HTTP -> !(ep.label().startsWith("GET ") || ep.label().startsWith("HEAD ") || ep.label().startsWith("OPTIONS "));
            case SCHEDULED, MAIN, BATCH, STEP -> false;
            default -> true;
        };
    }

    private static String describe(Policy.AuditAction a) {
        return a.http() != null ? a.http() : a.method() != null ? "method " + a.method() : "term " + a.term();
    }

    /** The method calls an audit emitter. */
    private boolean emits(MethodInfo m) {
        boolean[] found = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                if (!found[0] && emitter(mi)) {
                    found[0] = true;
                }
                return found[0] ? mi : super.visitMethodInvocation(mi, p);
            }
        }.visit(m.decl().getBody(), 0);
        return found[0];
    }
}

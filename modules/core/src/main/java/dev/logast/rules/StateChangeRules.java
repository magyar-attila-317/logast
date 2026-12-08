package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Level;
import dev.logast.model.MethodInfo;
import dev.logast.orders.Edit;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
final class StateChangeRules extends CoverageSupport {
    StateChangeRules(RuleContext ctx, Map<String, int[]> parts) {
        super(ctx, parts);
    }

    private static final Set<String> REPO_WRITES = Set.of("save", "saveAll", "saveAndFlush", "saveAllAndFlush", "delete",
            "deleteById", "deleteAll", "deleteAllById", "deleteAllInBatch");
    private static final Set<String> EM_WRITES = Set.of("persist", "merge", "remove");

    // ---- STATE_CHANGE_UNLOGGED ------------------------------------------------------------------

    /**
     * #318: every caller path to {@code m} logs at INFO or above: a caller's own line, or a started line this scan
     * plans for an entrypoint. A method nothing calls (an entrypoint) has no such context.
     */
    private boolean flowLogs(MethodInfo m, int depth, Set<String> seen) {
        if (depth > 6 || !seen.add(m.key())) {
            return false;
        }
        List<dev.logast.graph.CallGraph.Edge> callers = ctx.a.graph.in(m).stream().filter(e -> e.async() == dev.logast.graph.CallGraph.Async.NONE).toList();
        if (callers.isEmpty()) {
            return false;
        }
        for (dev.logast.graph.CallGraph.Edge e : callers) {
            MethodInfo c = e.from();
            boolean own = c.facts().logs.stream().anyMatch(l -> l.inCatch() == null && l.level().compareTo(Level.INFO) >= 0)
                    || ctx.entry.silent().contains(c.key());
            if (!own && !flowLogs(c, depth + 1, seen)) {
                return false;
            }
        }
        return true;
    }

    /** Whether the call sits in a loop of the method (for, for-each, while, do). */
    private static boolean inLoop(MethodInfo m, J.MethodInvocation call) {
        boolean[] found = {false};
        int at = Pos.start(call);
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Lambda visitLambda(J.Lambda l, Integer p) {
                return l;
            }

            @Override
            public Statement visitStatement(Statement s, Integer p) {
                if ((s instanceof J.ForEachLoop || s instanceof J.ForLoop || s instanceof J.WhileLoop || s instanceof J.DoWhileLoop)
                        && at >= Pos.start(s) && at < Pos.end(s)) {
                    found[0] = true;
                }
                return super.visitStatement(s, p);
            }
        }.visit(m.decl().getBody(), 0);
        return found[0];
    }



    void stateChange(MethodInfo m) {
        J.MethodInvocation mi = firstWrite(m);
        if (mi == null) {
            return;
        }
        // #285: INFO only where every path to it is known to be quiet; else DEBUG
        String level = ctx.policy.levels().addedInfo(ctx.busiestRate(m)) ? "info" : "debug";
        boolean logged = logsAlready(m);
        // E1: a write per loop item gets no line per item: the loop's summary (BATCH_SUMMARY_MISSING) counts them
        if (!logged && inLoop(m, mi)) {
            return;
        }
        count("stateChanges", logged);
        int line = Pos.line(mi.getName());
        if (logged || !ctx.enabled(RuleCatalog.STATE_CHANGE_UNLOGGED) || ctx.ignored(m.file(), line, RuleCatalog.STATE_CHANGE_UNLOGGED)) {
            return;
        }
        JavaEdits.LoggerPlan logger = ctx.logger(m);
        J stmt = enclosingStatement(m, mi);
        if (logger.name() == null || stmt == null) {
            return;
        }
        SourceFileInfo f = m.file();
        String text = f.text();
        List<String[]> values = new ArrayList<>();
        Expression arg = mi.getArguments().isEmpty() || mi.getArguments().getFirst() instanceof J.Empty ? null : mi.getArguments().getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.STATE_CHANGE_UNLOGGED, m, line, "state")
                .title(m.label() + " " + mi.getSimpleName() + "s data but logs nothing: the change leaves no trace in the logs")
                .context(ctx.context(m, Pos.start(stmt), Text.oneLine(stmt.printTrimmed(), 160), "MSG"));
        b.edits(logger.edits());
        if (stmt instanceof J.Return ret && ret.getExpression() == mi) {
            if (arg != null) {
                values.addAll(identity(arg, null));
            }
            insertBeforeReturn(b, m, ret, values, logger.name(), level, "{{MSG}}");
        } else if (stmt instanceof J.Return ret) {
            // #284: the write inside a larger return expression (save(x).getId(), map(save(x))): a line after the
            // return never runs. Captured into a local first, when nothing in the expression runs before it
            if (!evaluatedFirst(ret.getExpression(), mi)) {
                ctx.drop(b);
                return;
            }
            String saved = EntrypointRules.unique("saved", ctx.taken(m, Pos.start(ret)));
            if (arg != null) {
                values.addAll(identity(arg, saved));
            }
            String indent = Text.indentAt(text, Pos.start(ret));
            b.edit(Edit.insert(f.relPath(), JavaEdits.statementLines(text, ret)[0], indent + "var " + saved + " = " + src(f, mi) + ";\n"
                    + indent + logLine(logger.name(), level, "{{MSG}}", values) + "\n"));
            b.edit(Edit.replace(f.relPath(), Pos.start(mi), Pos.end(mi), saved));
        } else if (stmt instanceof J.Throw) {
            ctx.drop(b);   // a line after a throw never runs; before it, it would say the change happened
            return;
        } else {
            String subject = stmt instanceof J.VariableDeclarations vd ? vd.getVariables().getFirst().getSimpleName() : null;
            if (arg != null) {
                values.addAll(identity(arg, subject));
            }
            int[] lines = JavaEdits.statementLines(text, stmt);
            b.edit(Edit.insert(f.relPath(), lines[1], Text.indentAt(text, Pos.start(stmt)) + logLine(logger.name(), level, "{{MSG}}", values) + "\n"));
        }
        String changed = changed(mi, arg);   // #231: written when nobody writes a text
        b.slot("MSG", slot("What changed, in domain terms, e.g. 'Order cancelled' or 'Shift closed'",
                values.stream().map(v -> v[0]).toList(), null).withGenerated(changed));
    }

    /** The first repository or EntityManager write in the method's own body (not in its lambdas), or null. */
    private static J.MethodInvocation firstWrite(MethodInfo m) {
        J.MethodInvocation[] write = {null};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Lambda visitLambda(J.Lambda l, Integer p) {
                return l;
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                JavaType.Method mt = mi.getMethodType();
                if (write[0] == null && mt != null && (REPO_WRITES.contains(mt.getName())
                        && TypeUtils.isAssignableTo("org.springframework.data.repository.Repository", mt.getDeclaringType())
                        || EM_WRITES.contains(mt.getName()) && TypeUtils.isAssignableTo("jakarta.persistence.EntityManager", mt.getDeclaringType()))) {
                    write[0] = mi;
                }
                return super.visitMethodInvocation(mi, p);
            }
        }.visit(m.decl().getBody(), 0);
        return write[0];
    }

    /**
     * E1: any line at DEBUG or above is its line: a line this rule added at INFO and the levels step lowered (a loop, a
     * busy path) must not bring the rule back, or each pass adds another. #318: the flow around it already says what
     * happened (every path to it logs at INFO): the write adds nothing of its own.
     */
    private boolean logsAlready(MethodInfo m) {
        return m.facts().logs.stream().anyMatch(l -> l.level().compareTo(Level.DEBUG) >= 0) || flowLogs(m, 0, new HashSet<>());
    }

    /**
     * #231: "Owner saved", "Pets saved", "Order deleted": the entity written (the argument's type, a collection's
     * element type, else the repository's name without "Repository") and the verb's past tense. Null without an entity.
     */
    private String changed(J.MethodInvocation mi, Expression arg) {
        String name = mi.getSimpleName();
        String verb = name.startsWith("save") || name.equals("persist") ? "saved" : name.equals("merge") ? "updated"
                : name.startsWith("delete") || name.equals("remove") ? "deleted" : null;
        if (verb == null) {
            return null;
        }
        boolean many = name.contains("All");
        String entity = null;
        JavaType t = arg == null ? null : arg.getType();
        if (t instanceof JavaType.Parameterized pt && TypeUtils.isAssignableTo("java.lang.Iterable", pt) && pt.getTypeParameters().size() == 1) {
            t = pt.getTypeParameters().getFirst();
            many = true;
        }
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        if (fq != null && !name.endsWith("ById") && ctx.a.index.clazz(fq.getFullyQualifiedName()) != null) {
            entity = fq.getClassName().substring(fq.getClassName().lastIndexOf('.') + 1);
        } else if (mi.getMethodType() != null && !name.equals("merge") && !name.equals("persist") && !name.equals("remove")) {
            String repo = mi.getMethodType().getDeclaringType().getClassName();
            repo = repo.substring(repo.lastIndexOf('.') + 1);
            String base = repo.replaceAll("(Repository|Repo|Dao|DAO)$", "");
            entity = base.equals(repo) || base.isEmpty() ? null : base;
        }
        if (entity == null) {
            return null;
        }
        // "MenuCategoryEntity" names the table row: "Menu categories saved", not "Menu category entitys saved" (#307)
        String bare = entity.replaceAll("(JpaEntity|Entity|Record|Model)$", "");
        String words = Wording.words(bare.isEmpty() ? entity : bare);
        return Wording.capital((many ? plural(words) : words) + " " + verb);
    }

    /** "category" → "categories", "box" → "boxes", "order" → "orders", "items" stays. */
    static String plural(String words) {
        if (words.endsWith("s")) {
            return words;
        }
        if (words.matches(".*[^aeiou]y")) {
            return words.substring(0, words.length() - 1) + "ies";
        }
        if (words.matches(".*(x|ch|sh)")) {
            return words + "es";
        }
        return words + "s";
    }

    /** The values that identify what was written: an entity's id, a collection's size, or the id passed in. */
    private List<String[]> identity(Expression arg, String savedVar) {
        JavaType t = arg.getType();
        if (TypeUtils.isAssignableTo("java.util.Collection", t)) {
            // a collection a call returns (deleteAll(repo.findByOrder(o))): calling it again in the log line would run the
            // query once more, even at DEBUG, and after the delete it finds nothing: no count then (C1)
            if (!(arg instanceof J.Identifier || arg instanceof J.FieldAccess fa && fa.getTarget() instanceof J.Identifier)) {
                return List.of();
            }
            return List.<String[]>of(new String[]{key(DomainValues.countKey(name(arg))), src(arg) + ".size()"});
        }
        Optional<String> reg = ctx.domain.keyOf(arg);
        if (reg.isPresent()) {
            return List.<String[]>of(new String[]{ctx.policy.logKey(reg.get()), src(arg)});
        }
        // the entity's id, read from the saved variable, the variable passed in, or the variable a call is made on
        // (save(invoice.markSent()) -> invoice.id()): never by calling the argument expression again
        String holder = savedVar != null ? savedVar : arg instanceof J.Identifier id ? id.getSimpleName()
                : arg instanceof J.MethodInvocation mi && mi.getSelect() instanceof J.Identifier sel
                && TypeUtils.isOfType(sel.getType(), t) ? sel.getSimpleName() : null;
        if (holder != null && TypeUtils.asFullyQualified(t) != null && ctx.a.index.clazz(TypeUtils.asFullyQualified(t).getFullyQualifiedName()) != null) {
            String[] id = idOf(t, holder);
            return id == null ? List.of() : List.<String[]>of(id);
        }
        if (t instanceof JavaType.Primitive || TypeUtils.isString(t) || TypeUtils.isAssignableTo("java.util.UUID", t)
                || TypeUtils.isAssignableTo("java.lang.Number", t)) {
            String d = DomainValues.derivedKey(arg);
            return d == null ? List.of() : List.<String[]>of(new String[]{key(d), src(arg)});
        }
        return List.of();
    }

    /**
     * #284: {@code call} is the first thing {@code expr} evaluates, so it can move into a local before the statement
     * without changing what runs when: every tree between them is a method call (it is in that call's receiver chain,
     * or an argument after receivers and arguments that call nothing), a cast or parentheses. A conditional, a lambda,
     * an operator or an earlier call keeps it where it is.
     */
    static boolean evaluatedFirst(Expression expr, J.MethodInvocation call) {
        if (expr == call) {
            return true;
        }
        if (expr instanceof J.Parentheses<?> par && par.getTree() instanceof Expression inner) {
            return evaluatedFirst(inner, call);
        }
        if (expr instanceof J.TypeCast cast) {
            return evaluatedFirst(cast.getExpression(), call);
        }
        if (!(expr instanceof J.MethodInvocation outer) || !contains(outer, call)) {
            return false;
        }
        if (outer.getSelect() != null && contains(outer.getSelect(), call)) {
            return evaluatedFirst(outer.getSelect(), call);
        }
        if (outer.getSelect() != null && callsSomething(outer.getSelect())) {
            return false;
        }
        for (Expression a : outer.getArguments()) {
            if (contains(a, call)) {
                return evaluatedFirst(a, call);
            }
            if (callsSomething(a)) {
                return false;
            }
        }
        return false;
    }

    private static boolean callsSomething(J tree) {
        boolean[] found = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                found[0] = true;
                return mi;
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass nc, Integer p) {
                found[0] = true;
                return nc;
            }
        }.visit(tree, 0);
        return found[0];
    }

    /** The statement (a direct child of a block) that contains {@code tree}. */
    static J enclosingStatement(MethodInfo m, J tree) {
        J[] found = {null};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Block visitBlock(J.Block b, Integer p) {
                for (Statement s : b.getStatements()) {
                    if (found[0] == null && Pos.start(s) <= Pos.start(tree) && Pos.end(tree) <= Pos.end(s)
                            && !(s instanceof J.Block) && !(s instanceof J.If) && !(s instanceof J.Try)
                            && !(s instanceof J.ForEachLoop) && !(s instanceof J.ForLoop) && !(s instanceof J.WhileLoop)) {
                        found[0] = s;
                    }
                }
                return super.visitBlock(b, p);
            }
        }.visit(m.decl().getBody(), 0);
        return found[0];
    }
}

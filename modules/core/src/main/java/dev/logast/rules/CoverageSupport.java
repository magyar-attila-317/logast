package dev.logast.rules;

import dev.logast.model.Level;
import dev.logast.model.LogCall;
import dev.logast.model.MethodInfo;
import dev.logast.orders.Edit;
import dev.logast.orders.Slot;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
/** What the log coverage rules share: the rule context, the coverage counts, reading a method's log lines and results. */
abstract class CoverageSupport {

    final RuleContext ctx;
    /** The log coverage's counts per part (covered, total), shared by the parts' classes. */
    final Map<String, int[]> parts;

    CoverageSupport(RuleContext ctx, Map<String, int[]> parts) {
        this.ctx = ctx;
        this.parts = parts;
    }

    static boolean countResult(MethodInfo m) {
        JavaType r = m.type().getReturnType();
        return r == JavaType.Primitive.Int || r == JavaType.Primitive.Long || TypeUtils.isOfClassType(r, "java.lang.Integer")
                || TypeUtils.isOfClassType(r, "java.lang.Long");
    }

    void count(String part, boolean covered) {
        int[] c = parts.computeIfAbsent(part, k -> new int[2]);
        c[1]++;
        if (covered) {
            c[0]++;
        }
    }

    boolean logsAtInfo(Set<String> methodKeys) {
        return methodKeys.stream().map(ctx.a.index::method).filter(Objects::nonNull)
                .anyMatch(x -> x.facts().logs.stream().anyMatch(l -> l.level().compareTo(Level.INFO) >= 0));
    }

    /**
     * Lifecycle lines recognised by their role, not their words: an INFO+ log that is the first statement of the
     * method's (innermost) body is its "started" line; one that is the last statement, also inside
     * {@code AfterCommit.log(() -> ...)}, is its "completed" line. A person may reword a generated line freely; the
     * rule that added it still sees it there and does not add another.
     */
    static Set<String> roles(MethodInfo m) {
        Set<String> out = new HashSet<>();
        if (m.decl().getBody() == null) {
            return out;
        }
        List<Statement> stmts = innermost(m.decl().getBody()).getStatements();
        if (stmts.size() < 2) {
            return out;   // a lone line is first and last at once: its wording decides
        }
        // simple declarations before the line do no work yet: List<String> errors = new ArrayList<>(); int count = 0;
        Statement opening = stmts.stream().filter(s -> !setupOnly(s)).findFirst().orElse(stmts.getFirst());
        if (infoLogIn(m, opening)) {
            out.add("started");
        }
        Statement last = stmts.getLast();
        if (last instanceof J.Return && stmts.size() > 1) {
            last = stmts.get(stmts.size() - 2);   // the line before the final return
        }
        if (last != stmts.getFirst() && infoLogIn(m, last)) {
            out.add("completed");
        }
        return out;
    }

    /** A local declaration without work: no initializer, a literal, null, a variable, or a constructor without arguments. */
    static boolean setupOnly(Statement s) {
        if (!(s instanceof J.VariableDeclarations vd)) {
            return false;
        }
        return vd.getVariables().stream().allMatch(v -> {
            var init = v.getInitializer();
            return init == null || init instanceof J.Literal || init instanceof J.Identifier
                    || init instanceof J.NewClass n && n.getBody() == null
                    && (n.getArguments() == null || n.getArguments().stream().allMatch(a -> a instanceof J.Empty));
        });
    }

    /** The statement is an INFO+ log call (directly, or the line inside an AfterCommit.log lambda), not in a catch. */
    static boolean infoLogIn(MethodInfo m, Statement s) {
        if (!(s instanceof J.MethodInvocation)) {
            return false;
        }
        int from = Pos.start(s);
        int to = Pos.end(s);
        return m.facts().logs.stream().anyMatch(lc -> lc.inCatch() == null && lc.level().compareTo(Level.INFO) >= 0
                && Pos.start(lc.call()) >= from && Pos.end(lc.call()) <= to);
    }

    String event(LogCall lc) {
        String text = MessageTemplate.text(lc.template());
        if (text == null) {
            return null;
        }
        String plain = MessageTemplate.compliantKeys(text) != null ? MessageTemplate.compliantBase(text) : MessageTemplate.stripPlaceholders(text);
        return ctx.phrasing.eventOf(plain);
    }

    /**
     * The variable to count a loop's items with. A loop over a call ({@code for (Order o : repository.findAll())}) gets
     * the call extracted first ({@code var orders = repository.findAll();}): calling it again to log would run it twice.
     */
    String counted(OrderBuilder b, MethodInfo m, J.ForEachLoop loop) {
        Expression it = loop.getControl().getIterable();
        SourceFileInfo f = m.file();
        if (it instanceof J.Identifier || it instanceof J.FieldAccess) {
            return src(f, it);
        }
        String loopVar = loop.getControl().getVariable() instanceof J.VariableDeclarations vd
                ? vd.getVariables().getFirst().getSimpleName() : "item";
        String var = EntrypointRules.unique(DomainValues.singular(loopVar) + "s", ctx.taken(m, Pos.start(loop)));
        String text = f.text();
        int lineStart = Text.lineStart(text, Pos.start(loop));
        b.edit(Edit.insert(f.relPath(), lineStart, Text.indentAt(text, Pos.start(loop)) + "var " + var + " = " + src(f, it) + ";\n"));
        b.edit(Edit.replace(f.relPath(), Pos.start(it), Pos.end(it), var));
        return var;
    }

    /** {@code return expr;} → {@code var result = expr; log..(result); return result;} (or log the plain variable). */
    void insertBeforeReturn(OrderBuilder b, MethodInfo m, J.Return ret, List<String[]> values, String logger, String level,
                                    String slotRef) {
        SourceFileInfo f = m.file();
        String text = f.text();
        Expression e = ret.getExpression();
        String indent = Text.indentAt(text, Pos.start(ret));
        int[] lines = JavaEdits.statementLines(text, ret);
        String var;
        String prefix = "";
        if (e instanceof J.Identifier id) {
            var = id.getSimpleName();
        } else {
            var = EntrypointRules.unique("result", ctx.taken(m, Pos.start(ret)));
            prefix = indent + "var " + var + " = " + src(f, e) + ";\n";
        }
        String[] value = resultValue(e, var);
        List<String[]> all = new ArrayList<>(values);
        if (value != null) {
            all.add(value);
        }
        String replacement = prefix + indent + logLine(logger, level, slotRef, all) + "\n" + indent + "return " + var + ";\n";
        b.edit(Edit.replace(f.relPath(), lines[0], lines[1], replacement));
        values.clear();
        values.addAll(all);
    }

    /** What to log about a returned value: a collection's size, a number, a boolean or a string; objects only by id. */
    String[] resultValue(Expression e, String var) {
        JavaType t = e.getType();
        String base = e instanceof J.MethodInvocation mi ? mi.getSimpleName().replaceFirst("^(get|find|load|fetch|read|calculate|compute|build)", "")
                : e instanceof J.Identifier id ? id.getSimpleName() : "result";
        // #334: a write returning how many rows it touched (repo.deleteStaleThings(cutoff)) is named by what it did
        java.util.regex.Matcher write = java.util.regex.Pattern.compile("^(delete|remove|purge|evict|expire|archive|update|insert|mark|reset|clean|cleanup)(?:[A-Z]\\w*)?$")
                .matcher(e instanceof J.MethodInvocation call ? call.getSimpleName() : "");
        if (write.matches() && (t instanceof JavaType.Primitive || TypeUtils.isAssignableTo("java.lang.Number", t))) {
            String verb = write.group(1);
            String done = switch (verb) {
                case "reset" -> "reset";
                case "clean", "cleanup" -> "cleaned";
                default -> verb.endsWith("e") ? verb + "d" : verb + "ed";
            };
            return new String[]{key(done), var};
        }
        base = base.isEmpty() ? "result" : Text.lowerFirst(base);
        if (t == null) {
            return null;
        }
        if (TypeUtils.isAssignableTo("java.util.Collection", t) || TypeUtils.isAssignableTo("java.util.Map", t)) {
            return new String[]{key(DomainValues.countKey(base)), var + ".size()"};
        }
        if (t instanceof JavaType.Primitive || TypeUtils.isAssignableTo("java.lang.Number", t) || TypeUtils.isString(t)
                || TypeUtils.isOfClassType(t, "java.lang.Boolean")) {
            return new String[]{key(base), var};
        }
        return idOf(t, var);   // an entity / record: its id
    }

    /** {key, expression} for the id of a project type held in {@code holder}: getId()/id()/getUuid()/uuid(), record components too. */
    String[] idOf(JavaType t, String holder) {
        JavaType.FullyQualified fq = TypeUtils.asFullyQualified(t);
        var c = fq == null ? null : ctx.a.index.clazz(fq.getFullyQualifiedName());
        if (c == null) {
            return null;
        }
        String accessor = null;
        for (Statement s : c.decl().getBody().getStatements()) {
            if (s instanceof J.MethodDeclaration md && Set.of("getId", "id", "getUuid", "uuid").contains(md.getSimpleName())
                    && md.getParameters().stream().allMatch(p -> p instanceof J.Empty)) {
                accessor = md.getSimpleName();
            }
        }
        if (accessor == null && c.decl().getKind() == J.ClassDeclaration.Kind.Type.Record && c.decl().getPrimaryConstructor() != null) {
            for (Statement p : c.decl().getPrimaryConstructor()) {
                if (p instanceof J.VariableDeclarations vd) {
                    for (var v : vd.getVariables()) {
                        if (Set.of("id", "uuid").contains(v.getSimpleName())) {
                            accessor = v.getSimpleName();
                        }
                    }
                }
            }
        }
        return accessor == null ? null : new String[]{key(Text.lowerFirst(fq.getClassName()) + "Id"), holder + "." + accessor + "()"};
    }

    String logLine(String logger, String level, String slotRef, List<String[]> values) {
        return logger + "." + level + "(\"" + slotRef + "\"" + String.join("", values.stream().map(v -> ", " + v[1]).toList()) + "{{ARGS}});";
    }

    Slot slot(String describe, List<String> keys, String event) {
        String pattern = event == null ? null : ctx.phrasing.canonicalOf(event);
        return new Slot(describe, keys, ctx.glossary.terms(), null, pattern == null ? null : event, pattern);
    }

    static boolean contains(J tree, J part) {
        return Pos.start(tree) <= Pos.start(part) && Pos.end(part) <= Pos.end(tree);
    }

    /** invoiceCount for a List<Invoice>, whatever the variable is called; else from the variable name. */
    static String countKeyFor(Expression collection, String fallbackName) {
        if (collection.getType() instanceof JavaType.Parameterized p && p.getTypeParameters().size() == 1
                && TypeUtils.asFullyQualified(p.getTypeParameters().getFirst()) instanceof JavaType.FullyQualified el
                && !el.getFullyQualifiedName().startsWith("java.")) {
            return Text.lowerFirst(el.getClassName().replaceAll(".*\\.", "")) + "Count";
        }
        return DomainValues.countKey(fallbackName);
    }

    /** A collection held in a variable/field/getter (not a fixed List.of(..) or an enum's values()). */
    static boolean countable(Expression it) {
        if (!TypeUtils.isAssignableTo("java.util.Collection", it.getType())) {
            return false;
        }
        Expression root = it instanceof J.MethodInvocation mi && mi.getSelect() != null ? mi.getSelect() : it;
        if (root instanceof J.Identifier id && id.getFieldType() != null
                && id.getFieldType().hasFlags(org.openrewrite.java.tree.Flag.Static, org.openrewrite.java.tree.Flag.Final)) {
            return false;   // a constant: its size is fixed
        }
        return it instanceof J.Identifier || it instanceof J.FieldAccess
                || it instanceof J.MethodInvocation mi && !Set.of("of", "values", "asList", "copyOf", "allOf").contains(mi.getSimpleName())
                && mi.getArguments().stream().allMatch(a -> a instanceof J.Empty);
    }

    static String name(Expression e) {
        if (e instanceof J.Identifier id) {
            return id.getSimpleName();
        }
        if (e instanceof J.FieldAccess fa) {
            return fa.getSimpleName();
        }
        if (e instanceof J.MethodInvocation mi) {
            String n = mi.getSimpleName().replaceFirst("^(get|find|load|fetch)", "");
            return n.isEmpty() ? "item" : Text.lowerFirst(n);
        }
        return "item";
    }

    String key(String raw) {
        return ctx.policy.logging().style().apply(raw);
    }

    static String src(SourceFileInfo f, J tree) {
        return f.slice(Pos.start(tree), Pos.end(tree));
    }

    static String src(J tree) {
        return tree.printTrimmed();
    }

    /** Inside the scopes logast wraps entrypoints in (MdcScope / ObservedContext), so the line keeps the context. */
    static J.Block innermost(J.Block block) {
        while (true) {
            List<Statement> s = block.getStatements();
            if (s.size() == 1 && s.getFirst() instanceof J.Try t && t.getResources() != null) {
                block = t.getBody();
            } else if (s.size() == 2 && s.getFirst() instanceof J.VariableDeclarations vd
                    && vd.getTypeExpression() != null && vd.getTypeExpression().printTrimmed().endsWith("ObservedContext")
                    && s.get(1) instanceof J.Try t) {
                block = t.getBody();
            } else if (s.size() == 1 && observedLambda(s.getFirst()) != null) {
                block = observedLambda(s.getFirst());   // inside the observation: the started line carries its trace (#15)
            } else {
                return block;
            }
        }
    }

    /** The lambda body of {@code ObservedContext.entrypoint(..)…run(() -> {..})} / {@code return …call(() -> {..})}. */
    private static J.Block observedLambda(Statement s) {
        J.MethodInvocation mi = s instanceof J.Return r && r.getExpression() instanceof J.MethodInvocation call ? call
                : s instanceof J.MethodInvocation call ? call : null;
        if (mi == null || !(mi.getSimpleName().equals("run") || mi.getSimpleName().equals("call")) || mi.getArguments().size() != 1
                || !(mi.getArguments().getFirst() instanceof J.Lambda l) || !(l.getBody() instanceof J.Block body)
                || mi.getSelect() == null || !mi.getSelect().printTrimmed().startsWith("ObservedContext.entrypoint(")) {
            return null;
        }
        return body;
    }
}

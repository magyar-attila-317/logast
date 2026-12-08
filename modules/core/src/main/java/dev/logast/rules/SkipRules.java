package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.MethodInfo;
import dev.logast.orders.Edit;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;

import java.util.*;
final class SkipRules extends CoverageSupport {
    SkipRules(RuleContext ctx, Map<String, int[]> parts) {
        super(ctx, parts);
    }


    // ---- SKIP_UNLOGGED --------------------------------------------------------------------------

    void skips(MethodInfo m, boolean entrypoint) {
        SourceFileInfo f = m.file();
        String text = f.text();
        List<J.If> found = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Lambda visitLambda(J.Lambda l, Integer p) {
                return l;
            }

            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration c, Integer p) {
                return c;
            }

            @Override
            public J.If visitIf(J.If i, Integer p) {
                if (i.getElsePart() == null && earlyReturn(i.getThenPart()) != null) {
                    found.add(i);
                }
                return super.visitIf(i, p);
            }
        }.visit(m.decl().getBody(), 0);
        JavaEdits.LoggerPlan logger = ctx.logger(m);
        int n = 0;
        for (J.If i : found) {
            boolean logged = m.facts().logs.stream().anyMatch(l -> Pos.start(l.call()) >= Pos.start(i.getThenPart())
                    && Pos.start(l.call()) < Pos.end(i.getThenPart()));
            count("skips", logged);
            int line = Pos.line(i);
            if (logged || logger.name() == null || !ctx.enabled(RuleCatalog.SKIP_UNLOGGED) || ctx.ignored(f, line, RuleCatalog.SKIP_UNLOGGED)) {
                continue;
            }
            J.Return ret = earlyReturn(i.getThenPart());
            String level = entrypoint ? "info" : "debug";
            String indentIf = Text.indentAt(text, Pos.start(i));
            String unit = Text.indentUnit(text);
            String log = logLine(logger.name(), level, "{{MSG}}", List.of());
            String retSrc = text.substring(Pos.start(ret), JavaEdits.statementEnd(text, ret));
            OrderBuilder b = ctx.order(RuleCatalog.SKIP_UNLOGGED, m, line, "skip" + n++)
                    .title("'" + Text.oneLine(i.getIfCondition().printTrimmed(), 60) + "' ends " + m.label()
                            + " early without a log: nobody can tell why nothing happened")
                    .context(ctx.context(m, Pos.start(i), Text.oneLine(i.printTrimmed(), 160), "MSG"));
            b.edits(logger.edits());
            J then = i.getThenPart() instanceof J.Block blk ? blk : ret;
            int start = then instanceof J.Block ? Pos.start(then) : Pos.start(ret);
            int end = then instanceof J.Block ? Pos.end(then) : JavaEdits.statementEnd(text, ret);
            b.edit(Edit.replace(f.relPath(), start, end, "{\n" + indentIf + unit + log + "\n" + indentIf + unit + retSrc + "\n" + indentIf + "}"));
            b.slot("MSG", slot("Why " + m.label() + " stops here, in domain terms, e.g. 'Invoice export skipped, no open invoices'",
                    List.of(), "skipped"));
        }
    }

    /** The then-part is just {@code return;} / {@code return <constant or empty value>;} (alone, or in a block). */
    private static J.Return earlyReturn(Statement then) {
        Statement s = then instanceof J.Block b && b.getStatements().size() == 1 ? b.getStatements().getFirst() : then;
        if (!(s instanceof J.Return r)) {
            return null;
        }
        Expression e = r.getExpression();
        boolean trivial = e == null || e instanceof J.Literal || e instanceof J.MethodInvocation mi
                && Set.of("of", "empty", "emptyList", "emptySet", "emptyMap", "none", "noContent", "ok").contains(mi.getSimpleName())
                && mi.getArguments().stream().allMatch(a -> a instanceof J.Empty);
        return trivial ? r : null;
    }
}

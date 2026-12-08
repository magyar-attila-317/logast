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
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
final class BatchSummaryRules extends CoverageSupport {
    BatchSummaryRules(RuleContext ctx, Map<String, int[]> parts) {
        super(ctx, parts);
    }


    /** Methods that read or write outside the process: repositories, HTTP clients, messaging. */
    private final Map<String, Boolean> io = new HashMap<>();
    private static final List<String> IO_TYPES = List.of("org.springframework.data.repository.Repository",
            "jakarta.persistence.EntityManager", "org.springframework.web.client.RestClient", "org.springframework.web.client.RestTemplate",
            "org.springframework.web.reactive.function.client.WebClient", "org.springframework.kafka.core.KafkaTemplate",
            "org.springframework.jms.core.JmsTemplate", "org.springframework.amqp.core.AmqpTemplate", "java.net.http.HttpClient",
            "org.springframework.jdbc.core.JdbcTemplate", "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate");

    private static boolean ioCall(JavaType.Method t) {
        return t != null && IO_TYPES.stream().anyMatch(x -> TypeUtils.isAssignableTo(x, t.getDeclaringType()));
    }

    /** The method does I/O itself or through a method it calls (two levels). */
    private boolean doesIo(MethodInfo m, int depth) {
        Boolean known = io.get(m.key());
        if (known != null) {
            return known;
        }
        boolean r = m.facts().calls.stream().anyMatch(cs -> ioCall(cs.type()))
                || depth > 0 && ctx.a.graph.out(m).stream().anyMatch(e -> doesIo(e.to(), depth - 1));
        if (depth == 2) {
            io.put(m.key(), r);
        }
        return r;
    }

    // ---- BATCH_SUMMARY_MISSING ------------------------------------------------------------------

    void loops(MethodInfo m) {
        SourceFileInfo f = m.file();
        String text = f.text();
        Set<String> project = new HashSet<>();
        m.facts().calls.forEach(cs -> {
            if (cs.type() != null && ctx.a.index.clazz(cs.type().getDeclaringType().getFullyQualifiedName()) != null
                    && !cs.type().getName().matches("(get|is|has|to)[A-Z].*")) {
                project.add(cs.line() + ":" + cs.type().getName());
            }
        });
        List<J.ForEachLoop> found = new ArrayList<>();
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Lambda visitLambda(J.Lambda l, Integer p) {
                return l;
            }

            @Override
            public J.ForEachLoop visitForEachLoop(J.ForEachLoop l, Integer p) {
                found.add(l);
                return l;   // the outer loop is the batch; inner loops are its details
            }
        }.visit(m.decl().getBody(), 0);
        JavaEdits.LoggerPlan logger = ctx.logger(m);
        int n = 0;
        for (J.ForEachLoop loop : found) {
            Expression it = loop.getControl().getIterable();
            if (!countable(it)) {
                continue;
            }
            int from = Pos.line(loop);
            int to = Pos.line(loop) + (int) loop.printTrimmed().lines().count();
            // work = I/O per item: a repository/HTTP/messaging call in the loop, or a project method that does one
            boolean work = m.facts().calls.stream().anyMatch(cs -> cs.line() >= from && cs.line() <= to && (ioCall(cs.type())
                    || cs.type() != null && project.contains(cs.line() + ":" + cs.type().getName())
                    && ctx.a.index.resolve(cs.type()).stream().anyMatch(t -> doesIo(t, 2))));
            if (!work) {
                continue;
            }
            int end = Pos.end(loop);
            boolean summarized = m.facts().logs.stream().anyMatch(l -> Pos.start(l.call()) > end && l.level().compareTo(Level.INFO) >= 0);
            count("loops", summarized);
            if (summarized || logger.name() == null || !ctx.enabled(RuleCatalog.BATCH_SUMMARY_MISSING) || ctx.ignored(f, from, RuleCatalog.BATCH_SUMMARY_MISSING)) {
                continue;
            }
            int[] lines = JavaEdits.statementLines(text, loop);
            OrderBuilder b = ctx.order(RuleCatalog.BATCH_SUMMARY_MISSING, m, from, "loop" + n++)
                    .title("Loop over '" + Text.oneLine(it.printTrimmed(), 40) + "' in " + m.label()
                            + " has no summary line: how many items were handled, and with what result?")
                    .context(ctx.context(m, lines[1], Text.oneLine(loop.printTrimmed(), 160), "MSG"));
            b.edits(logger.edits());
            String counted = counted(b, m, loop);
            List<String[]> values = List.<String[]>of(new String[]{key(countKeyFor(it, counted)), counted + ".size()"});
            b.edit(Edit.insert(f.relPath(), lines[1], Text.indentAt(text, Pos.start(loop)) + logLine(logger.name(), "info", "{{MSG}}", values) + "\n"));
            b.slot("MSG", slot("Summary after processing the items, e.g. 'Invoice export completed' (add counters such as failed "
                    + "items with \"args\")", values.stream().map(v -> v[0]).toList(), "completed"));
        }
    }
}

package dev.logast.cli;

import dev.logast.Analysis;
import dev.logast.Explainer;
import dev.logast.Logast;
import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Ansi;
import dev.logast.orders.ScanResult;
import dev.logast.orders.WorkOrder;
import dev.logast.policy.Policy;
import dev.logast.rules.Rules;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

/**
 * `logast explain` and its topics (mdc, lifecycle, metrics, queries, policy, rules), with the old top-level names that
 * still work (hidden; each says its new one).
 */
final class ExplainCmds {
    private ExplainCmds() {
    }

    @Command(name = "explain", description = "Call tree below entrypoints with log / MDC / async markers and order ids; "
            + "topics: mdc <key>, lifecycle, metrics, queries, policy, rules",
            subcommands = {ExplainMdc.class, ExplainLifecycle.class, ExplainMetrics.class, ExplainQueries.class,
                    ExplainPolicy.class, ExplainRules.class})
    static class Explain extends Main.Common implements Callable<Integer> {
        @Option(names = "--entrypoint", description = "Entrypoint label or method filter; omit to list entrypoints")
        String entrypoint;
        @Option(names = "--depth", defaultValue = "12")
        int depth;

        @Override
        public Integer call() {
            Analysis a = Logast.analyse(root(), classpath(), policy()).withTraffic(dev.logast.Traffic.load(root(), traffic));
            if (entrypoint == null) {
                System.out.print(new Explainer(a, Map.of()).listEntrypoints());
                return 0;
            }
            ScanResult r = Rules.scan(a);
            Map<String, List<String>> byMethod = new HashMap<>();
            Map<String, String> keyByLabel = new HashMap<>();
            a.index.methods().forEach(m -> keyByLabel.put(m.label(), m.key()));
            for (WorkOrder o : r.orders()) {
                if (o.method() != null && keyByLabel.containsKey(o.method())) {
                    byMethod.computeIfAbsent(keyByLabel.get(o.method()), k -> new ArrayList<>()).add(o.id());
                }
            }
            System.out.print(new Explainer(a, byMethod).explain(entrypoint, depth));
            return 0;
        }
    }

    /** #125: the one stderr line an old command name prints before it runs; stdout stays as it was. */
    static void moved(String old, String now) {
        Out.progress("`logast " + old + "` is now `logast " + now + "` (this name goes in a later release)");
    }

    @Command(name = "metrics", description = "What the service measures and what it does not: exporters, service/version "
            + "identity, the metric (and tag values) covering each entrypoint, meters in code, and outcomes the logs report "
            + "that no metric counts (also in .logast/reports/metrics.md after every scan and apply)")
    static class ExplainMetrics extends Main.Common implements Callable<Integer> {
        @Option(names = "--format", defaultValue = "map", description = "map (default) | json (the same, for tools and LLMs) | table (meters only)")
        String format;

        @Override
        public Integer call() throws IOException {
            Analysis a = Logast.analyse(root(), classpath(), policy()).withTraffic(dev.logast.Traffic.load(root(), traffic));
            System.out.print(Reports.metrics(a, format));
            return 0;
        }
    }

    @Command(name = "metrics", hidden = true, description = "Now `logast explain metrics`")
    static class MetricsCmd extends ExplainMetrics {
        @Override
        public Integer call() throws IOException {
            moved("metrics", "explain metrics");
            return super.call();
        }
    }

    @Command(name = "queries", description = "Ready-made queries for the service's metrics and logs: PromQL, NRQL and "
            + "Splunk SPL per entrypoint, business outcome and MDC key (also in .logast/reports/queries.md after every scan "
            + "and apply; backends and the Splunk index: queries: in logast.yaml)")
    static class ExplainQueries extends Main.Common implements Callable<Integer> {
        @Override
        public Integer call() {
            Analysis a = Logast.analyse(root(), classpath(), policy());
            dev.logast.queries.QueryWriter.Result r = Reports.queries(a);
            System.out.print(r.text());
            r.hints().forEach(Out::warn);
            return 0;
        }
    }

    @Command(name = "queries", hidden = true, description = "Now `logast explain queries`: writes <root>/.logast/reports/queries.md")
    static class QueriesCmd extends Main.Common implements Callable<Integer> {
        @Option(names = "--stdout", description = "Print the queries instead of writing .logast/reports/queries.md")
        boolean stdout;

        @Override
        public Integer call() throws IOException {
            moved("queries", "explain queries");
            Analysis a = Logast.analyse(root(), classpath(), policy());
            dev.logast.queries.QueryWriter.Result r = Reports.queries(a);
            if (stdout) {
                System.out.print(r.text());
                return 0;
            }
            Path file = root().resolve(dev.logast.LogastDir.QUERIES);
            Files.createDirectories(file.getParent());
            Files.writeString(file, r.text());
            System.out.println("queries: " + r.summary() + " in " + root().relativize(file));
            r.hints().forEach(h -> Out.warn(h));
            return 0;
        }
    }

    @Command(name = "mdc", description = "Why an MDC key is (or is not) scoped where it is: every method that logs it, "
            + "the decision and the reason. `explain mdc <key>` or `explain mdc <root> <key>`")
    static class ExplainMdc extends Main.Common implements Callable<Integer> {
        @CommandLine.Parameters(index = "1", arity = "0..1", description = "MDC key, e.g. pledgeId")
        String key;

        /** One argument is the key, in the current folder; two are root and key. */
        void resolveArguments() {
            if (key == null) {
                key = root.toString();
                root = Path.of(".");
            }
        }

        @Override
        public Integer call() throws IOException {
            resolveArguments();
            Analysis a = Logast.analyse(root(), classpath(), policy());
            List<dev.logast.rules.RepeatedValueRules.Decision> ds = Rules.run(a).mdcDecisions().stream()
                    .filter(d -> d.key().equals(key)).distinct().toList();   // one per method and outcome
            // scopes already in the code (e.g. after an apply): where, and whether the key arrives in MDC there anyway
            List<String> existing = new ArrayList<>();
            for (var m : a.index.methods()) {
                for (var op : m.facts().mdc) {
                    if (key.equals(op.key()) && (op.kind() == dev.logast.model.MdcOp.Kind.PUT_CLOSEABLE || op.kind() == dev.logast.model.MdcOp.Kind.PUT)) {
                        boolean onEntry = a.paths.mdcAtEntry(m).contains(key);
                        int callers = (int) a.graph.in(m).stream().map(e -> e.from().key()).distinct().count();
                        String via = a.graph.in(m).stream().map(e -> e.from().label()).distinct().limit(4)
                                .reduce((x, y) -> x + ", " + y).orElse("");
                        existing.add("  " + m.label() + Ansi.dim("  " + m.file().relPath() + ":" + dev.logast.parse.Pos.line(op.call()))
                                + "\n    " + (onEntry ? Ansi.yellow("already in MDC on entry: a nested scope (callers: " + via + ")")
                                : a.entrypoints.stream().anyMatch(ep -> ep.method().key().equals(m.key())) ? "the start of a flow (an entrypoint)"
                                : callers == 0 ? "not in MDC on entry; logast sees no caller of this method (an unresolved call?)"
                                : "not in MDC on entry " + (callers == 1 ? "(caller: " : "on every path (callers: ") + via + ")"));
                    }
                }
            }
            if (!existing.isEmpty()) {
                System.out.println(Ansi.bold("scopes in the code now (" + existing.size() + ")"));
                existing.forEach(System.out::println);
            }
            if (ds.isEmpty()) {
                System.out.println(existing.isEmpty()
                        ? "No method logs or scopes " + key + " (or it is not a vocabulary key). `logast vocabulary .` lists the keys."
                        : "No log line mentions " + key + " any more: nothing left to decide.");
                return 0;
            }
            Map<String, List<dev.logast.rules.RepeatedValueRules.Decision>> byOutcome = new TreeMap<>();
            ds.forEach(d -> byOutcome.computeIfAbsent(d.outcome(), x -> new ArrayList<>()).add(d));
            for (var e : byOutcome.entrySet()) {
                System.out.println(Ansi.bold(e.getKey()) + " (" + e.getValue().size() + ")");
                e.getValue().forEach(d -> System.out.println("  " + d.method() + Ansi.dim("  " + d.location()) + "\n    " + d.reason()));
            }
            return 0;
        }
    }

    @Command(name = "why", hidden = true, description = "Now `logast explain mdc`")
    static class WhyCmd extends ExplainMdc {
        @Override
        public Integer call() throws IOException {
            moved("why", "explain mdc");
            return super.call();
        }
    }

    @Command(name = "lifecycle", description = "Every flow's lifecycle lines: kind, which lines exist, who owns the start and "
            + "the outcome, and what logast will add; plus implementation families that log unevenly (also in "
            + ".logast/reports/lifecycle.txt after every scan and apply)")
    static class ExplainLifecycle extends Main.Common implements Callable<Integer> {
        @Override
        public Integer call() {
            Analysis a = Logast.analyse(root(), classpath(), policy());
            System.out.print(Reports.lifecycle(a, Rules.run(a).lifecycle()));
            return 0;
        }
    }

    @Command(name = "lifecycle", hidden = true, description = "Now `logast explain lifecycle`")
    static class LifecycleCmd extends ExplainLifecycle {
        @Override
        public Integer call() {
            moved("lifecycle", "explain lifecycle");
            return super.call();
        }
    }

    @Command(name = "rules", description = "List rule ids with their packs")
    static class ExplainRules implements Callable<Integer> {
        @Override
        public Integer call() {
            RuleCatalog.all().forEach(r -> System.out.printf("%-26s %s%n", r, String.join(",", new TreeSet<>(RuleCatalog.packsOf(r)))));
            return 0;
        }
    }

    @Command(name = "rules", hidden = true, description = "Now `logast explain rules`")
    static class RulesCmd extends ExplainRules {
        @Override
        public Integer call() {
            moved("rules", "explain rules");
            return super.call();
        }
    }

    @Command(name = "policy", description = "Print the effective policy (all layers merged) and its overrides")
    static class ExplainPolicy extends Main.Common implements Callable<Integer> {
        @Option(names = "--check", description = "For CI: check the policy against the code (names that match nothing, "
                + "unknown ids in logast:ignore comments) instead of printing it. Exit 0: fine; 1: warnings; 2: errors")
        boolean check;

        @Override
        public Integer call() throws IOException {
            if (check) {
                Policy p;
                try {
                    p = policy();   // load-time errors (unknown packs, rule ids, regexes, …) throw here
                } catch (IllegalArgumentException e) {
                    Out.warn(e.getMessage());
                    return 2;
                }
                Analysis a = Logast.analyse(root(), classpath(), p);
                List<String> warnings = new ArrayList<>(p.warnings());
                warnings.addAll(dev.logast.rules.PolicyUsage.warnings(a));
                warnings.forEach(w -> System.out.println("warning: " + w));
                System.out.println(warnings.isEmpty() ? "policy ok" : warnings.size() + " warning(s)");
                return warnings.isEmpty() ? 0 : 1;
            }
            System.out.println(new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                    .setSerializationInclusion(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                    .writeValueAsString(policy()));
            return 0;
        }
    }

    @Command(name = "policy", hidden = true, description = "Now `logast explain policy`")
    static class PolicyCmd extends ExplainPolicy {
        @Override
        public Integer call() throws IOException {
            moved("policy", "explain policy");
            return super.call();
        }
    }
}

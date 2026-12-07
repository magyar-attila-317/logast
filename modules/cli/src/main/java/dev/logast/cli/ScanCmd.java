package dev.logast.cli;

import static dev.logast.cli.Main.*;
import dev.logast.Logast;
import dev.logast.orders.Ansi;
import dev.logast.orders.CompactFormat;
import dev.logast.orders.OrderJson;
import dev.logast.orders.ScanResult;
import dev.logast.orders.WorkOrder;
import dev.logast.policy.Policy;
import dev.logast.rules.Rules;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

// scope INHERIT: every subcommand gets -h/--help and -V/--version too (#94); its own description is kept

@Command(name = "scan", description = "Analyse the project and write work orders to <root>/.logast/reports/orders.json")
class ScanCmd extends Common implements Callable<Integer> {
    @Option(names = "--format", description = "human (default in a terminal: grouped, one line per finding) | compact "
            + "(default otherwise: every order in full, for an LLM) | json | summary | sarif | github (GitHub Actions annotations) | fills-template")
    String format;
    @Option(names = "--rule", split = ",", description = "Only orders fixing these rules (comma-separated or repeated)")
    List<String> rules = new ArrayList<>();
    @Option(names = "--entrypoint", description = "Only orders on a path from an entrypoint containing this text")
    String entrypoint;
    @Option(names = "--severity", defaultValue = "low", description = "Minimum severity: low | medium | high")
    String severity;
    @Option(names = "--limit", description = "Print at most N orders")
    Integer limit;
    @Option(names = "--out", description = "Full JSON output (default: <root>/.logast/reports/orders.json)")
    Path out;
    @Option(names = "--fail-on", description = "Exit with 2 when an order of this severity or higher exists (CI); "
            + "with 4 when the analysis is incomplete (files not parsed, no classpath)")
    String failOn;
    @Option(names = "--baseline", description = "Only report orders not in this baseline (default file: <root>/.logast/baseline.json)",
            arity = "0..1", fallbackValue = "")
    String baseline;
    @Option(names = "--update-baseline", description = "Write the current orders as the new baseline and exit")
    boolean updateBaseline;
    @Option(names = "--since", description = "Only orders on lines changed since this git ref (e.g. origin/main)")
    String since;

    @Override
    public Integer call() throws IOException {
        List<String> unknown = rules.stream().filter(id -> !Rules.all().contains(id)).toList();
        if (!unknown.isEmpty()) {
            unknown.forEach(id -> Out.warn("--rule " + id + ": unknown rule id"
                    + dev.logast.policy.PolicyValidator.didYouMean(id, Rules.all()) + " (`logast explain rules` lists them)"));
            return 2;
        }
        if (format == null) {
            // a person at a terminal gets the grouped view, unless they asked for one rule or path: then every detail (#107)
            format = Out.terminal() && rules.isEmpty() && entrypoint == null ? "human" : "compact";
        }
        Policy policy = policy();
        ScanResult r;
        try (Out.Progress p = new Out.Progress("analysing the code (parsing dominates: about 30 s for 2,000 files)")) {
            r = Logast.scan(root(), classpath(), policy, traffic);
        }
        FleetScans.snapshot(root(), r, Logast.lastAnalysis, policy);   // #124: a fleet member reports to its fleet
        String olderJdk = dev.logast.JavaTarget.warning(root());   // #5
        if (olderJdk != null) {
            Out.warn(olderJdk);
        }
        // #56: names in the policy and ignore comments that match nothing (also: logast explain policy . --check)
        dev.logast.rules.PolicyUsage.warnings(Logast.lastAnalysis).forEach(w -> Out.warn("policy: " + w));
        if (policyFile == null) {   // #113: entries an extended company.yaml now defines
            dev.logast.VocabularyPrune.check(root()).lines(root.toString()).forEach(Out::warn);
        }
        dev.logast.Traffic t = Logast.lastAnalysis.traffic;
        if (t.known()) {
            java.util.Set<String> labels = new java.util.TreeSet<>();
            Logast.lastAnalysis.entrypoints.forEach(ep -> labels.add(ep.label()));
            List<String> unmatched = t.labels().stream().filter(l -> !labels.contains(l)).toList();
            long covered = labels.stream().filter(l -> t.perDay(l) != null).count();
            Out.progress("traffic (" + t.source() + "): " + covered + " of " + labels.size() + " entrypoints have rates"
                    + (unmatched.isEmpty() ? "" : "; labels matching no entrypoint (check spelling with `logast explain`): " + unmatched));
        }
        List<dev.logast.LogLedger.Entry> ledger = null;
        Path target = out != null ? out : root().resolve(dev.logast.LogastDir.ORDERS);
        Files.createDirectories(target.toAbsolutePath().getParent());
        OrderJson.MAPPER.writeValue(target.toFile(), r);
        dev.logast.apply.FillsFile.Update fu = null;
        dev.logast.apply.FillsFile.Update mu = null;
        if (out == null) {
            // their state is part of the "waiting on you" block (#101)
            fu = dev.logast.apply.FillsFile.update(root(), r.orders(), ranRule(), true, policy.logging().wordingQueue());
            mu = dev.logast.apply.MetricsFile.update(root(), r.orders(), ranRule(), true);
            if (policy.packSelected("logging")) {   // the logging pack's account of every log call (#72, as #88)
                ledger = Logast.lastAnalysis.ledger.write(root(), Logast.lastAnalysis, r.orders(), Map.of());
            }
            dev.logast.apply.FindingComments.update(root(), Logast.lastAnalysis, r.orders());
            Reports.write(root(), Logast.lastAnalysis, Rules.lastLifecycle);   // #125
        }

        Path baselineFile = baseline == null || baseline.isEmpty() ? root().resolve(dev.logast.LogastDir.BASELINE) : Path.of(baseline);
        if (updateBaseline) {
            // what was not analysed is not in the baseline: a later complete scan reports it all as new (#55)
            r.stats().gaps().forEach(g -> Out.warn("analysis incomplete: " + g + "; the baseline does not cover it"));
            dev.logast.orders.Baseline.of(r).write(baselineFile);
            Out.step("baseline", r.orders().size() + " findings recorded in " + baselineFile + "; CI now fails only on new ones");
            return 0;
        }
        List<WorkOrder> candidates = r.orders();
        String scope = "";
        if (baseline != null) {
            if (!Files.exists(baselineFile)) {
                Out.warn("no baseline at " + baselineFile + " (create it with --update-baseline)");
                return 3;
            }
            dev.logast.orders.Baseline b = dev.logast.orders.Baseline.read(baselineFile);
            String running = dev.logast.orders.Baseline.currentVersion();
            if (b.version() != null && !b.version().equals(running)) {
                Out.warn("baseline recorded by logast " + b.version() + ", this is " + running
                        + ": order ids may differ; re-record it with --update-baseline if findings show up as new");
            }
            candidates = b.newOnly(candidates);
            scope += " new vs baseline (" + b.fixed(r.orders()).size() + " baseline findings fixed since)";
        }
        if (since != null) {
            candidates = dev.logast.orders.GitDiff.since(root(), since).filter(candidates);
            scope += " on lines changed since " + since;
        }
        List<WorkOrder> shown = candidates.stream()
                .filter(o -> rules.isEmpty() || o.fixes().stream().anyMatch(rules::contains))
                .filter(o -> entrypoint == null || o.paths().stream().anyMatch(p -> p.contains(entrypoint)))
                .filter(o -> CompactFormat.atLeast(o, severity))
                .limit(limit == null ? Long.MAX_VALUE : limit)
                .toList();
        if (!scope.isEmpty()) {
            Out.progress("scope:" + scope + ": " + shown.size() + " of " + r.orders().size() + " orders");
        }
        List<String> gaps = r.stats().gaps();
        if (!gaps.isEmpty() && failOn == null && !format.equals("compact") && !format.equals("summary") && !format.equals("human")) {
            gaps.forEach(g -> Out.warn("analysis incomplete: " + g)); // machine formats print no header of their own
        }
        switch (format) {
            case "json" -> System.out.println(OrderJson.MAPPER.writeValueAsString(shown));
            case "sarif" -> System.out.println(OrderJson.MAPPER.writeValueAsString(dev.logast.orders.Sarif.of(shown, gaps)));
            case "github" -> {   // #148: annotations on every plan; the summary when the runner asks for one
                System.out.print(dev.logast.orders.GithubAnnotations.of(shown, gaps));
                String summary = System.getenv("GITHUB_STEP_SUMMARY");
                if (summary != null && !summary.isBlank()) {
                    Files.writeString(Path.of(summary), dev.logast.orders.GithubAnnotations.summary(shown, gaps),
                            java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
                }
            }
            case "fills-template" -> System.out.print(dev.logast.apply.DecisionYaml.MAPPER.writeValueAsString(FillsTemplate.of(shown)));
            case "summary" -> {
                if (!r.stats().coverageComplete()) {
                    Out.warn("coverage incomplete: " + r.stats().files() + " of " + r.stats().discoveredFiles()
                            + " source files analysed " + r.stats().parseErrors().stream().limit(5).toList());
                }
                if (r.stats().noClasspath() || r.stats().unresolvedCalls() > 100) {
                    Out.warn((r.stats().noClasspath() ? "no classpath; " : "") + r.stats().unresolvedCalls()
                            + " unresolved calls: results are incomplete (run `logast classpath`)");
                }
                if (r.stats().logCallsByName() > 0) {
                    Out.warn(loggersByNameLine(r.stats().logCallsByName()));
                }
                dev.logast.Todo todo = dev.logast.Todo.of(root(), r, policy, Logast.lastAnalysis, List.of(), false);
                List<String> places = r.coverage() != null && r.coverage().total() > 0 ? List.of(r.coverage().plainLine()) : List.of();
                printBlocks(appliedEarlier(root()),
                        todo.lines(new dev.logast.Todo.View(null, "logast scan .", fu, mu)),
                        dev.logast.Todo.fixFirst(shown, 8),
                        ledgerLines(ledger, places),
                        dev.logast.Todo.alsoLines(todo.also()));
            }
            case "human" -> System.out.print(dev.logast.orders.HumanFormat.render(r, shown, Logast.lastAnalysis.appPackage, Out.width()));
            default -> {
                System.out.print(CompactFormat.render(r, shown, policy.terms()));
                if (!policy.overrides().isEmpty()) {
                    System.out.println(Ansi.dim("\npolicy overrides (" + policy.overrides().size() + "): "
                            + String.join("; ", policy.overrides().stream().limit(8).toList())));
                }
            }
        }
        if (format.equals("compact") || format.equals("human")) {
            // the listing above is the detail: the footer says what happens next (#101)
            dev.logast.Todo todo = dev.logast.Todo.of(root(), r, policy, Logast.lastAnalysis, List.of(), false);
            printBlocks(appliedEarlier(root()),
                    todo.lines(new dev.logast.Todo.View(null, format.equals("human") ? "the decisions above"
                            : "the REPORT-ONLY orders above", fu, mu)),
                    ledgerLines(ledger, List.of()),
                    dev.logast.Todo.alsoLines(todo.also()));
        }
        if (out == null && (format.equals("compact") || format.equals("human") || format.equals("summary"))) {
            Reports.printWritten();
        }
        if (failOn != null && !gaps.isEmpty()) {
            // a broken analysis finds less: it must not turn a CI gate green (#55)
            gaps.forEach(g -> Out.warn("analysis incomplete: " + g));
            Out.warn("--fail-on: exit 4, the findings above cannot be trusted to be complete");
            return 4;
        }
        if (failOn != null && shown.stream().anyMatch(o -> CompactFormat.atLeast(o, failOn))) {
            return 2;
        }
        return 0;
    }
}

package dev.logast.cli;

import dev.logast.Analysis;
import dev.logast.Explainer;
import dev.logast.Logast;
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

// scope INHERIT: every subcommand gets -h/--help and -V/--version too (#94); its own description is kept
@Command(name = "logast", mixinStandardHelpOptions = true, versionProvider = Main.Version.class, scope = CommandLine.ScopeType.INHERIT,
        description = "Uniform logging, MDC and tracing for Spring Boot services: finds gaps along call paths from "
                + "entrypoints and emits work orders an LLM completes by writing message text only.",
        // #125: the main ones in --help (update too); the advanced ones and the old names (each says its new one) are hidden but keep working
        subcommands = {ApplyCmd.class, ScanCmd.class, Review.class, Verify.class, Main.Explain.class, Fleet.class, GapCmd.class, Init.class,
                Main.ShapeCmd.class, ClasspathCmd.class, Main.TrafficCmd.class, Main.VocabularyCmd.class,
                Main.MetricsCmd.class, Main.QueriesCmd.class, Main.WhyCmd.class, Main.LifecycleCmd.class, Main.PolicyCmd.class,
                Main.RulesCmd.class, Facts.class, ExportCmd.class, McpCmd.class, SupportCmd.class, UpdateCmd.class,
                SchemasCmd.class, CompletionCmd.class})
public final class Main {
    static final class Version implements CommandLine.IVersionProvider {
        @Override
        public String[] getVersion() throws Exception {
            java.util.Properties p = new java.util.Properties();
            try (var in = Main.class.getResourceAsStream("/logast-version.properties")) {
                if (in != null) {
                    p.load(in);
                }
            }
            return new String[]{"logast " + p.getProperty("version", "dev") + " (" + p.getProperty("commit", "unknown") + ")"};
        }
    }

    public static void main(String[] args) {
        Out.detectColor();
        Network.install();   // #361: the proxy and the company CA for every HTTP client
        try {
            System.exit(new CommandLine(new Main()).execute(args));
        } catch (OutOfMemoryError e) {
            System.err.println(outOfMemory(Runtime.getRuntime().maxMemory()));
            System.exit(3);
        }
    }

    /** #276: what a run that ran out of heap says instead of a stack trace (or nothing). */
    static String outOfMemory(long maxBytes) {
        long mb = maxBytes / (1024 * 1024);
        return "logast ran out of memory (" + mb + " MB heap). Give it more: LOGAST_OPTS=-Xmx" + Math.max(2, (mb * 2 + 1023) / 1024)
                + "g logast …, or run fewer packs at a time (--pack logging) or one part of the service (--path 'src/main/java/…/**').";
    }

    private static final Set<String> WARNED = new HashSet<>();

    /** The policy's warnings ({@code PolicyValidator}), each once per run however often the policy is loaded. */
    static void warnOnce(Policy p) {
        p.warnings().stream().filter(WARNED::add).forEach(w -> Out.warn("policy: " + w));
    }

    /** #321: the pipeline steps, for the completion of --until and --skip. */
    static final class StepNames implements Iterable<String> {
        @Override
        public Iterator<String> iterator() {
            return java.util.Arrays.stream(Rules.Step.values()).map(st -> st.name().toLowerCase(java.util.Locale.ROOT)).iterator();
        }
    }

    /** The packs {@code --pack} can select, for its help text: every pack some rule belongs to. */
    static final class PackNames implements Iterable<String> {
        @Override
        public Iterator<String> iterator() {
            return Rules.packs().iterator();
        }
    }

    /**
     * Moves an earlier .logast layout into the current one (#108) and says so in one line; old files left in place get
     * a warning each. Runs before a command reads anything in .logast.
     */
    static void migrate(Path root) {
        dev.logast.LogastDir.Migration m = dev.logast.LogastDir.migrate(root);
        if (m.line() != null) {
            Out.progress(m.line());
        }
        m.warnings().forEach(Out::warn);
    }

    static class Common {
        @Parameters(index = "0", description = "Project root", defaultValue = ".")
        Path root;
        @Option(names = "--classpath-file", description = "Classpath file (default: <root>/.logast/classpath*.txt)")
        Path classpathFile;
        @Option(names = "--policy", description = "Policy YAML (default: <root>/logast.yaml)")
        Path policyFile;
        @Option(names = "--pack", split = ",", completionCandidates = PackNames.class,
                description = "Rule packs to run: ${COMPLETION-CANDIDATES} (default: policy packs)")
        List<String> packs = new ArrayList<>();
        @Option(names = "--traffic", description = "Entrypoint calls/day (YAML 'entrypoints:' or a Prometheus query result; default: <root>/.logast/decisions/traffic.*)")
        Path traffic;

        private boolean migrated;

        /** The project root; the first call moves an earlier .logast layout into the current one (#108). */
        Path root() {
            Path r = root.toAbsolutePath().normalize();
            if (!migrated) {
                migrated = true;
                migrate(r);
            }
            return r;
        }

        Policy policy() {
            Policy p = Logast.policy(root(), policyFile);
            warnOnce(p);
            return packs.isEmpty() ? p : p.withPacks(packs);
        }

        /** Whether a rule ran in this run: every rule, or with --pack only those of the packs named (#275). */
        java.util.function.Predicate<String> ranRule() {
            return packs.isEmpty() ? rule -> true : rule -> rule != null && Rules.packsOf(rule).stream().anyMatch(packs::contains);
        }

        List<Path> classpath() {
            return Logast.classpath(root(), classpathFile);
        }
    }


    @Command(name = "explain", description = "Call tree below entrypoints with log / MDC / async markers and order ids; "
            + "topics: mdc <key>, lifecycle, metrics, queries, policy, rules",
            subcommands = {ExplainMdc.class, ExplainLifecycle.class, ExplainMetrics.class, ExplainQueries.class,
                    ExplainPolicy.class, ExplainRules.class})
    static class Explain extends Common implements Callable<Integer> {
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


    /**
     * #122: the files under {@code root} with uncommitted changes git tracks (staged or not; untracked files, logast's
     * own .logast/ and the files its setup writes, .gitignore and logast.yaml, are left out: init then apply works; #131: so is a file whose content is still what an apply wrote, see {@link #recordApplied}), or null when {@code root} is not in a git work tree or git is missing.
     */
    static List<String> uncommitted(Path root) {
        try {
            Process inside = new ProcessBuilder("git", "rev-parse", "--is-inside-work-tree").directory(root.toFile())
                    .redirectErrorStream(true).start();
            String answer = new String(inside.getInputStream().readAllBytes()).strip();
            if (inside.waitFor() != 0 || !answer.equals("true")) {
                return null;
            }
            // what logast's own setup writes (init and apply's first run: .gitignore, logast.yaml) does not count
            Process status = new ProcessBuilder("git", "status", "--porcelain", "--untracked-files=no", "--", ".", ":(exclude).logast",
                            ":(exclude).gitignore", ":(exclude)logast.yaml", ":(exclude)logast.yml")
                    .directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            List<String> out = new String(status.getInputStream().readAllBytes()).lines()
                    .filter(l -> l.length() > 3).map(l -> l.substring(3)).toList();
            if (status.waitFor() != 0) {
                return null;
            }
            // #131: a file whose content is still what an apply wrote is logast's own change (apply, review, apply again)
            Map<String, String> wrote = appliedState(root);
            if (wrote.isEmpty() || out.isEmpty()) {
                return out;
            }
            Process prefixOf = new ProcessBuilder("git", "rev-parse", "--show-prefix").directory(root.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            String prefix = new String(prefixOf.getInputStream().readAllBytes()).strip();   // git's paths start at the top
            if (prefixOf.waitFor() != 0) {
                return out;
            }
            return out.stream().filter(f -> {
                String rel = f.startsWith(prefix) ? f.substring(prefix.length()) : null;
                return rel == null || !wrote.containsKey(rel) || !wrote.get(rel).equals(sha256(root.resolve(rel)));
            }).toList();
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * #131: records the content each of {@code files} has now (SHA-256, "-" for a file apply deleted), merged into the
     * earlier record: a later apply updates and extends it. {@link #uncommitted} leaves such a file out while it is unchanged.
     */
    static void recordApplied(Path root, java.util.Collection<String> files) throws IOException {
        Map<String, String> state = new java.util.TreeMap<>(appliedState(root));
        for (String f : files) {
            state.put(f, sha256(root.resolve(f)));
        }
        Path file = root.resolve(dev.logast.LogastDir.APPLIED_STATE);
        Files.createDirectories(file.getParent());
        StringBuilder sb = new StringBuilder("# what logast apply wrote (sha-256 of the content after the write); "
                + "while a file still has it, its change is logast's and does not block the next apply\n");
        state.forEach((f, h) -> sb.append(h).append("  ").append(f).append('\n'));
        Files.writeString(file, sb.toString());
    }

    /** #317: the ids of every order an apply made, across runs. */
    static final String APPLIED_ORDERS = ".logast/applied-orders.txt";

    /**
     * #317: the orders earlier applies made: .logast/applied-orders.txt, and the last apply's list
     * (.logast/reports/last-apply.txt, which logast wrote before it kept the list), so hand edits after a 0.5.2 apply
     * count too.
     */
    static Set<String> ordersAppliedEarlier(Path root) {
        Set<String> ids = new java.util.TreeSet<>();
        try {
            Path list = root.resolve(APPLIED_ORDERS);
            if (Files.isRegularFile(list)) {
                Files.readAllLines(list).stream().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).forEach(ids::add);
            }
            Path last = root.resolve(LAST_APPLY);
            if (Files.isRegularFile(last)) {
                for (String line : Files.readAllLines(last)) {
                    if (line.startsWith("applied (")) {
                        java.util.Arrays.stream(line.substring(line.indexOf(':') + 1).trim().split("\\s+"))
                                .filter(t -> !t.isEmpty()).forEach(ids::add);
                    }
                }
            }
        } catch (IOException e) {
            return ids;
        }
        return ids;
    }

    /**
     * #317: a file that differs from the content the last apply wrote into it (applied-state.txt), read once before
     * this run changes anything; a file without a record never counts as changed by hand.
     */
    static java.util.function.Predicate<String> changedSinceApplied(Path root) {
        Map<String, String> wrote = appliedState(root);
        // the whole apply undone (git reset, a revert): no file still has what logast wrote. That is a fresh start, not a
        // person choosing against single fixes: everything applies again (#249)
        boolean undoneAsAWhole = !wrote.isEmpty() && wrote.entrySet().stream()
                .noneMatch(e -> !e.getValue().equals("-") && e.getValue().equals(sha256(root.resolve(e.getKey()))));
        if (undoneAsAWhole) {
            return f -> false;
        }
        Map<String, Boolean> answer = new java.util.HashMap<>();
        return f -> answer.computeIfAbsent(f, k -> wrote.containsKey(k) && !wrote.get(k).equals(sha256(root.resolve(k))));
    }

    static void recordAppliedOrders(Path root, List<String> applied) throws IOException {
        Set<String> ids = new java.util.TreeSet<>(ordersAppliedEarlier(root));
        ids.addAll(applied);
        Path list = root.resolve(APPLIED_ORDERS);
        Files.createDirectories(list.getParent());
        Files.writeString(list, "# every fix logast apply made here (#317): one that is back as an open order was changed back "
                + "by hand, and a later apply leaves it (--redo applies it again)\n" + String.join("\n", ids) + "\n");
    }

    /** #131: file → SHA-256 of the content apply wrote; empty without a record (an earlier logast). */
    static Map<String, String> appliedState(Path root) {
        Path file = root.resolve(dev.logast.LogastDir.APPLIED_STATE);
        Map<String, String> state = new LinkedHashMap<>();
        try {
            if (Files.isRegularFile(file)) {
                for (String line : Files.readAllLines(file)) {
                    int sep = line.indexOf("  ");
                    if (!line.startsWith("#") && sep > 0) {
                        state.put(line.substring(sep + 2), line.substring(0, sep));
                    }
                }
            }
        } catch (IOException e) {
            return Map.of();
        }
        return state;
    }

    /** The SHA-256 of a file's bytes in hex, "-" when it does not exist, "?" when it can't be read. */
    static String sha256(Path p) {
        try {
            if (!Files.isRegularFile(p)) {
                return "-";
            }
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
        } catch (IOException e) {
            return "?";
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Where apply records what it changed, for the "Applied earlier" line of a later scan (#101). */
    static final String LAST_APPLY = dev.logast.LogastDir.LAST_APPLY;

    /** "Applied earlier: 38 changes in 12 files (git diff to review)" when an apply left its record; else nothing. */
    static List<String> appliedEarlier(Path root) {
        try {
            Path f = root.resolve(LAST_APPLY);
            if (!Files.isRegularFile(f)) {
                return List.of();
            }
            String what = Files.readString(f).lines().findFirst().orElse("").strip();   // #126: ids and files follow
            return what.isEmpty() ? List.of() : List.of(Ansi.bold("Applied earlier: ") + what + Ansi.dim(" (git diff to review)"));
        } catch (IOException e) {
            return List.of();
        }
    }

    /** The one coverage line of a run (#72, #101), and the places-that-should-log line when given; nothing without a ledger. */
    static List<String> ledgerLines(List<dev.logast.LogLedger.Entry> ledger, List<String> places) {
        List<String> out = new ArrayList<>();
        if (ledger != null) {
            out.add(dev.logast.LogLedger.line(ledger));
        }
        out.addAll(places);
        return out;
    }

    /** The footer blocks in order, an empty line before each non-empty one. */
    @SafeVarargs
    static void printBlocks(List<String>... blocks) {
        for (List<String> b : blocks) {
            if (!b.isEmpty()) {
                System.out.println();
                b.forEach(System.out::println);
            }
        }
    }

    static String loggersByNameLine(int n) {
        return n + " log call(s) recognised by name only: the logger's type did not resolve, so types around them are "
                + "missing too. Lombok on the classpath? Run `logast classpath .` (or add the Lombok jar to .logast/classpath*.txt).";
    }

    /** Unified diff with the usual colours: file headers bold, hunks cyan, removed red, added green. */
    static String colorDiff(String diff) {
        if (!Ansi.enabled()) {
            return diff;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : diff.split("\n", -1)) {
            String out = line.startsWith("diff --git") || line.startsWith("+++") || line.startsWith("---") ? Ansi.bold(line)
                    : line.startsWith("@@") ? Ansi.cyan(line)
                    : line.startsWith("+") ? Ansi.green(line)
                    : line.startsWith("-") ? Ansi.red(line) : line;
            sb.append(out).append('\n');
        }
        return sb.substring(0, sb.length() - 1);
    }


    @Command(name = "traffic", hidden = true, description = "Write .logast/decisions/traffic.yaml listing every entrypoint (rates empty to fill in; existing values kept)")
    static class TrafficCmd extends Common implements Callable<Integer> {
        @Override
        public Integer call() throws IOException {
            Analysis a = Logast.analyse(root(), classpath(), policy());
            Path file = traffic != null ? traffic : root().resolve(dev.logast.LogastDir.TRAFFIC);
            dev.logast.Traffic existing = (Files.exists(file) ? dev.logast.Traffic.load(root(), file) : dev.logast.Traffic.none())
                    .withSchedules(a.traffic.schedules());
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, dev.logast.Schemas.stamp(file, dev.logast.Traffic.template(a.entrypoints, existing)));
            long filled = a.entrypoints.stream().filter(ep -> existing.perDay(ep.label()) != null).count();
            System.out.println("traffic: " + a.entrypoints.size() + " entrypoints in " + file + " (" + filled + " with rates)");
            return 0;
        }
    }

    @Command(name = "vocabulary", hidden = true, description = "Harvest a draft vocabulary from the code (MDC keys, [k=v] keys in log messages, "
            + "id-like variables) the policy does not cover yet: one term per key as written, hints in comments, to organise and "
            + "paste into logast.yaml")
    static class VocabularyCmd extends Common implements Callable<Integer> {
        @Option(names = "--min-declared", defaultValue = "3",
                description = "Identifiers that are never logged or put in MDC need this many declarations (default 3)")
        int minDeclared;
        @Option(names = "--all", description = "Ignore the current policy: show everything, including terms it already defines")
        boolean all;
        @Option(names = "--central", description = "Folder of the central vocabulary (e.g. ~/.logast): harvest every given "
                + "service into <dir>/" + dev.logast.CentralVocabulary.WORKSHEET + " (evidence + your decisions, kept across runs) "
                + "and publish the decided terms to <dir>/" + dev.logast.CentralVocabulary.COMPANY
                + ". For a named fleet: `logast fleet <name> --vocabulary` (no paths, from the members' snapshots)")
        Path central;
        @Option(names = "--prune", description = "Remove from each service's logast.yaml the vocabulary entries an extended "
                + "policy (company.yaml, also a fleet's: `fleet: <name>`) now defines in full")
        boolean prune;
        @Parameters(index = "1..*", description = "More service roots (with --central or --prune)")
        List<Path> more = new ArrayList<>();

        @Override
        public Integer call() {
            if (central != null || prune) {
                List<Path> roots = new ArrayList<>();
                roots.add(root());
                more.forEach(m -> roots.add(m.toAbsolutePath().normalize()));
                return central != null ? central(roots) : prune(roots);
            }
            if (!more.isEmpty()) {
                Out.warn("vocabulary: more than one root needs --central or --prune");
                return 2;
            }
            Policy p = policy();
            dev.logast.VocabularyHarvest.Result h = dev.logast.VocabularyHarvest.run(root(), all ? null : p, p.logging().style(), minDeclared);
            System.out.print(dev.logast.VocabularyHarvest.yaml(h));
            return 0;
        }

        private int central(List<Path> roots) {
            Path dir = Path.of(central.toString().replaceFirst("^~(?=/|$)", System.getProperty("user.home"))).toAbsolutePath().normalize();
            Map<String, Path> services = new java.util.TreeMap<>();
            for (Path r : roots) {
                String name = r.getFileName().toString();
                for (int i = 2; services.containsKey(name); i++) {
                    name = r.getFileName() + "-" + i;
                }
                services.put(name, r);
            }
            dev.logast.CentralVocabulary.Result r = dev.logast.CentralVocabulary.run(dir, services);
            r.summary().forEach(System.out::println);
            System.out.println("worksheet: " + dir.resolve(dev.logast.CentralVocabulary.WORKSHEET) + " (decide there)");
            System.out.println("company:   " + dir.resolve(dev.logast.CentralVocabulary.COMPANY) + " (" + r.terms()
                    + (r.terms() == 1 ? " term" : " terms") + ", generated)");
            return 0;
        }

        private int prune(List<Path> roots) {
            for (Path r : roots) {
                migrate(r);
                List<dev.logast.VocabularyPrune.Covered> removed = dev.logast.VocabularyPrune.prune(r);
                System.out.println(r.getFileName() + ": " + (removed.isEmpty() ? "nothing to prune"
                        : "removed " + String.join(", ", removed.stream().map(c -> c.term().equals(c.by()) ? c.term()
                        : c.term() + " (" + c.by() + ")").toList())));
                dev.logast.VocabularyPrune.check(r).differs().forEach(d -> System.out.println("  kept " + d.term()
                        + ": differs from " + d.by() + " (" + d.what() + ")"));
            }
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
    static class ExplainMetrics extends Common implements Callable<Integer> {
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
    static class ExplainQueries extends Common implements Callable<Integer> {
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
    static class QueriesCmd extends Common implements Callable<Integer> {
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
    static class ExplainMdc extends Common implements Callable<Integer> {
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
            Rules.scan(a);
            List<dev.logast.rules.RepeatedValueRules.Decision> ds = Rules.lastMdcDecisions.stream()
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

    @Command(name = "shape", hidden = true, description = "Export the code's shape with its own names and words replaced (to send a "
            + "reproduction without the content): <root>/.logast/shape/, mapping back in <root>/.logast/shape-mapping.txt")
    static class ShapeCmd extends Common implements Callable<Integer> {
        @Option(names = "--public-group", split = ",", description = "A library group/package whose names may stay as they "
                + "are, besides the known public ones (Spring, SLF4J, Jakarta, ...); every other library is replaced like the code")
        List<String> publicGroups = new ArrayList<>();

        @Override
        public Integer call() throws IOException {
            List<Path> cp = classpath();
            if (cp.isEmpty()) {
                Out.warn("no classpath (.logast/classpath*.txt): run `logast classpath .` first, or the export misses how "
                        + "Lombok and library calls connect your code");
            }
            Analysis a = Logast.analyse(root(), cp, policy());
            var r = dev.logast.ShapeExport.write(a, root().resolve(".logast/shape"), root().resolve(".logast/shape-mapping.txt"),
                    publicGroups);
            System.out.println("wrote " + r.files() + " files to " + root().relativize(r.dir()) + " (" + r.words() + " words replaced)");
            System.out.println("read it before sending it; the mapping back stays here: " + root().relativize(r.mapping()));
            return 0;
        }
    }

    @Command(name = "lifecycle", description = "Every flow's lifecycle lines: kind, which lines exist, who owns the start and "
            + "the outcome, and what logast will add; plus implementation families that log unevenly (also in "
            + ".logast/reports/lifecycle.txt after every scan and apply)")
    static class ExplainLifecycle extends Common implements Callable<Integer> {
        @Override
        public Integer call() {
            Analysis a = Logast.analyse(root(), classpath(), policy());
            Rules.scan(a);
            System.out.print(Reports.lifecycle(a, Rules.lastLifecycle));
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
            Rules.all().forEach(r -> System.out.printf("%-26s %s%n", r, String.join(",", new TreeSet<>(Rules.packsOf(r)))));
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
    static class ExplainPolicy extends Common implements Callable<Integer> {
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

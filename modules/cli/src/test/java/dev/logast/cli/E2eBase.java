package dev.logast.cli;

import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #397: what every e2e scenario shares (the shard filter, the sample service, the helpers); the scenarios are in E2e*Scenarios. */
abstract class E2eBase {
    /** Shards run in parallel JVMs (#110): the subclasses E2eShard0..7 each run the scenarios whose name hashes to them. */
    static final int SHARDS = 8;

    @org.junit.jupiter.api.BeforeEach
    void onlyThisShardsScenarios(org.junit.jupiter.api.TestInfo info) {
        String name = getClass().getSimpleName();
        int shard = name.startsWith("E2eShard") ? Integer.parseInt(name.substring("E2eShard".length())) : 0;
        org.junit.jupiter.api.Assumptions.assumeTrue(
                Math.floorMod(info.getTestMethod().orElseThrow().getName().hashCode(), SHARDS) == shard, "another shard runs it");
    }

    static final Path BEFORE = Path.of(System.getProperty("logast.e2e.before"));
    static final Path EXPECTED = Path.of(System.getProperty("logast.e2e.expected"));
    /** The fixture's classpath plus Lombok (real services use it): written once per run into a temp file. */
    static final String CLASSPATH = e2eClasspath();
    static final String LOMBOK = System.getProperty("logast.e2e.lombok", "");
    /**
     * e2e/platform compiled: a library the service compiles against but logast never sees (its types stay unresolved
     * in the analysis, as with an internal jar missing from a copied classpath). Only javac gets it.
     */
    static final Path PLATFORM = platformClasses();

    static Path platformClasses() {
        try {
            Path out = Files.createTempDirectory("logast-e2e-platform");
            List<String> args = new ArrayList<>(List.of("-d", out.toString()));
            try (Stream<Path> s = Files.walk(BEFORE.resolveSibling("platform"))) {
                s.filter(p -> p.toString().endsWith(".java")).map(Path::toString).forEach(args::add);
            }
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            int rc = ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new));
            if (rc != 0) {
                throw new IllegalStateException("e2e/platform does not compile:\n" + err);
            }
            return out;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static String e2eClasspath() {
        try {
            List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(System.getProperty("logast.e2e.classpath"))));
            for (String p : System.getProperty("logast.e2e.lombok", "").split(java.io.File.pathSeparator)) {
                if (!p.isBlank()) {
                    lines.add(p);
                }
            }
            Path f = Files.createTempFile("logast-e2e-classpath", ".txt");
            Files.write(f, lines);
            f.toFile().deleteOnExit();
            return f.toString();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
    static final boolean UPDATE = Boolean.getBoolean("logast.e2e.update");
    /** Generated each run or machine-specific: not part of the snapshot. */
    static final Set<String> SKIP = Set.of(".logast/reports/orders.json", ".logast/classpath.txt", ".logast/classpath-root.txt",
            ".logast/applied-state.txt");

    @TempDir
    Path tmp;
    /** The charset javac reads the migrated sources in ({@code options.encoding} of the service). */
    String sourceEncoding = "UTF-8";
    /** Compiled logging-support classes javac gets on top of the classpath (dependency mode: what the starter brings). */
    Path starterClasses;
    /** Jars javac gets on top of the e2e classpath: stand-ins for libraries one scenario needs. */
    Path[] extraClasses = {};

    /** #7: the statements of a Java source that are not observability code ({@link BehaviourCheck}). */
    static List<String> behaviour(String java) {
        return BehaviourCheck.behaviour(java);
    }

    /**
     * e2e/before without logast.yml, in a clean git repo, whose stand-in gradlew writes the classpath (with the starter's
     * classes once the build names it) and the support check's answer.
     */
    Path serviceWithoutSetup(boolean supportResolvable) throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Files.delete(app.resolve("logast.yml"));
        Path gradlew = app.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\nmkdir -p .logast\ncp '" + CLASSPATH + "' .logast/classpath-main.txt\n"
                + "if grep -q logging-support build.gradle.kts; then printf '\\n%s\\n' '" + System.getProperty("logast.e2e.support")
                + "' >> .logast/classpath-main.txt; fi\n"
                + "printf 'resolvable=" + supportResolvable + "\\nversion=" + dev.logast.policy.Policy.Support.releaseVersion()
                + "\\n' > .logast/support-resolvable.txt\n");
        assertThat(gradlew.toFile().setExecutable(true)).isTrue();
        git(app, "init", "--quiet");
        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "before");
        return app;
    }

    /** Runs git in {@code dir} (as a throwaway committer); its output. */
    static String git(Path dir, String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git", "-c", "user.name=e2e", "-c", "user.email=e2e@localhost",
                "-c", "commit.gpgsign=false", "-c", "init.defaultBranch=main"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        try {
            assertThat(p.waitFor()).as(String.join(" ", cmd) + "\n" + out).isZero();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        return out;
    }

    static List<String> idsOf(String yaml) {
        return yaml.lines().filter(l -> l.matches("^[A-Z]{3}-[0-9a-f]+:.*")).map(l -> l.substring(0, l.indexOf(':'))).toList();
    }

    /**
     * Scenarios that snapshot logast's own output in full (#110): the reports, the decision files, OUTPUT.txt and the
     * finding texts. Every other scenario snapshots what logast changes in the service, and its findings as a list.
     */
    static final Set<String> FULL_REPORTS = Set.of("expected", "expected-decided", "expected-decided-off",
            "expected-decided-single", "expected-scan-human", "expected-init", "expected-log-call-coverage");
    /** Report or decision files that are the subject of a scenario that otherwise snapshots only the service. */
    static final Map<String, Set<String>> KEEP = Map.of(
            "expected-retry-settings", Set.of(".logast/decisions/retry.yaml"),
            "expected-retry-coverage", Set.of(".logast/decisions/retry.yaml"),
            "expected-retry-decided", Set.of(".logast/decisions/retry.yaml"),
            "expected-amounts-off", Set.of(".logast/decisions/metrics.yaml"));
    static final java.util.regex.Pattern FINDING = java.util.regex.Pattern.compile(
            "(?m)^[A-Z]{3}-[0-9a-f]{6}\\s+\\S+\\s+(AUTO|NEEDS TEXT|REPORT-ONLY)\\s+(\\S+)\\s+(\\S+:\\d+)");

    /**
     * What a scenario's snapshot holds (#110): everything for {@link #FULL_REPORTS}; else the service's files, the
     * findings as "KIND RULE file:line" (which findings remain and where, not their wording), RULES.txt (the rules
     * applied, brought up by a rescan, also fixed: what RuleLedgerTest counts as firing) and the {@link #KEEP} files.
     * A change of report wording, ids or the .logast layout then touches only the full scenarios.
     */
    static Map<String, String> scoped(String scenario, Map<String, String> files) {
        if (FULL_REPORTS.contains(scenario)) {
            return withoutIds(files);   // #126: the output a person sees
        }
        Set<String> keep = KEEP.getOrDefault(scenario, Set.of());
        Map<String, String> out = new TreeMap<>();
        for (var e : files.entrySet()) {
            String k = e.getKey();
            if (keep.contains(k)) {
                out.put(k, e.getValue());
            } else if (k.equals("FINDINGS.txt")) {
                StringBuilder sb = new StringBuilder();
                java.util.regex.Matcher m = FINDING.matcher(e.getValue());
                while (m.find()) {
                    sb.append(m.group(1)).append(' ').append(m.group(2)).append(' ').append(m.group(3)).append('\n');
                }
                out.put(k, sb.toString());
            } else if (!k.startsWith(".logast/") && !k.equals("OUTPUT.txt")) {
                out.put(k, e.getValue());
            }
        }
        // which rules the migration applied, which a rescan brought up, which a finding also fixes: behaviour, not wording
        SortedSet<String> rules = new TreeSet<>();
        String trace = files.getOrDefault("OUTPUT.txt", "") + "\n" + files.getOrDefault(".logast/reports/apply-trace.txt", "");
        for (String line : trace.lines().map(String::strip).toList()) {
            if (line.startsWith("applied (")) {   // "applied (3): BET-466d72 FMT-0447e4 …": the rule is the id's prefix
                for (java.util.regex.Matcher m = ORDER_ID.matcher(line); m.find(); ) {
                    String rule = dev.logast.rules.OrderBuilder.ruleOfPrefix(m.group(1));
                    if (rule != null) {
                        rules.add("applied " + rule);
                    }
                }
            }
            String what = line.contains("applying [") ? "applied " : line.contains("rescan: new [") ? "rescan " : null;
            for (java.util.regex.Matcher m = TRACED.matcher(line); what != null && m.find(); ) {
                rules.add(what + m.group(1));
            }
        }
        for (java.util.regex.Matcher m = ALSO_FIXES.matcher(files.getOrDefault("FINDINGS.txt", "")); m.find(); ) {
            rules.add("also " + m.group(1));
        }
        if (!rules.isEmpty()) {
            out.put("RULES.txt", String.join("\n", rules) + "\n");
        }
        return out;
    }

    static final java.util.regex.Pattern ORDER_ID = java.util.regex.Pattern.compile("\\b([A-Z]{3})-[0-9a-f]{6}\\b");
    static final java.util.regex.Pattern TRACED = java.util.regex.Pattern.compile("([A-Z][A-Z_]+) [A-Z]{3}-[0-9a-f]{6}");
    static final java.util.regex.Pattern ALSO_FIXES = java.util.regex.Pattern.compile("(?m)^\\s+also fixes: ([A-Z_]+)\\s");

    /** Every file equals the snapshot in {@code expectedDir}; with -Pe2e.update the snapshot is rewritten instead. */
    static void golden(Path expectedDir, Map<String, String> all) throws IOException {
        Map<String, String> actual = scoped(expectedDir.getFileName().toString(), all);
        if (UPDATE) {
            deleteTree(expectedDir);
            for (var e : actual.entrySet()) {
                Path p = expectedDir.resolve(e.getKey());
                Files.createDirectories(p.getParent());
                Files.writeString(p, e.getValue());
            }
            return;
        }
        Map<String, String> expected = files(expectedDir);
        List<String> problems = new ArrayList<>();
        new TreeSet<>(expected.keySet()).stream().filter(k -> !actual.containsKey(k)).forEach(k -> problems.add("missing: " + k));
        new TreeSet<>(actual.keySet()).stream().filter(k -> !expected.containsKey(k)).forEach(k -> problems.add("new file: " + k));
        for (String k : new TreeSet<>(actual.keySet())) {
            if (expected.containsKey(k) && !expected.get(k).equals(actual.get(k))) {
                problems.add(diff(k, expected.get(k), actual.get(k)));
            }
        }
        assertThat(problems).as(expectedDir.getFileName() + " differs (run ./gradlew :cli:test -Pe2e.update if the change is "
                + "intended, then review `git diff e2e`)").isEmpty();
    }

    /**
     * #193: a fleet run's line for a repo, "[k/n] <icon> <name>  <time>  <what happened>"; #206: a long "what happened"
     * goes on under its column on the next lines.
     */
    static java.util.regex.Pattern line(String name, String text) {
        return java.util.regex.Pattern.compile("\\] \\S " + java.util.regex.Pattern.quote(name) + " [^\\n]*"
                + String.join("\\s+", java.util.Arrays.stream(text.split(" +")).map(java.util.regex.Pattern::quote).toList()));
    }

    /**
     * The result must not depend on what else sits on the classpath: class folders switched on an incremental re-parse
     * once, which lost calls through interfaces and base classes in later rounds (scopes in every validator). The
     * service's own compiled classes (a build ran before), and class folders that do not match the sources (a copied
     * classpath), must give exactly the golden files.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "{0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"own compiled classes", "foreign class folder"})
    void classFoldersOnTheClasspathChangeNothing(String variant) throws IOException {
        Path classes = tmp.resolve("classes");
        if (variant.startsWith("own")) {
            Path pre = tmp.resolve("pre");
            copy(BEFORE, pre);
            compile(pre);
            classes = pre.resolve("out");
        } else {
            Files.createDirectories(classes.resolve("other"));
            Files.write(classes.resolve("other/Unrelated.class"), new byte[]{(byte) 0xCA, (byte) 0xFE, (byte) 0xBA, (byte) 0xBE});
        }
        List<String> cp = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        cp.add(classes.toString());
        Path cpFile = tmp.resolve("classpath.txt");
        Files.write(cpFile, cp);
        Map<String, String> actual = migrate(tmp.resolve("app"), cpFile.toString(), app -> {
        });
        // what went wrong on a real service: the checks, reached only through PledgeCheck.validate, lost their caller
        // in later rounds and got scopes of their own although the calculator's scope already covers them
        assertThat(actual.get("src/main/java/com/example/e2e/stipend/PledgeChecks.java"))
                .as("checks called through the interface are covered by the calculator's scope").doesNotContain("MdcScope");
        assertSameAsMain(actual);
    }

    /**
     * The whole process: migrate, then write every message text logast asks for (messages.yaml) and count every outcome
     * (metrics.yaml), then apply once more. Every decision must land, also the ones on lines the texts reword (their
     * ids used to include the message text, so a reworded line lost its decision without a word). Then {@code logast
     * queries} writes .logast/reports/queries.md for what the service now measures (#106). Every file must equal
     * e2e/expected-decided.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "metrics.catalog: {0}")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"per-package", "single", "off"})
    void filledTextsAndMetricDecisionsAllLand(String catalog) throws IOException {
        decided(catalog, app -> {
        });
    }

    /** The .logast of an earlier logast: fills.json and metrics.json as JSON with their "_readme", every other file at the top. */
    static void toEarlierLayout(Path app) throws IOException {
        Path dir = app.resolve(".logast");
        Map<String, String> json = Map.of("decisions/messages.yaml", "fills.json", "decisions/metrics.yaml", "metrics.json");
        for (var e : json.entrySet()) {
            var tree = (com.fasterxml.jackson.databind.node.ObjectNode) dev.logast.apply.DecisionYaml.MAPPER.readTree(dir.resolve(e.getKey()).toFile());
            var old = dev.logast.orders.OrderJson.MAPPER.createObjectNode().put("_readme", "Write the message text for each order ...");
            old.setAll(tree);
            dev.logast.orders.OrderJson.MAPPER.writerWithDefaultPrettyPrinter().writeValue(dir.resolve(e.getValue()).toFile(), old);
            Files.delete(dir.resolve(e.getKey()));
        }
        // metrics.md and lifecycle.txt came with the reports/ folder (#125), behavioural.txt later (#316): an earlier
        // logast never wrote them; tests.txt (#289) and wording-todo.txt (#292) neither
        Set<String> newer = Set.of("metrics.md", "lifecycle.txt", "behavioural.txt", "tests.txt", "wording-todo.txt");
        for (String sub : List.of("decisions", "reports")) {
            try (Stream<Path> s = Files.list(dir.resolve(sub))) {
                for (Path p : s.toList()) {
                    if (newer.contains(p.getFileName().toString())) {
                        Files.delete(p);
                    } else {
                        Files.move(p, dir.resolve(p.getFileName()));
                    }
                }
            }
            Files.delete(dir.resolve(sub));
        }
        assertThat(dir.resolve("traffic.yaml")).exists();
        assertThat(dir.resolve("steps")).isDirectory();
    }

    /**
     * migrate, write every text, count every outcome, {@code beforeApply}, apply, compile, logast queries: every file
     * must equal the expected-decided snapshot of the catalog.
     */
    void decided(String catalog, IoAction beforeApply) throws IOException {
        Path app = tmp.resolve("app");
        migrate(app, CLASSPATH, a -> {
            // the manual flow: nothing counted by default, every outcome decided in metrics.yaml
            Path yml = a.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml) + "metrics:\n  defaults: []\n"
                    + (catalog.equals("per-package") ? "" : "  catalog: " + catalog + "\n")   // per-package is the default
                    + "queries:\n  splunk:\n    index: shop-logs\n");   // logast queries (#106), run at the end
        });
        writeTexts(app);
        Path metrics = app.resolve(".logast/decisions/metrics.yaml");
        assertThat(Files.readString(metrics)).as("metrics.yaml has outcomes to decide").contains("count: \"\"");
        // count every outcome; where the line logs a number, count that too: the first entry per run, the rest totals
        int[] amounts = {0};
        boolean[] tagged = {false};
        long decided = editDecisions(metrics, root -> {
            long n = 0;
            for (var entry : entries(root)) {
                if (entry.path("count").asText("x").isEmpty()) {
                    // #25: one outcome tags the timer already running instead of counting: Outcomes.tag(..)
                    boolean tag = !tagged[0] && entry.path("_tag").asText("").equals("available");
                    entry.put("count", tag ? "tag" : "counter");
                    tagged[0] |= tag;
                    n++;
                    if (tag) {
                        continue;
                    }
                }
                if (entry.path("amount").asText("x").isEmpty() && entry.path("as").asText("x").isEmpty()
                        && entry.path("_amounts").path(0).asText("").matches("\\w+")) {
                    entry.put("amount", entry.path("_amounts").path(0).asText());
                    entry.put("as", amounts[0]++ == 0 ? "per-run" : "");
                }
            }
            return n;
        });
        assertThat(amounts[0]).as("some outcome lines log a number to count").isPositive();
        assertThat(tagged[0]).as("one outcome is a tag on a running timer").isTrue();
        int amountsDecided = amounts[0];
        beforeApply.run(app);

        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        Files.writeString(app.resolve("OUTPUT.txt"), Files.readString(app.resolve("OUTPUT.txt"))
                + "\n=== after writing every text and counting every outcome\n" + third);
        compile(app);
        // #106: the queries for what the service now measures and logs; every counter, observation and MDC key shows
        String queries = Files.readString(app.resolve(".logast/reports/queries.md"));   // #125: the apply above wrote it
        assertThat(queries).as("all three backends").contains("PromQL").contains("NRQL").contains("SPL");
        assertThat(Files.readString(app.resolve(".logast/reports/queries.md"))).as("counters through the catalog or inline, observations "
                        + "named by catalog constants")
                .contains("sum by (outcome) (increase(pledge_resend_total{application=\"e2e-shop\"}[1h]))")
                .contains("FROM Metric SELECT count(`pledge-messages.on-batch`)")
                .contains("index=shop-logs \"service.name\"=\"e2e-shop\" orderId=\"<orderId>\"");
        Map<String, String> actual = files(app);
        // every decision is a counting line: inline (catalog off) or one call into a catalog, whose member holds the name
        long counted = actual.entrySet().stream().filter(e -> e.getKey().startsWith("src/")).map(Map.Entry::getValue)
                .mapToLong(t -> t.lines().filter(l -> l.contains("Outcomes.count(\"") || l.contains("Outcomes.record(\"")
                        || l.contains("Outcomes.tag(\"")).count()).sum();
        long withAmount = actual.entrySet().stream().filter(e -> e.getKey().startsWith("src/")).map(Map.Entry::getValue)
                .mapToLong(t -> t.lines().filter(l -> l.matches(".*Outcomes\\.(count|record)\\(\"[^\"]+\", \"[^\"]+\", \"[^\"]+\", [^\"]+\\);.*")).count()).sum();
        // decisions that cannot be written stay in metrics.yaml with a "_problem" (e.g. a log line inside a returned pipeline)
        long problems = actual.get(".logast/decisions/metrics.yaml").lines().filter(l -> l.strip().startsWith("_problem:")).count();
        // the reactive pipeline's line (inside a return), the async failure line (inside whenComplete's if), the line in
        // runAsync's lambda (another thread, later) and the failure in ifPresentOrElse's else lambda (#337) cannot be
        // counted after their statement
        assertThat(problems).as("lines that cannot be counted after their statement").isEqualTo(4);
        decided -= problems;
        if (catalog.equals("off")) {
            assertThat(counted).as("every outcome decided in metrics.yaml is counted").isEqualTo(decided);
            assertThat(withAmount).as("every amount named in metrics.yaml is counted").isEqualTo(amountsDecided);
        } else {
            List<String> catalogs = actual.entrySet().stream().filter(e -> e.getValue().contains("// logast:metrics-catalog"))
                    .map(Map.Entry::getKey).toList();
            assertThat(catalogs).as("catalog classes").isNotEmpty();
            if (catalog.equals("single")) {
                assertThat(catalogs).containsExactly("src/main/java/com/example/e2e/metrics/BusinessMetrics.java");
            }
            long outside = actual.entrySet().stream().filter(e -> e.getKey().startsWith("src/") && !catalogs.contains(e.getKey())
                            && !e.getKey().contains("/logging/"))
                    .mapToLong(e -> e.getValue().lines().filter(l -> l.matches(".*(Outcomes\\.(count|record|tag)|ObservedContext\\.entrypoint)\\(\".*")).count())
                    .sum();
            assertThat(outside).as("no metric or observation name, nor an outcome tag (#25), is left at a call site").isZero();
            // #118: each catalog registers its counters at startup (a series at 0 before the first event)
            for (String cat : catalogs) {
                String text = actual.get(cat);
                if (text.contains("Outcomes.count(") || text.contains("Outcomes.record(")) {
                    assertThat(text).as(cat + " registers its counters").contains("static final class Registration implements "
                            + "org.springframework.beans.factory.SmartInitializingSingleton").contains("Outcomes.register");
                }
            }
            long calls = actual.entrySet().stream().filter(e -> e.getKey().startsWith("src/") && !catalogs.contains(e.getKey()))
                    .mapToLong(e -> e.getValue().lines().filter(l -> l.matches("\\s*\\w*Metrics\\.[a-z]\\w*\\(.*\\);.*")).count()).sum();
            assertThat(calls).as("every outcome decided in metrics.yaml is counted through the catalog").isEqualTo(decided);
        }
        golden(EXPECTED.resolveSibling(catalog.equals("per-package") ? "expected-decided" : "expected-decided-" + catalog), actual);
    }

    /** Writes a text ("Pledge sweep <event>") into every messages.yaml entry that asks for one in a lifecycle form. */
    static void writeTexts(Path app) throws IOException {
        java.util.regex.Pattern form = java.util.regex.Pattern.compile("^[^\"]*?must read as: \\{subject} (\\w+)");
        long filled = editDecisions(app.resolve(".logast/decisions/messages.yaml"), root -> fillMessages(root, (hint, where) -> {
            java.util.regex.Matcher m = form.matcher(hint);
            return m.find() ? "Pledge sweep " + m.group(1) : null;
        }, false));
        assertThat(filled).as("messages.yaml has texts to write").isPositive();
    }

    /** Edits a decision file as a person would: its entries as a tree, written back under the header logast wrote. */
    static long editDecisions(Path file, java.util.function.ToLongFunction<com.fasterxml.jackson.databind.node.ObjectNode> edit)
            throws IOException {
        var root = (com.fasterxml.jackson.databind.node.ObjectNode) dev.logast.apply.DecisionYaml.MAPPER.readTree(file.toFile());
        long n = edit.applyAsLong(root);
        Files.writeString(file, dev.logast.apply.DecisionYaml.text(dev.logast.apply.DecisionYaml.header(file), root));
        return n;
    }

    static List<com.fasterxml.jackson.databind.node.ObjectNode> entries(com.fasterxml.jackson.databind.node.ObjectNode root) {
        List<com.fasterxml.jackson.databind.node.ObjectNode> out = new ArrayList<>();
        root.fields().forEachRemaining(e -> {
            if (!e.getKey().startsWith("_") && e.getValue() instanceof com.fasterxml.jackson.databind.node.ObjectNode entry) {
                out.add(entry);
            }
        });
        return out;
    }

    /**
     * Writes MSG of the entries whose only slot is an empty MSG (MSG, then its hint _MSG, then _where), where
     * {@code text} gives one for the hint and the place; returns how many were written.
     */
    static long fillMessages(com.fasterxml.jackson.databind.node.ObjectNode root,
                                     java.util.function.BiFunction<String, String, String> text, boolean firstOnly) {
        long n = 0;
        for (var entry : entries(root)) {
            List<String> names = new ArrayList<>();
            entry.fieldNames().forEachRemaining(names::add);
            int at = names.indexOf("MSG");
            if (at < 0 || at + 2 >= names.size() || !names.get(at + 1).equals("_MSG") || !names.get(at + 2).equals("_where")
                    || !entry.path("MSG").asText("x").isEmpty()) {
                continue;
            }
            String msg = text.apply(entry.path("_MSG").asText(""), entry.path("_where").asText(""));
            if (msg != null) {
                entry.put("MSG", msg);
                n++;
                if (firstOnly) {
                    break;
                }
            }
        }
        return n;
    }

    /**
     * Every pack works on its own: with only that pack selected, the run still converges in one pass, a second apply
     * changes nothing, no CHECK FAILED, and the result compiles (all checked by migrate). A pack that needs a support
     * class brings it along (errors: ProblemTraceId, without the logging set-up).
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "packs: [{0}]")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"logging", "tracing", "metrics", "resilience", "errors", "audit"})
    void eachPackWorksOnItsOwn(String pack) throws IOException {
        Path app = tmp.resolve("app");
        Map<String, String> actual = migrate(app, CLASSPATH, a -> {
            Path yml = a.resolve("logast.yml");
            String text = Files.readString(yml);
            String only = text.replaceFirst("(?m)^packs: .*$", "packs: [" + pack + "]");
            assertThat(only).as("the scenario selects its packs").isNotEqualTo(text);
            Files.writeString(yml, only);
        });
        if (pack.equals("errors")) {
            // #291: the trace id in error bodies is proposed, so the pack switches nothing on and copies nothing for it
            assertThat(actual.get("src/main/resources/application.yml")).doesNotContain("problem-trace-id:");
            assertThat(app.resolve("src/main/java/com/example/e2e/logging/ProblemTraceId.java")).doesNotExist();
            assertThat(app.resolve("src/main/java/com/example/e2e/logging/MdcScope.java"))
                    .as("nor the logging set-up the pack did not ask for").doesNotExist();
        }
    }

    /**
     * #87: the same in dependency mode ({@code support.mode: dependency}; vendor is the default since #122). A pack whose fixes use the support
     * classes adds the logging-support starter itself, and its fixes are applied, not left as reports for want of a
     * starter only another pack would add. Packs whose fixes use none (resilience, audit) leave the build file alone.
     * The starter is not on the classpath logast reads (this run adds it); javac gets its classes, as the service's
     * build does once the dependency resolves.
     * <p>#93: the starter switches nothing on by itself (its tests); each pack writes the properties of the starter
     * behaviours it owns, and only those. The service sets no console log format here, so a pack other than logging
     * leaves the log format as it was: neither the format nor the starter's log defaults are switched on.
     */
    @org.junit.jupiter.params.ParameterizedTest(name = "packs: [{0}]")
    @org.junit.jupiter.params.provider.ValueSource(strings = {"logging", "tracing", "metrics", "resilience", "errors", "audit"})
    void eachPackWorksOnItsOwnWithTheStarterAsDependency(String pack) throws IOException {
        starterClasses = Path.of(System.getProperty("logast.e2e.support"));
        Path app = tmp.resolve("app");
        Map<String, String> actual = migrate(app, CLASSPATH, a -> {
            Path yml = a.resolve("logast.yml");
            String text = Files.readString(yml);
            String only = text.replaceFirst("(?m)^packs: .*$", "packs: [" + pack + "]").replace("support:\n  mode: vendor\n", "support:\n  mode: dependency\n");
            assertThat(only).as("the scenario selects its packs, in dependency mode").contains("packs: [" + pack + "]")
                    .contains("mode: dependency");
            Files.writeString(yml, only);
            Path config = a.resolve("src/main/resources/application.yml");
            String unformatted = Files.readString(config).replace("logging:\n  structured:\n    format:\n      console: ecs\n", "");
            assertThat(unformatted).as("the service sets no console log format").doesNotContain("console:");
            Files.writeString(config, unformatted);
        });
        assertThat(app.resolve("src/main/java/com/example/e2e/logging")).as("dependency mode copies no support class").doesNotExist();
        boolean usesSupport = !Set.of("resilience", "audit", "errors").contains(pack);   // #291: errors switches nothing on
        assertThat(actual.get("build.gradle.kts").contains("dev.logast:logging-support"))
                .as("the starter comes with a pack whose fixes use it, and only with one").isEqualTo(usesSupport);
        String config = actual.get("src/main/resources/application.yml");
        Map<String, List<String>> owned = Map.of("logging", List.of("log-defaults", "mdc-hygiene", "context-propagation"),
                "tracing", List.of("context-propagation", "batch-trace"));
        java.util.regex.Matcher block = java.util.regex.Pattern.compile("(?m)^logging-support:\\R((?: .*\\R?)*)").matcher(config);
        assertThat(java.util.regex.Pattern.compile("(?m)^  ([\\w-]+):\\R    enabled: true$").matcher(block.find() ? block.group(1) : "")
                .results().map(m -> m.group(1)).toList())
                .as("the starter behaviours switched on are the pack's own").containsExactlyInAnyOrderElementsOf(owned.getOrDefault(pack, List.of()));
        assertThat(config.contains("console:")).as("only the logging pack sets the console log format").isEqualTo(pack.equals("logging"));
        if (pack.equals("errors")) {
            assertThat(config).doesNotContain("problem-trace-id");
            assertThat(actual.get("FINDINGS.txt")).as("#291: a proposal").contains("ERROR_RESPONSE_UNTRACED");
            golden(EXPECTED.resolveSibling("expected-errors-pack-dependency"), actual);
        }
    }

    /**
     * #97: a Spring Boot 3.5 service gets Boot 3.5 property names only, also where logast's classpath is a Boot 4 one.
     * The names Boot 4.0 renamed (application properties appendix, docs.spring.io/spring-boot/{3.5,4.0}/appendix/
     * application-properties) must appear in no file of the result, as config or as advice. The names the tracing pack
     * and the service identity write otherwise (management.opentelemetry.resource-attributes, management.tracing.sampling.*,
     * management.observations.annotations.enabled, spring.kafka/rabbitmq.*.observation-enabled, spring.application.version,
     * logging.structured.json.add, management.metrics.tags) are the same in 3.5 and 4.x.
     */
    static void assertBoot3PropertyNames(Map<String, String> actual) {
        List<String> boot4Only = List.of("management.opentelemetry.tracing.export", "MANAGEMENT_OPENTELEMETRY_TRACING_EXPORT",
                "management.tracing.export", "spring.http.clients", "clients:\n      connect-timeout");
        actual.forEach((file, text) -> boot4Only.forEach(name ->
                assertThat(text).as(file + " names only Spring Boot 3.5 properties").doesNotContain(name)));
    }

    /** The scenario's classpath without the OpenTelemetry starter and what it brings: logast has to add it. */
    Path classpathWithoutOtelStarter() throws IOException {
        Path classpath = tmp.resolve("classpath-without-otel-starter.txt");
        Files.write(classpath, Files.readAllLines(Path.of(CLASSPATH)).stream()
                .filter(p -> {
                    String name = Path.of(p).getFileName().toString();
                    return !name.startsWith("spring-boot-starter-opentelemetry-")
                            && !name.startsWith("spring-boot-micrometer-tracing-opentelemetry-")
                            && !name.startsWith("micrometer-tracing-bridge-otel-")
                            && !name.startsWith("opentelemetry-exporter-otlp-");
                })
                .toList());
        return classpath;
    }

    /** Stubs compiled into a jar (logast leaves class folders out of type attribution), and a classpath file with it. */
    Path libraryClasspath(String name, Map<String, String> stubs) throws IOException {
        Path src = tmp.resolve(name + "/src");
        Path out = Files.createDirectories(tmp.resolve(name + "/classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList())));
        for (Map.Entry<String, String> e : new TreeMap<>(stubs).entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as(name + " stubs compile:\n" + err).isZero();
        Path jar = tmp.resolve(name + "/" + name + ".jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        extraClasses = new Path[]{jar};
        Path cp = tmp.resolve("classpath-" + name + ".txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        lines.add(jar.toString());
        Files.write(cp, lines);
        return cp;
    }

    static final String MAIN_CLASS = "src/main/java/com/example/e2e/E2eApplication.java";

    static void writeSource(Path service, String path, String text) throws IOException {
        Path file = service.resolve("src/main/java").resolve(path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    Map<String, String> migrate(Path app, String classpath, IoAction prepare) throws IOException {
        copy(BEFORE, app);
        prepare.run(app);
        String first = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        // the pipeline's steps settle in one pass: a second pass inside the same run applies nothing
        String trace = Files.readString(app.resolve(".logast/reports/apply-trace.txt"));
        String afterPass1 = trace.contains("== pass 2") ? trace.substring(trace.indexOf("== pass 2")) : "";
        assertThat(afterPass1).as("pass 2 of the first apply applies nothing (.logast/reports/apply-trace.txt):\n" + trace)
                .doesNotContain("applying");
        String second = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        // one run is the end state: a second one finds nothing, and neither run trips a self-check
        assertThat(second).as("a second apply changes nothing").contains("nothing to change");
        assertThat(first + second).as("no CHECK FAILED (a rule that did not see its own fix, or a broken invariant)")
                .doesNotContain("CHECK FAILED");
        Files.writeString(app.resolve("OUTPUT.txt"), "=== logast apply . --auto --write\n" + first
                + "\n=== the same again (what one run left behind)\n" + second);
        // every finding left, with its text, location and path: report-only rules only show here (OUTPUT counts them)
        Files.writeString(app.resolve("FINDINGS.txt"), run(app, "scan", app.toString(), "--classpath-file", classpath));
        List<Path> classes = new ArrayList<>(List.of(PLATFORM));
        if (starterClasses != null) {
            classes.add(starterClasses);
        }
        classes.addAll(List.of(extraClasses));
        compile(app, sourceEncoding, classes.toArray(Path[]::new));
        return files(app);
    }

    interface IoAction {
        void run(Path app) throws IOException;
    }

    /**
     * The result equals the main snapshot (e2e/expected). Not while -Pe2e.update re-records: another shard may be
     * rewriting that snapshot at the same moment (#110 runs shards in parallel), so the comparison would read a half-old
     * snapshot; the run after the update compares as usual.
     */
    static void assertSameAsMain(Map<String, String> actual) throws IOException {
        if (!UPDATE) {
            assertSameFiles(files(EXPECTED), actual);
        }
    }

    static void assertSameFiles(Map<String, String> was, Map<String, String> all) {
        Map<String, String> expected = withoutIds(was);
        Map<String, String> actual = withoutIds(all);
        List<String> problems = new ArrayList<>();
        new TreeSet<>(expected.keySet()).stream().filter(k -> !actual.containsKey(k)).forEach(k -> problems.add("missing: " + k));
        new TreeSet<>(actual.keySet()).stream().filter(k -> !expected.containsKey(k)).forEach(k -> problems.add("new file: " + k));
        for (String k : new TreeSet<>(actual.keySet())) {
            if (expected.containsKey(k) && !expected.get(k).equals(actual.get(k))) {
                problems.add(diff(k, expected.get(k), actual.get(k)));
            }
        }
        assertThat(problems).as("differs from e2e/expected").isEmpty();
    }

    /** Runs the CLI in-process; stdout with the temp path, timings and colours normalised. */
    /** What the commands run since it was last cleared printed to stderr (progress, warnings: not part of OUTPUT.txt). */
    static final StringBuilder STDERR = new StringBuilder();

    /** The exit code of the last {@link #run}. */
    static int LAST_EXIT;

    /**
     * Runs the CLI; an apply with --verbose (#126): its order ids are what RULES.txt is made from (the default output no
     * longer lists them). The snapshots of logast's own output hold the default output ({@link #withoutIds}).
     */
    static String run(Path app, String... args) {
        List<String> all = new ArrayList<>(List.of(args));
        if (!all.isEmpty() && all.get(0).equals("apply") && !all.contains("json") && !all.contains("--verbose")) {
            all.add("--verbose");
        }
        return runDefault(app, all.toArray(String[]::new));
    }

    /** The lines only --verbose adds to apply's output (#126). */
    static final java.util.regex.Pattern VERBOSE = java.util.regex.Pattern.compile(
            "(?m)^(applied \\(|would apply \\(|files \\(|resolved by other changes: |per step \\(apply in order).*\\n");

    /** Apply's output as it prints by default: without the lines of --verbose. */
    static String withoutIds(String output) {
        return VERBOSE.matcher(output).replaceAll("");
    }

    /** {@code files} with OUTPUT.txt as apply prints it by default. */
    static Map<String, String> withoutIds(Map<String, String> files) {
        Map<String, String> out = new TreeMap<>(files);
        out.computeIfPresent("OUTPUT.txt", (k, v) -> withoutIds(v));
        return out;
    }

    /** Runs the CLI in-process as a person would (an apply without --verbose); stdout, cleaned. */
    static String runDefault(Path app, String... args) {
        PrintStream out = System.out;
        PrintStream err = System.err;
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
            System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
            LAST_EXIT = new CommandLine(new Main()).execute(args);
        } finally {
            System.setOut(out);
            System.setErr(err);
            STDERR.append(errBuf.toString(StandardCharsets.UTF_8));
        }
        return clean(app, buf.toString(StandardCharsets.UTF_8));
    }

    /** Output as the snapshots hold it: the app folder as <app>, no colours, no times, no trailing blanks. */
    static String clean(Path app, String text) {
        return text
                .replace(app.toString(), "<app>")
                .replaceAll("\u001b\\[[0-9;]*m", "")
                .replaceAll("\\d+(\\.\\d+)?s\\b", "<t>")
                .replaceAll("(?m)[ \t]+$", "");
    }

    static Map<String, String> files(Path root) throws IOException {
        Map<String, String> out = new TreeMap<>();
        if (!Files.exists(root)) {
            return out;
        }
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                String rel = root.relativize(p).toString().replace('\\', '/');
                // the copied support classes are logast's own code: compiled, not compared; so are the schemas it copies
                // (#321: checked against the policy records by SchemasTest, and in schemasComeWithTheFiles)
                if (rel.startsWith("out/") || rel.startsWith("build/") || rel.startsWith(".gradle/") || SKIP.contains(rel)
                        || rel.startsWith("src/main/java/com/example/e2e/logging/") || rel.endsWith(".schema.json")) {
                    continue;
                }
                out.put(rel, text(Files.readAllBytes(p)));
            }
        }
        return out;
    }

    /** UTF-8 text, or null when the bytes are not UTF-8. */
    static String utf8(byte[] b) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(b)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            return null;
        }
    }

    /** UTF-8 text, or ISO-8859-1 for a file that is not UTF-8 (a legacy source): what it says, byte for byte. */
    static String text(byte[] b) {
        String s = utf8(b);
        return s != null ? s : new String(b, StandardCharsets.ISO_8859_1);
    }

    /** The first differing lines of a file, enough to see what changed. */
    static String diff(String file, String expected, String actual) {
        List<String> e = expected.lines().toList();
        List<String> a = actual.lines().toList();
        StringBuilder sb = new StringBuilder("changed: " + file + "\n");
        int shown = 0;
        for (int i = 0; i < Math.max(e.size(), a.size()) && shown < 12; i++) {
            String x = i < e.size() ? e.get(i) : "<none>";
            String y = i < a.size() ? a.get(i) : "<none>";
            if (!x.equals(y)) {
                sb.append(String.format("  line %d%n    - %s%n    + %s%n", i + 1, x, y));
                shown++;
            }
        }
        return sb.toString();
    }

    static void compile(Path root) throws IOException {
        compile(root, "UTF-8");
    }

    static void compile(Path root, String encoding) throws IOException {
        compile(root, encoding, PLATFORM);
    }

    static void compile(Path root, String encoding, Path... classes) throws IOException {
        List<String> sources;
        try (Stream<Path> s = Files.walk(root.resolve("src/main/java"))) {
            sources = new ArrayList<>(s.filter(p -> p.toString().endsWith(".java")).map(Path::toString).toList());
        }
        if (Files.isDirectory(root.resolve("build/generated"))) {
            // generated sources the build adds to the main source set (#51)
            try (Stream<Path> s = Files.walk(root.resolve("build/generated"))) {
                s.filter(p -> p.toString().endsWith(".java")).map(Path::toString).forEach(sources::add);
            }
        }
        List<String> cp = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList());
        Stream.of(classes).map(Path::toString).forEach(cp::add);
        List<String> args = new ArrayList<>(List.of("-encoding", encoding, "-d", root.resolve("out").toString(), "-proc:full",
                "-processorpath", LOMBOK, "-cp", String.join(java.io.File.pathSeparator, cp)));
        args.addAll(sources);
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int rc = javac.run(null, null, err, args.toArray(String[]::new));
        assertThat(rc).as("the migrated project must compile:\n" + err).isZero();
    }

    static void copy(Path from, Path to) throws IOException {
        try (Stream<Path> s = Files.walk(from)) {
            for (Path p : s.toList()) {
                Path dst = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(dst);
                } else {
                    Files.copy(p, dst);
                }
            }
        }
    }

    static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}

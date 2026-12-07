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

    /** #91: the shapes of the errors pack's newer checks, in a parcel service. */
    static final IoAction PARCEL_ERRORS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/parcel");
        Files.createDirectories(dir);
        for (String name : List.of("ParcelHeld", "ParcelLate", "ParcelLost")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.parcel;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        Files.writeString(dir.resolve("ParcelAnswer.java"), """
                package com.example.e2e.parcel;

                public record ParcelAnswer(String code) {
                }
                """);
        // a catch-all that logs nothing; two handlers that answer 200; one that sets its status
        Files.writeString(dir.resolve("ParcelErrors.java"), """
                package com.example.e2e.parcel;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.http.ResponseEntity;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.ResponseStatus;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                class ParcelErrors {
                    @ExceptionHandler(Exception.class)
                    ProblemDetail unexpected(Exception e) {
                        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
                    }

                    @ExceptionHandler(ParcelHeld.class)
                    ParcelAnswer held(ParcelHeld e) {
                        return new ParcelAnswer("held");
                    }

                    @ExceptionHandler(ParcelLate.class)
                    ResponseEntity<String> late(ParcelLate e) {
                        return ResponseEntity.ok("late");
                    }

                    @ExceptionHandler(ParcelLost.class)
                    @ResponseStatus(HttpStatus.GONE)
                    ParcelAnswer lost(ParcelLost e) {
                        return new ParcelAnswer("lost");
                    }
                }
                """);
        // a downstream call on an HTTP path nothing maps, and one its caller catches
        Files.writeString(dir.resolve("ParcelClient.java"), """
                package com.example.e2e.parcel;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;
                import org.springframework.web.client.RestClientException;

                @Component
                class ParcelClient {
                    private final RestClient rest;

                    ParcelClient(RestClient.Builder builder) {
                        this.rest = builder.baseUrl("http://parcels").build();
                    }

                    String track(String parcelCode) {
                        return rest.get().uri("/parcels/{parcelCode}", parcelCode).retrieve().body(String.class);
                    }

                    String carrier(String parcelCode) {
                        try {
                            return rest.get().uri("/parcels/{parcelCode}/carrier", parcelCode).retrieve().body(String.class);
                        } catch (RestClientException e) {
                            throw new ParcelLate("carrier unknown for " + parcelCode);
                        }
                    }
                }
                """);
        // checked exceptions out of a transaction: one commits by default, one has a rollback rule
        Files.writeString(dir.resolve("ParcelLedger.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                class ParcelLedger {
                    @Transactional
                    public void archive(String parcelCode) throws IOException {
                        if (parcelCode.isBlank()) {
                            throw new IOException("no parcel code");
                        }
                    }

                    @Transactional(rollbackFor = IOException.class)
                    public void restore(String parcelCode) throws IOException {
                        if (parcelCode.isBlank()) {
                            throw new IOException("no parcel code");
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("ParcelController.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class ParcelController {
                    private final ParcelClient client;
                    private final ParcelLedger ledger;

                    ParcelController(ParcelClient client, ParcelLedger ledger) {
                        this.client = client;
                        this.ledger = ledger;
                    }

                    @GetMapping("/parcels/{parcelCode}")
                    String track(@PathVariable String parcelCode) {
                        return client.track(parcelCode);
                    }

                    @GetMapping("/parcels/{parcelCode}/carrier")
                    String carrier(@PathVariable String parcelCode) {
                        return client.carrier(parcelCode);
                    }

                    @PostMapping("/parcels/{parcelCode}/archive")
                    void archive(@PathVariable String parcelCode) throws IOException {
                        ledger.archive(parcelCode);
                        ledger.restore(parcelCode);
                    }
                }
                """);
    };

    /** #91 / #52: a library on the classpath whose @RestControllerAdvice maps its base exception (the sources do not show it). */
    static final Map<String, String> PLATFORM_ERRORS_LIBRARY = Map.of(
            "org/orchardlib/errors/NotFound.java", """
                    package org.orchardlib.errors;

                    public class NotFound extends RuntimeException {
                        public NotFound(String message) {
                            super(message);
                        }
                    }
                    """,
            "org/orchardlib/errors/PlatformErrors.java", """
                    package org.orchardlib.errors;

                    import org.springframework.http.HttpStatus;
                    import org.springframework.http.ProblemDetail;
                    import org.springframework.web.bind.annotation.ExceptionHandler;
                    import org.springframework.web.bind.annotation.RestControllerAdvice;

                    @RestControllerAdvice
                    public class PlatformErrors {
                        @ExceptionHandler(NotFound.class)
                        ProblemDetail notFound(NotFound e) {
                            return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
                        }
                    }
                    """);

    /** The library compiled into a jar (javac gets it too), and a classpath file of the e2e classpath plus that jar. */
    Path platformErrorsClasspath() throws IOException {
        Path src = tmp.resolve("platform-errors/src");
        Path out = Files.createDirectories(tmp.resolve("platform-errors/classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList())));
        for (Map.Entry<String, String> e : new TreeMap<>(PLATFORM_ERRORS_LIBRARY).entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as("the platform errors library compiles:\n" + err).isZero();
        Path jar = tmp.resolve("platform-errors/platform-errors.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        extraClasses = new Path[]{jar};
        Path cp = tmp.resolve("classpath-platform-errors.txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        lines.add(jar.toString());
        Files.write(cp, lines);
        return cp;
    }

    /** #91: request validation, a ProblemDetail subclass without status, a blocked WebClient, a library's advice. */
    static final IoAction LABEL_ERRORS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/label");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("LabelRequest.java"), """
                package com.example.e2e.label;

                import jakarta.validation.constraints.NotBlank;
                import jakarta.validation.constraints.Size;

                public record LabelRequest(@NotBlank String labelCode, @Size(max = 40) String text) {
                }
                """);
        // mapped by the library's advice (its base type): not a 500
        Files.writeString(dir.resolve("LabelMissing.java"), """
                package com.example.e2e.label;

                import org.orchardlib.errors.NotFound;

                public class LabelMissing extends NotFound {
                    public LabelMissing(String labelCode) {
                        super("no label " + labelCode);
                    }
                }
                """);
        for (String name : List.of("LabelStale", "LabelLocked")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.label;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        // ProblemDetail subclasses: one leaves the status 0, one passes it to ProblemDetail
        Files.writeString(dir.resolve("LabelProblem.java"), """
                package com.example.e2e.label;

                import org.springframework.http.ProblemDetail;

                public class LabelProblem extends ProblemDetail {
                    public LabelProblem(String detail) {
                        setDetail(detail);
                    }
                }
                """);
        Files.writeString(dir.resolve("LabelGone.java"), """
                package com.example.e2e.label;

                import org.springframework.http.ProblemDetail;

                public class LabelGone extends ProblemDetail {
                    public LabelGone() {
                        super(410);
                    }
                }
                """);
        // a catch-all that logs and answers 500 (validation failures land here first), two ProblemDetail handlers
        Files.writeString(dir.resolve("LabelErrors.java"), """
                package com.example.e2e.label;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;

                @RestControllerAdvice
                class LabelErrors {
                    private static final Logger log = LoggerFactory.getLogger(LabelErrors.class);

                    @ExceptionHandler(Exception.class)
                    ProblemDetail unexpected(Exception e) {
                        log.error("Label request failed", e);
                        return ProblemDetail.forStatusAndDetail(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error");
                    }

                    @ExceptionHandler(LabelStale.class)
                    ProblemDetail stale(LabelStale e) {
                        return new LabelProblem("stale label");
                    }

                    @ExceptionHandler(LabelLocked.class)
                    ProblemDetail locked(LabelLocked e) {
                        return new LabelGone();
                    }
                }
                """);
        // a WebClient call blocked on, on an HTTP path
        Files.writeString(dir.resolve("LabelStore.java"), """
                package com.example.e2e.label;

                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                class LabelStore {
                    private final WebClient client;

                    LabelStore(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://labels").build();
                    }

                    String find(String labelCode) {
                        return client.get().uri("/labels/{labelCode}", labelCode).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
        Files.writeString(dir.resolve("LabelController.java"), """
                package com.example.e2e.label;

                import jakarta.validation.Valid;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class LabelController {
                    private final LabelStore store;

                    LabelController(LabelStore store) {
                        this.store = store;
                    }

                    @PostMapping("/labels")
                    String create(@RequestBody LabelRequest request) {
                        return request.labelCode();
                    }

                    @PutMapping("/labels/{labelCode}")
                    String update(@PathVariable String labelCode, @Valid @RequestBody LabelRequest request) {
                        if (request.text() == null) {
                            throw new LabelStale(labelCode);
                        }
                        return labelCode;
                    }

                    @PostMapping("/labels/notes")
                    String note(@RequestBody String text) {
                        return text;
                    }

                    @GetMapping("/labels/{labelCode}")
                    String find(@PathVariable String labelCode) {
                        String label = store.find(labelCode);
                        if (label == null) {
                            throw new LabelMissing(labelCode);
                        }
                        if (label.isBlank()) {
                            throw new LabelLocked(labelCode);
                        }
                        return label;
                    }
                }
                """);
    };

    static void assertLabelFindings(String findings) {
        assertThat(findings).as("a constrained body without @Valid")
                .contains("LabelController.create takes request (LabelRequest, with Bean Validation constraints) without @Valid")
                .as("with @Valid, or without constraints: not reported")
                .doesNotContain("LabelController.update takes").doesNotContain("LabelController.note takes");
        assertThat(findings).as("the catch-all answers the validation failures 500")
                .contains("Handler for Exception also takes the validation failures of 1 @Valid request body");
        assertThat(findings).as("a ProblemDetail subclass without a status")
                .contains("returns LabelProblem, a ProblemDetail built without a status")
                .doesNotContain("returns LabelGone");
        assertThat(findings).as("a blocked WebClient call nobody maps")
                .contains("Failures of downstream calls (WebClient, 1× on HTTP paths");
        assertThat(findings).as("mapped by the library's advice").doesNotContain("LabelMissing is thrown on HTTP paths");
    }

    /** #89: the shapes of the tracing pack's newer checks, in a stock service. */
    static final IoAction STOCK_TRACING = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/stock");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("StockPicked.java"), """
                package com.example.e2e.stock;

                public record StockPicked(String stockCode) {
                }
                """);
        // a startup listener (outside any trace) and a service method observed by annotation only (inactive: no property, no aspectjweaver)
        Files.writeString(dir.resolve("StockTracker.java"), """
                package com.example.e2e.stock;

                import io.micrometer.observation.annotation.Observed;
                import io.micrometer.tracing.annotation.NewSpan;
                import java.util.HashSet;
                import java.util.Set;
                import org.springframework.boot.context.event.ApplicationReadyEvent;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                class StockTracker {
                    private final Set<String> picked = new HashSet<>();

                    @EventListener(ApplicationReadyEvent.class)
                    @Observed(name = "stock.warm-up")
                    void warmUp() {
                        picked.clear();
                    }

                    @EventListener
                    void onPicked(StockPicked event) {
                        picked.add(event.stockCode());
                    }

                    @NewSpan("stock.count")
                    int count() {
                        return picked.size();
                    }
                }
                """);
        // spans and observations started by hand: left open, no error, no scope; one done right; one with observe()
        Files.writeString(dir.resolve("StockRouting.java"), """
                package com.example.e2e.stock;

                import io.micrometer.observation.Observation;
                import io.micrometer.observation.ObservationRegistry;
                import io.micrometer.tracing.Span;
                import io.micrometer.tracing.Tracer;
                import org.springframework.stereotype.Component;

                @Component
                class StockRouting {
                    private final ObservationRegistry registry;
                    private final Tracer tracer;

                    StockRouting(ObservationRegistry registry, Tracer tracer) {
                        this.registry = registry;
                        this.tracer = tracer;
                    }

                    String route(String stockCode) {
                        Observation observation = Observation.start("stock.route", registry);
                        String lane = "lane-" + stockCode;
                        observation.stop();
                        return lane;
                    }

                    String weigh(String stockCode) {
                        Observation observation = Observation.createNotStarted("stock.weigh", registry).start();
                        try (Observation.Scope scope = observation.openScope()) {
                            return "weight-" + stockCode;
                        } finally {
                            observation.stop();
                        }
                    }

                    String plan(String stockCode) {
                        Span span = tracer.nextSpan().name("stock.plan").start();
                        try (Tracer.SpanInScope ws = tracer.withSpan(span)) {
                            return "plan-" + stockCode;
                        } catch (RuntimeException e) {
                            span.error(e);
                            throw e;
                        } finally {
                            span.end();
                        }
                    }

                    String label(String stockCode) {
                        return Observation.createNotStarted("stock.label", registry).observe(() -> "label-" + stockCode);
                    }
                }
                """);
    };

    /** #89: observation and span names built from ids, ids as low-cardinality key values, a log pattern without the trace id. */
    static final IoAction DISPATCH_TRACING = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/dispatch");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("DispatchPlanner.java"), """
                package com.example.e2e.dispatch;

                import io.micrometer.observation.Observation;
                import io.micrometer.observation.ObservationRegistry;
                import io.micrometer.observation.annotation.Observed;
                import io.micrometer.tracing.Span;
                import io.micrometer.tracing.Tracer;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class DispatchPlanner {
                    private static final Logger log = LoggerFactory.getLogger(DispatchPlanner.class);
                    private final ObservationRegistry registry;
                    private final Tracer tracer;

                    DispatchPlanner(ObservationRegistry registry, Tracer tracer) {
                        this.registry = registry;
                        this.tracer = tracer;
                    }

                    @Observed(name = "dispatch.plan")
                    public void plan() {
                        log.info("Dispatch planning started");
                        log.info("Dispatch planning completed");
                    }

                    public String route(String dispatchId, String lane) {
                        return Observation.createNotStarted("dispatch.route." + dispatchId, registry)
                                .lowCardinalityKeyValue("dispatch.lane", lane)
                                .observe(() -> lane + "-" + dispatchId);
                    }

                    public String load(String orderId, String lane) {
                        return Observation.createNotStarted("dispatch.load", registry)
                                .highCardinalityKeyValue("dispatch.lane", lane)
                                .lowCardinalityKeyValue("order", orderId)
                                .observe(() -> "load-" + orderId);
                    }

                    public String pick(String dispatchId) {
                        Span span = tracer.nextSpan().name("dispatch.pick-%s".formatted(dispatchId)).start();
                        try (Tracer.SpanInScope ws = tracer.withSpan(span)) {
                            return "pick-" + dispatchId;
                        } catch (RuntimeException e) {
                            span.error(e);
                            throw e;
                        } finally {
                            span.end();
                        }
                    }

                    public String weigh(String dispatchId, String kind) {
                        return Observation.createNotStarted("dispatch.weigh." + kind, registry)
                                .highCardinalityKeyValue("dispatch.id", dispatchId)
                                .observe(() -> "weight-" + dispatchId);
                    }
                }
                """);
        // the console pattern drops the trace id; the file pattern keeps it
        Files.writeString(app.resolve("src/main/resources/logback-spring.xml"), """
                <configuration>
                    <appender name="CONSOLE" class="ch.qos.logback.core.ConsoleAppender">
                        <encoder>
                            <pattern>%d{HH:mm:ss.SSS} %-5level %logger{36} - %msg%n</pattern>
                        </encoder>
                    </appender>
                    <appender name="FILE" class="ch.qos.logback.core.FileAppender">
                        <file>dispatch.log</file>
                        <encoder>
                            <pattern>%d [%X{traceId:-},%X{spanId:-}] %-5level %logger - %msg%n</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="CONSOLE"/>
                        <appender-ref ref="FILE"/>
                    </root>
                </configuration>
                """);
    };

    static IoAction withPacks(IoAction prepare, String packs, String rules) {
        return app -> {
            prepare.run(app);
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: " + packs) + rules);
        };
    }

    /**
     * #19: opting in to more spans is {@code @Observed} on the method. A service method below a controller and an
     * {@code @EventListener} running inside the publisher's flow, each {@code @Observed(name = ...)}; a listener for an
     * event published outside the sources with it, and one without it (which gets its business timer, as before).
     */
    static final IoAction BERTH_OPT_IN_SPANS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/berth");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("BerthReleased.java"), """
                package com.example.e2e.berth;

                public record BerthReleased(String berthCode) {
                }
                """);
        // published by code outside this service's sources (a message bridge): its listeners run in no observed flow
        Files.writeString(dir.resolve("BerthInspected.java"), """
                package com.example.e2e.berth;

                public record BerthInspected(String berthCode) {
                }
                """);
        Files.writeString(dir.resolve("BerthController.java"), """
                package com.example.e2e.berth;

                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class BerthController {
                    private final BerthService service;

                    BerthController(BerthService service) {
                        this.service = service;
                    }

                    @PostMapping("/berths/{berthCode}/release")
                    void release(@PathVariable String berthCode) {
                        service.release(berthCode);
                    }

                    @PostMapping("/berths/{berthCode}/assign")
                    void assign(@PathVariable String berthCode) {
                        service.assign(berthCode);
                    }
                }
                """);
        Files.writeString(dir.resolve("BerthService.java"), """
                package com.example.e2e.berth;

                import io.micrometer.observation.annotation.Observed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.ApplicationEventPublisher;
                import org.springframework.stereotype.Service;

                @Service
                class BerthService {
                    private static final Logger log = LoggerFactory.getLogger(BerthService.class);
                    private final ApplicationEventPublisher events;

                    BerthService(ApplicationEventPublisher events) {
                        this.events = events;
                    }

                    @Observed(name = "berth.release")
                    public void release(String berthCode) {
                        log.info("Berth released");
                        events.publishEvent(new BerthReleased(berthCode));
                    }

                    public void assign(String berthCode) {
                        log.info("Berth assigned");
                    }
                }
                """);
        Files.writeString(dir.resolve("BerthLedger.java"), """
                package com.example.e2e.berth;

                import io.micrometer.observation.annotation.Observed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.context.event.EventListener;
                import org.springframework.stereotype.Component;

                @Component
                class BerthLedger {
                    private static final Logger log = LoggerFactory.getLogger(BerthLedger.class);

                    @EventListener
                    @Observed(name = "berth.ledger-entry")
                    public void onReleased(BerthReleased event) {
                        log.info("Ledger sync started");
                        log.info("Ledger sync completed");
                    }

                    @EventListener
                    @Observed(name = "berth.inspection")
                    public void onInspected(BerthInspected event) {
                        log.info("Inspection sync started");
                        log.info("Inspection sync completed");
                    }

                    @EventListener
                    public void onInspectedNotify(BerthInspected event) {
                        log.info("Notice sync started");
                        log.info("Notice sync completed");
                    }
                }
                """);
    };

    /** #16: code of the service that hands a business id to the next service as baggage (written by a person, never by logast). */
    static final IoAction TENANT_BAGGAGE = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/tenant");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("TenantRelay.java"), """
                package com.example.e2e.tenant;

                import com.example.e2e.logging.BusinessBaggage;
                import org.springframework.stereotype.Component;

                @Component
                public class TenantRelay {
                    public void relay(String tenantId, Runnable downstreamCall) {
                        try (var baggage = BusinessBaggage.with("tenantId", tenantId)) {
                            downstreamCall.run();
                        }
                    }
                }
                """);
    };

    static String between(String text, String from, String to) {
        int start = text.indexOf(from);
        int end = text.indexOf(to, start);
        assertThat(start).as(from).isNotNegative();
        assertThat(end).as(to).isPositive();
        return text.substring(start, end);
    }

    /** #17: an SSE departure feed broadcasting to the emitters of its subscribers, and a STOMP inbound interceptor. */
    static final IoAction DEPARTURE_FEED = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/departure");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("DepartureFeed.java"), """
                package com.example.e2e.departure;

                import java.io.IOException;
                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.messaging.simp.SimpMessagingTemplate;
                import org.springframework.stereotype.Component;
                import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

                @Component
                public class DepartureFeed {
                    private static final Logger log = LoggerFactory.getLogger(DepartureFeed.class);
                    private final Map<String, SseEmitter> emitters = new ConcurrentHashMap<>();
                    private final SimpMessagingTemplate messaging;

                    public DepartureFeed(SimpMessagingTemplate messaging) {
                        this.messaging = messaging;
                    }

                    public SseEmitter subscribe(String subscriberId) {
                        SseEmitter emitter = new SseEmitter(0L);
                        emitters.put(subscriberId, emitter);
                        emitter.onCompletion(() -> emitters.remove(subscriberId));
                        return emitter;
                    }

                    public void publish(String departure) {
                        emitters.forEach((subscriberId, emitter) -> {
                            try {
                                emitter.send(departure);
                            } catch (IOException e) {
                                log.warn("Departure push failed", e);
                                emitters.remove(subscriberId);
                            }
                        });
                        messaging.convertAndSend("/topic/departures", departure);
                    }

                    public void delay(String departure) {
                        for (Map.Entry<String, SseEmitter> entry : emitters.entrySet()) {
                            try {
                                entry.getValue().send(departure);
                            } catch (IOException e) {
                                log.warn("Delay push to subscriber {} failed", entry.getKey(), e);
                            }
                        }
                    }

                    public void cancel(String departure) {
                        for (SseEmitter emitter : emitters.values()) {
                            try {
                                emitter.send(departure);
                            } catch (IOException e) {
                                log.warn("Cancellation push failed for {}", emitter, e);
                            }
                        }
                    }

                    public void heartbeat() throws IOException {
                        for (SseEmitter emitter : emitters.values()) {
                            emitter.send(SseEmitter.event().comment("ping"));
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("DepartureController.java"), """
                package com.example.e2e.departure;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

                @RestController
                public class DepartureController {
                    private final DepartureFeed feed;

                    public DepartureController(DepartureFeed feed) {
                        this.feed = feed;
                    }

                    @GetMapping("/departures/{subscriberId}/stream")
                    public SseEmitter stream(@PathVariable String subscriberId) {
                        return feed.subscribe(subscriberId);
                    }

                    @PostMapping("/departures")
                    public void announce(@RequestBody String departure) {
                        feed.publish(departure);
                    }

                    @PostMapping("/departures/delays")
                    public void delay(@RequestBody String departure) {
                        feed.delay(departure);
                    }

                    @PostMapping("/departures/cancellations")
                    public void cancel(@RequestBody String departure) {
                        feed.cancel(departure);
                    }
                }
                """);
        Files.writeString(dir.resolve("DepartureSocketConfig.java"), """
                package com.example.e2e.departure;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.messaging.simp.config.ChannelRegistration;
                import org.springframework.web.socket.config.annotation.EnableWebSocketMessageBroker;
                import org.springframework.web.socket.config.annotation.WebSocketMessageBrokerConfigurer;

                @Configuration
                @EnableWebSocketMessageBroker
                public class DepartureSocketConfig implements WebSocketMessageBrokerConfigurer {
                    @Override
                    public void configureClientInboundChannel(ChannelRegistration registration) {
                        registration.interceptors(new StationInterceptor());
                    }
                }
                """);
        Files.writeString(dir.resolve("StationInterceptor.java"), """
                package com.example.e2e.departure;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.messaging.Message;
                import org.springframework.messaging.MessageChannel;
                import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
                import org.springframework.messaging.support.ChannelInterceptor;

                /** Runs on the WebSocket session's thread before the inbound channel hands the frame to its executor. */
                public class StationInterceptor implements ChannelInterceptor {
                    private static final Logger log = LoggerFactory.getLogger(StationInterceptor.class);

                    @Override
                    public Message<?> preSend(Message<?> message, MessageChannel channel) {
                        StompHeaderAccessor accessor = StompHeaderAccessor.wrap(message);
                        log.debug("Inbound frame {} for {}", accessor.getCommand(), accessor.getDestination());
                        return message;
                    }
                }
                """);
    };

    static final String DEPARTURE = "src/main/java/com/example/e2e/departure/";

    /** #95: business events measured only by {@code @Timed} / {@code @Counted}. */
    static final IoAction SHELF_METERS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/shelf");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ShelfKeeper.java"), """
                package com.example.e2e.shelf;

                import io.micrometer.core.annotation.Counted;
                import io.micrometer.core.annotation.Timed;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                @Component
                public class ShelfKeeper {
                    private static final Logger log = LoggerFactory.getLogger(ShelfKeeper.class);

                    @Timed("shelf.restock")
                    public void restock(String shelfCode) {
                        log.info("Shelf restock started");
                        log.info("Shelf restock completed");
                    }

                    @Counted("shelf.inspection")
                    public void inspect(String shelfCode) {
                        log.info("Shelf inspection started");
                        log.info("Shelf inspection completed");
                    }
                }
                """);
    };

    /**
     * Stand-ins for Spring Batch 5, Spring Cloud AWS SQS and Spring Cloud Stream, which are not on the e2e classpath
     * (adding them would change every scenario): only the types the entrypoint scenario uses (#15).
     */
    static final Map<String, String> ENTRYPOINT_LIBRARY_STUBS = Map.of(
            "org/springframework/batch/core/step/tasklet/Tasklet.java", """
                    package org.springframework.batch.core.step.tasklet;

                    public interface Tasklet {
                        org.springframework.batch.repeat.RepeatStatus execute(org.springframework.batch.core.StepContribution contribution,
                                org.springframework.batch.core.scope.context.ChunkContext chunkContext) throws Exception;
                    }
                    """,
            "org/springframework/batch/core/StepContribution.java", """
                    package org.springframework.batch.core;

                    public class StepContribution {
                    }
                    """,
            "org/springframework/batch/core/scope/context/ChunkContext.java", """
                    package org.springframework.batch.core.scope.context;

                    public class ChunkContext {
                    }
                    """,
            "org/springframework/batch/repeat/RepeatStatus.java", """
                    package org.springframework.batch.repeat;

                    public enum RepeatStatus { CONTINUABLE, FINISHED }
                    """,
            "org/springframework/batch/item/ItemProcessor.java", """
                    package org.springframework.batch.item;

                    public interface ItemProcessor<I, O> {
                        O process(I item) throws Exception;
                    }
                    """,
            "org/springframework/batch/item/ItemWriter.java", """
                    package org.springframework.batch.item;

                    public interface ItemWriter<T> {
                        void write(Chunk<? extends T> chunk) throws Exception;
                    }
                    """,
            "org/springframework/batch/item/Chunk.java", """
                    package org.springframework.batch.item;

                    public class Chunk<T> implements Iterable<T> {
                        private final java.util.List<T> items = new java.util.ArrayList<>();

                        public java.util.Iterator<T> iterator() {
                            return items.iterator();
                        }

                        public int size() {
                            return items.size();
                        }
                    }
                    """,
            "org/springframework/batch/core/configuration/annotation/EnableBatchProcessing.java", """
                    package org.springframework.batch.core.configuration.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface EnableBatchProcessing {
                    }
                    """,
            "io/awspring/cloud/sqs/annotation/SqsListener.java", """
                    package io.awspring.cloud.sqs.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface SqsListener {
                        String[] value() default {};

                        String[] queueNames() default {};
                    }
                    """,
            "org/springframework/cloud/stream/function/StreamBridge.java", """
                    package org.springframework.cloud.stream.function;

                    public class StreamBridge {
                    }
                    """);

    /** Stand-ins for Quartz and Spring's QuartzJobBean, which are not on the e2e classpath (#232): the types the scenario uses. */
    static final Map<String, String> QUARTZ_STUBS = Map.ofEntries(
            Map.entry("org/quartz/Job.java", """
                    package org.quartz;

                    public interface Job {
                        void execute(JobExecutionContext context) throws JobExecutionException;
                    }
                    """),
            Map.entry("org/quartz/JobExecutionContext.java", """
                    package org.quartz;

                    public interface JobExecutionContext {
                        Scheduler getScheduler();

                        JobDetail getJobDetail();

                        JobDataMap getMergedJobDataMap();

                        void put(Object key, Object value);

                        Object get(Object key);
                    }
                    """),
            Map.entry("org/quartz/JobDetail.java", """
                    package org.quartz;

                    public interface JobDetail {
                        JobKey getKey();

                        JobDataMap getJobDataMap();
                    }
                    """),
            Map.entry("org/quartz/JobKey.java", """
                    package org.quartz;

                    public class JobKey {
                        private final String name;

                        public JobKey(String name) {
                            this.name = name;
                        }

                        public String getName() {
                            return name;
                        }
                    }
                    """),
            Map.entry("org/quartz/JobDataMap.java", """
                    package org.quartz;

                    import java.util.HashMap;
                    import java.util.Map;

                    public class JobDataMap extends HashMap<String, Object> {
                        public JobDataMap() {
                        }

                        public JobDataMap(Map<?, ?> map) {
                            map.forEach((k, v) -> put(String.valueOf(k), v));
                        }

                        public String getString(String key) {
                            return (String) get(key);
                        }

                        public int getIntValue(String key) {
                            return Integer.parseInt(String.valueOf(get(key)));
                        }
                    }
                    """),
            Map.entry("org/quartz/SchedulerException.java", """
                    package org.quartz;

                    public class SchedulerException extends Exception {
                    }
                    """),
            Map.entry("org/quartz/JobExecutionException.java", """
                    package org.quartz;

                    public class JobExecutionException extends SchedulerException {
                    }
                    """),
            Map.entry("org/quartz/Scheduler.java", """
                    package org.quartz;

                    public interface Scheduler {
                        void triggerJob(JobKey key) throws SchedulerException;

                        void triggerJob(JobKey key, JobDataMap data) throws SchedulerException;
                    }
                    """),
            Map.entry("org/quartz/JobListener.java", """
                    package org.quartz;

                    public interface JobListener {
                        String getName();

                        void jobToBeExecuted(JobExecutionContext context);

                        void jobExecutionVetoed(JobExecutionContext context);

                        void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException);
                    }
                    """),
            Map.entry("org/springframework/scheduling/quartz/QuartzJobBean.java", """
                    package org.springframework.scheduling.quartz;

                    import org.quartz.Job;
                    import org.quartz.JobExecutionContext;
                    import org.quartz.JobExecutionException;

                    public abstract class QuartzJobBean implements Job {
                        @Override
                        public final void execute(JobExecutionContext context) throws JobExecutionException {
                            executeInternal(context);
                        }

                        protected abstract void executeInternal(JobExecutionContext context) throws JobExecutionException;
                    }
                    """));

    static final String SWEEP = "src/main/java/com/example/e2e/sweep/";

    /** #232: a Quartz job, a QuartzJobBean and a JobListener that starts the next job of the chain. */
    static final IoAction QUARTZ_JOBS = app -> {
        Path dir = Files.createDirectories(app.resolve(SWEEP));
        Files.writeString(dir.resolve("PledgeSweepJob.java"), """
                package com.example.e2e.sweep;

                import org.quartz.Job;
                import org.quartz.JobDataMap;
                import org.quartz.JobExecutionContext;
                import org.quartz.JobExecutionException;
                import org.quartz.JobKey;
                import org.quartz.SchedulerException;

                /** Sweeps one region's expired pledges, then has them audited. */
                public class PledgeSweepJob implements Job {
                    @Override
                    public void execute(JobExecutionContext context) throws JobExecutionException {
                        String region = context.getMergedJobDataMap().getString("region");
                        SweepLedger.sweep(region);
                        JobDataMap next = new JobDataMap();
                        next.put("region", region);
                        try {
                            context.getScheduler().triggerJob(new JobKey("pledgeAudit"), next);
                        } catch (SchedulerException e) {
                            throw new JobExecutionException();
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeReportJob.java"), """
                package com.example.e2e.sweep;

                import org.quartz.JobDataMap;
                import org.quartz.JobExecutionContext;
                import org.springframework.scheduling.quartz.QuartzJobBean;

                /** Reports the pledges of the last days. */
                public class PledgeReportJob extends QuartzJobBean {
                    static final String DAYS = "days";

                    @Override
                    protected void executeInternal(JobExecutionContext context) {
                        JobDataMap data = context.getMergedJobDataMap();
                        SweepLedger.report(data.getIntValue(DAYS));
                    }
                }
                """);
        Files.writeString(dir.resolve("SweepLedger.java"), """
                package com.example.e2e.sweep;

                final class SweepLedger {
                    private SweepLedger() {
                    }

                    static void sweep(String region) {
                    }

                    static void report(int days) {
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeChainListener.java"), """
                package com.example.e2e.sweep;

                import org.quartz.JobExecutionContext;
                import org.quartz.JobExecutionException;
                import org.quartz.JobKey;
                import org.quartz.JobListener;
                import org.quartz.SchedulerException;

                /** After the sweep, the report: the chain's next step. */
                public class PledgeChainListener implements JobListener {
                    @Override
                    public String getName() {
                        return "pledgeChain";
                    }

                    @Override
                    public void jobToBeExecuted(JobExecutionContext context) {
                    }

                    @Override
                    public void jobExecutionVetoed(JobExecutionContext context) {
                    }

                    @Override
                    public void jobWasExecuted(JobExecutionContext context, JobExecutionException jobException) {
                        try {
                            context.getScheduler().triggerJob(new JobKey("pledgeReport"));
                        } catch (SchedulerException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                }
                """);
    };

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

    /** #15: a Spring Batch tasklet and item processor, SQS listeners, Spring Cloud Stream functions, MVC router functions. */
    static final IoAction INTAKE_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/intake");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("PledgeImportTasklet.java"), """
                package com.example.e2e.intake;

                import org.springframework.batch.core.StepContribution;
                import org.springframework.batch.core.scope.context.ChunkContext;
                import org.springframework.batch.core.step.tasklet.Tasklet;
                import org.springframework.batch.repeat.RepeatStatus;
                import org.springframework.stereotype.Component;

                /** One step of the nightly import job. */
                @Component
                public class PledgeImportTasklet implements Tasklet {
                    private final PledgeFeed feed;

                    PledgeImportTasklet(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @Override
                    public RepeatStatus execute(StepContribution contribution, ChunkContext chunkContext) throws Exception {
                        feed.load();
                        return RepeatStatus.FINISHED;
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeFeed.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;

                @Component
                public class PledgeFeed {
                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(PledgeFeed.class);

                    void load() {
                        log.info("Pledge feed loaded");
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderLineProcessor.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.batch.item.ItemProcessor;
                import org.springframework.stereotype.Component;

                /** A chunk step's processor: called once per order read. */
                @Component
                public class OrderLineProcessor implements ItemProcessor<Order, String> {
                    private final PledgeFeed feed;

                    OrderLineProcessor(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @Override
                    public String process(Order order) {
                        feed.load();
                        return order.customerId() + ":" + order.amountCents();
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeQueueListener.java"), """
                package com.example.e2e.intake;

                import io.awspring.cloud.sqs.annotation.SqsListener;
                import java.util.List;
                import org.springframework.stereotype.Component;

                /** One message at a time, and a batch: Spring Cloud AWS observes only the first, and only when switched on. */
                @Component
                public class PledgeQueueListener {
                    private final PledgeFeed feed;

                    PledgeQueueListener(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @SqsListener("pledge-requests")
                    public void onRequest(String pledgeId) {
                        feed.load();
                    }

                    @SqsListener(queueNames = "pledge-bulk")
                    public void onBulk(List<String> pledgeIds) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("IntakeFunctions.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import java.util.function.Consumer;
                import java.util.function.Function;
                import java.util.function.Supplier;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.messaging.Message;

                /** Spring Cloud Stream binds the functions spring.cloud.function.definition names. */
                @Configuration
                public class IntakeFunctions {
                    @Bean
                    public Consumer<Message<Order>> orderIntake(OrderDesk intake) {
                        return message -> intake.accept(message.getPayload());
                    }

                    @Bean
                    public Function<String, String> pledgeNormalizer(CodeNormalizer normalizer) {
                        return normalizer::normalize;
                    }

                    @Bean
                    public Consumer<String> pledgeArchive(CodeNormalizer normalizer) {
                        return normalizer::archive;
                    }

                    @Bean
                    public Supplier<String> heartbeat() {
                        return () -> "alive";
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderDesk.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.stereotype.Component;

                @Component
                public class OrderDesk {
                    private final PledgeFeed feed;

                    OrderDesk(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    public void accept(Order order) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("OrderLedger.java"), """
                package com.example.e2e.intake;

                import com.example.e2e.order.Order;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.event.TransactionalEventListener;

                /** Its own flow after the commit: an MdcScope (the order's), which measures nothing. */
                @Component
                public class OrderLedger {
                    private final PledgeFeed feed;

                    OrderLedger(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    @TransactionalEventListener
                    public void onSettled(Order order) {
                        feed.load();
                    }
                }
                """);
        Files.writeString(dir.resolve("CodeNormalizer.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;

                @Component
                public class CodeNormalizer {
                    public String normalize(String pledgeId) {
                        return pledgeId.trim();
                    }

                    public void archive(String pledgeId) {
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRoutes.java"), """
                package com.example.e2e.intake;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.servlet.function.RequestPredicates;
                import org.springframework.web.servlet.function.RouterFunction;
                import org.springframework.web.servlet.function.RouterFunctions;
                import org.springframework.web.servlet.function.ServerResponse;

                /** Functional endpoints: handler methods instead of @RequestMapping. */
                @Configuration
                public class PledgeRoutes {
                    static final String BASE = "/pledge-routes";

                    @Bean
                    public RouterFunction<ServerResponse> pledgeRouter(PledgeRouteHandler handler) {
                        return RouterFunctions.route()
                                .path(BASE, builder -> builder
                                        .GET("/{pledgeId}", handler::show)
                                        .POST("", handler::register))
                                .DELETE(BASE + "/{pledgeId}", request -> handler.remove(request))
                                .build();
                    }

                    @Bean
                    public RouterFunction<ServerResponse> pledgeReplace(PledgeRouteHandler handler) {
                        return RouterFunctions.route(RequestPredicates.PUT("/pledge-routes/{pledgeId}"), handler::replace);
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRouteHandler.java"), """
                package com.example.e2e.intake;

                import org.springframework.stereotype.Component;
                import org.springframework.web.servlet.function.ServerRequest;
                import org.springframework.web.servlet.function.ServerResponse;

                @Component
                public class PledgeRouteHandler {
                    private final PledgeFeed feed;

                    PledgeRouteHandler(PledgeFeed feed) {
                        this.feed = feed;
                    }

                    public ServerResponse show(ServerRequest request) {
                        return ServerResponse.ok().body(request.pathVariable("pledgeId"));
                    }

                    public ServerResponse register(ServerRequest request) {
                        return ServerResponse.accepted().build();
                    }

                    public ServerResponse remove(ServerRequest request) {
                        feed.load();
                        return ServerResponse.noContent().build();
                    }

                    public ServerResponse replace(ServerRequest request) {
                        feed.load();
                        return ServerResponse.noContent().build();
                    }
                }
                """);
        Path yml = app.resolve("src/main/resources/application.yml");
        Files.writeString(yml, Files.readString(yml).replaceFirst("spring:\n", """
                spring:
                  cloud:
                    function:
                      definition: orderIntake;pledgeNormalizer
                """));
    };

    static final String INTAKE = "src/main/java/com/example/e2e/intake/";

    /**
     * Stand-ins for Spring Data Redis pub/sub, Spring Integration's {@code @ServiceActivator}, grpc-java (with a generated
     * service base class) and Spring gRPC, none of which is on the e2e classpath (#15).
     */
    static final Map<String, String> RELAY_LIBRARY_STUBS = Map.ofEntries(
            Map.entry("org/springframework/data/redis/connection/Message.java", """
                    package org.springframework.data.redis.connection;

                    public interface Message {
                        byte[] getBody();

                        byte[] getChannel();
                    }
                    """),
            Map.entry("org/springframework/data/redis/connection/MessageListener.java", """
                    package org.springframework.data.redis.connection;

                    public interface MessageListener {
                        void onMessage(Message message, byte[] pattern);
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/Topic.java", """
                    package org.springframework.data.redis.listener;

                    public interface Topic {
                        String getTopic();
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/ChannelTopic.java", """
                    package org.springframework.data.redis.listener;

                    public class ChannelTopic implements Topic {
                        private final String name;

                        public ChannelTopic(String name) {
                            this.name = name;
                        }

                        public String getTopic() {
                            return name;
                        }
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/RedisMessageListenerContainer.java", """
                    package org.springframework.data.redis.listener;

                    import org.springframework.data.redis.connection.MessageListener;

                    public class RedisMessageListenerContainer {
                        public void addMessageListener(MessageListener listener, Topic topic) {
                        }
                    }
                    """),
            Map.entry("org/springframework/data/redis/listener/adapter/MessageListenerAdapter.java", """
                    package org.springframework.data.redis.listener.adapter;

                    import org.springframework.data.redis.connection.Message;
                    import org.springframework.data.redis.connection.MessageListener;

                    public class MessageListenerAdapter implements MessageListener {
                        public MessageListenerAdapter() {
                        }

                        public MessageListenerAdapter(Object delegate) {
                        }

                        public MessageListenerAdapter(Object delegate, String defaultListenerMethod) {
                        }

                        public void setDefaultListenerMethod(String defaultListenerMethod) {
                        }

                        public void onMessage(Message message, byte[] pattern) {
                        }
                    }
                    """),
            Map.entry("org/springframework/integration/annotation/ServiceActivator.java", """
                    package org.springframework.integration.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface ServiceActivator {
                        String inputChannel() default "";

                        String outputChannel() default "";
                    }
                    """),
            Map.entry("io/grpc/ServerServiceDefinition.java", """
                    package io.grpc;

                    public final class ServerServiceDefinition {
                    }
                    """),
            Map.entry("io/grpc/BindableService.java", """
                    package io.grpc;

                    public interface BindableService {
                        ServerServiceDefinition bindService();
                    }
                    """),
            Map.entry("io/grpc/stub/StreamObserver.java", """
                    package io.grpc.stub;

                    public interface StreamObserver<V> {
                        void onNext(V value);

                        void onError(Throwable t);

                        void onCompleted();
                    }
                    """),
            Map.entry("com/example/proto/PledgeRequest.java", """
                    package com.example.proto;

                    public final class PledgeRequest {
                        public String getPledgeId() {
                            return "";
                        }
                    }
                    """),
            Map.entry("com/example/proto/PledgeReply.java", """
                    package com.example.proto;

                    public final class PledgeReply {
                        public static PledgeReply of(String status) {
                            return new PledgeReply();
                        }
                    }
                    """),
            Map.entry("com/example/proto/PledgeServiceGrpc.java", """
                    package com.example.proto;

                    import io.grpc.stub.StreamObserver;

                    /** What protoc-gen-grpc-java generates: the service base class implementations extend. */
                    public final class PledgeServiceGrpc {
                        public abstract static class PledgeServiceImplBase implements io.grpc.BindableService {
                            public void lookup(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                            }

                            public void watch(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                            }

                            public StreamObserver<PledgeRequest> upload(StreamObserver<PledgeReply> responseObserver) {
                                return null;
                            }

                            public final io.grpc.ServerServiceDefinition bindService() {
                                return new io.grpc.ServerServiceDefinition();
                            }
                        }
                    }
                    """),
            Map.entry("org/springframework/grpc/server/GrpcServerFactory.java", """
                    package org.springframework.grpc.server;

                    public interface GrpcServerFactory {
                    }
                    """));

    /** #15: Redis pub/sub listeners and adapter delegates, Spring Integration service activators, a gRPC service. */
    static final IoAction RELAY_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/relay");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("RelayLog.java"), """
                package com.example.e2e.relay;

                import org.springframework.stereotype.Component;

                @Component
                public class RelayLog {
                    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(RelayLog.class);

                    void record(String what) {
                        log.info("Relay recorded {}", what);
                    }

                    /** Only the Redis listener calls it: the container logs what it rethrows. */
                    void forward(byte[] body) {
                        try {
                            record(new String(body, java.nio.charset.StandardCharsets.UTF_8));
                        } catch (RuntimeException e) {
                            log.error("Relay forward failed", e);
                            throw e;
                        }
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeChannelListener.java"), """
                package com.example.e2e.relay;

                import org.springframework.data.redis.connection.Message;
                import org.springframework.data.redis.connection.MessageListener;
                import org.springframework.stereotype.Component;

                /** A Redis pub/sub listener registered on the container. */
                @Component
                public class PledgeChannelListener implements MessageListener {
                    private final RelayLog relayLog;
                    private final com.example.e2e.audit.AuditLog auditLog;

                    PledgeChannelListener(RelayLog relayLog, com.example.e2e.audit.AuditLog auditLog) {
                        this.relayLog = relayLog;
                        this.auditLog = auditLog;
                    }

                    @Override
                    public void onMessage(Message message, byte[] pattern) {
                        relayLog.forward(message.getBody());
                        String pledgeId = new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8);
                        auditLog.record("pledge-relayed", pledgeId, "ok");
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeRelay.java"), """
                package com.example.e2e.relay;

                import org.springframework.stereotype.Component;

                /** A plain bean Redis calls through MessageListenerAdapters. */
                @Component
                public class PledgeRelay {
                    private final RelayLog relayLog;

                    PledgeRelay(RelayLog relayLog) {
                        this.relayLog = relayLog;
                    }

                    public void onPledge(String pledgeId) {
                        relayLog.record(pledgeId);
                    }

                    public void onRefund(String refundId, String channel) {
                        relayLog.record(refundId);
                    }

                    public void handleMessage(String voucherId) {
                        relayLog.record(voucherId);
                    }
                }
                """);
        Files.writeString(dir.resolve("RedisRelaySetup.java"), """
                package com.example.e2e.relay;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.data.redis.listener.ChannelTopic;
                import org.springframework.data.redis.listener.RedisMessageListenerContainer;
                import org.springframework.data.redis.listener.adapter.MessageListenerAdapter;

                @Configuration
                public class RedisRelaySetup {
                    static final String REFUND_METHOD = "onRefund";

                    @Value("${relay.method:onPledge}")
                    private String relayMethod;

                    @Bean
                    public RedisMessageListenerContainer relayContainer(PledgeChannelListener listener, PledgeRelay relay) {
                        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
                        container.addMessageListener(listener, new ChannelTopic("pledge-events"));
                        container.addMessageListener(new MessageListenerAdapter(relay, "onPledge"), new ChannelTopic("pledges"));
                        container.addMessageListener(new MessageListenerAdapter(relay, REFUND_METHOD), new ChannelTopic("refunds"));
                        container.addMessageListener(new MessageListenerAdapter(relay), new ChannelTopic("vouchers"));
                        return container;
                    }

                    @Bean
                    public MessageListenerAdapter configuredAdapter(PledgeRelay relay) {
                        return new MessageListenerAdapter(relay, relayMethod);
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeActivator.java"), """
                package com.example.e2e.relay;

                import org.springframework.integration.annotation.ServiceActivator;
                import org.springframework.stereotype.Component;

                /** A Spring Integration endpoint: each message on the input channel calls the method. */
                @Component
                public class PledgeActivator {
                    private final RelayLog relayLog;
                    private final com.example.e2e.audit.AuditLog auditLog;

                    PledgeActivator(RelayLog relayLog, com.example.e2e.audit.AuditLog auditLog) {
                        this.relayLog = relayLog;
                        this.auditLog = auditLog;
                    }

                    @ServiceActivator(inputChannel = "pledgeRequests")
                    public void allot(String pledgeId) {
                        relayLog.record(pledgeId);
                        auditLog.record("pledge-allotted", pledgeId, "ok");
                    }

                    @ServiceActivator(inputChannel = "pledgeReturns")
                    public void giveBack(PledgeReturn command) {
                        relayLog.record(command.pledgeId() + " x" + command.quantity());
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeReturn.java"), """
                package com.example.e2e.relay;

                /** A message payload: its pledgeId accessor is the MDC value. */
                public record PledgeReturn(String pledgeId, int quantity) {
                }
                """);
        Files.writeString(dir.resolve("VoucherActivator.java"), """
                package com.example.e2e.relay;

                import org.springframework.context.annotation.Bean;
                import org.springframework.integration.annotation.ServiceActivator;
                import org.springframework.messaging.MessageHandler;
                import org.springframework.stereotype.Component;

                @Component
                public class VoucherActivator {
                    private final RelayLog relayLog;

                    VoucherActivator(RelayLog relayLog) {
                        this.relayLog = relayLog;
                    }

                    @ServiceActivator(inputChannel = "voucherRequests")
                    public void issue(String voucherId) {
                        relayLog.record(voucherId);
                    }

                    /** Defines a handler bean: the method is configuration, not a handler. */
                    @Bean
                    @ServiceActivator(inputChannel = "voucherAudits")
                    public MessageHandler voucherAuditHandler() {
                        return message -> relayLog.record("audit");
                    }
                }
                """);
        Files.writeString(dir.resolve("PledgeGrpcService.java"), """
                package com.example.e2e.relay;

                import com.example.proto.PledgeReply;
                import com.example.proto.PledgeRequest;
                import com.example.proto.PledgeServiceGrpc;
                import io.grpc.stub.StreamObserver;
                import java.util.concurrent.Executor;
                import org.springframework.stereotype.Service;

                /** A gRPC service: one call answered before the method returns, one answered later on another thread. */
                @Service
                public class PledgeGrpcService extends PledgeServiceGrpc.PledgeServiceImplBase {
                    private final RelayLog relayLog;
                    private final Executor relayExecutor;

                    PledgeGrpcService(RelayLog relayLog, Executor relayExecutor) {
                        this.relayLog = relayLog;
                        this.relayExecutor = relayExecutor;
                    }

                    @Override
                    public void lookup(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                        String pledgeId = request.getPledgeId();
                        relayLog.record(pledgeId);
                        responseObserver.onNext(PledgeReply.of("found"));
                        responseObserver.onCompleted();
                    }

                    @Override
                    public void watch(PledgeRequest request, StreamObserver<PledgeReply> responseObserver) {
                        String pledgeId = request.getPledgeId();
                        relayLog.record(pledgeId);
                        relayExecutor.execute(() -> {
                            responseObserver.onNext(PledgeReply.of("changed"));
                            responseObserver.onCompleted();
                        });
                    }

                    @Override
                    public StreamObserver<PledgeRequest> upload(StreamObserver<PledgeReply> responseObserver) {
                        return new StreamObserver<>() {
                            @Override
                            public void onNext(PledgeRequest value) {
                                relayLog.record(value.getPledgeId());
                            }

                            @Override
                            public void onError(Throwable t) {
                                responseObserver.onError(t);
                            }

                            @Override
                            public void onCompleted() {
                                responseObserver.onCompleted();
                            }
                        };
                    }
                }
                """);
    };

    static final String RELAY = "src/main/java/com/example/e2e/relay/";

    /** #14: a WebFlux controller and reactive router functions next to the existing Mono service (messaging). */
    static final IoAction REACTIVE_ENTRYPOINTS = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/reactive");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ReactivePledgeController.java"), """
                package com.example.e2e.reactive;

                import com.example.e2e.messaging.ReactivePledgeLookup;
                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestMapping;
                import org.springframework.web.bind.annotation.RestController;
                import reactor.core.publisher.Flux;
                import reactor.core.publisher.Mono;

                /** Spring WebFlux: each method assembles the pipeline the request runs through. */
                @RestController
                @RequestMapping("/reactive-pledges")
                public class ReactivePledgeController {
                    private static final Logger log = LoggerFactory.getLogger(ReactivePledgeController.class);
                    private final ReactivePledgeLookup lookup;

                    ReactivePledgeController(ReactivePledgeLookup lookup) {
                        this.lookup = lookup;
                    }

                    @GetMapping("/{pledgeId}")
                    public Mono<String> show(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId);
                    }

                    @PostMapping("/{pledgeId}/hold")
                    public Mono<String> hold(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId).map(String::toUpperCase);
                    }

                    @GetMapping("/{pledgeId}/preview")
                    public Mono<String> preview(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId)
                                .onErrorResume(e -> Mono.just("unknown"));
                    }

                    @PostMapping("/{pledgeId}/release")
                    public Mono<String> release(@PathVariable String pledgeId) {
                        return lookup.find(pledgeId)
                                .doOnNext(found -> log.info("Pledge released [pledgeId={}]", pledgeId));
                    }

                    @GetMapping("/recent")
                    public Flux<String> recent() {
                        return Flux.just("first", "second");
                    }
                }
                """);
        Files.writeString(dir.resolve("ReactivePledgeRoutes.java"), """
                package com.example.e2e.reactive;

                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.web.reactive.function.server.RequestPredicates;
                import org.springframework.web.reactive.function.server.RouterFunction;
                import org.springframework.web.reactive.function.server.RouterFunctions;
                import org.springframework.web.reactive.function.server.ServerResponse;

                /** WebFlux functional endpoints. */
                @Configuration
                public class ReactivePledgeRoutes {
                    @Bean
                    public RouterFunction<ServerResponse> reactivePledgeRouter(ReactivePledgeHandler handler) {
                        return RouterFunctions.route()
                                .path("/reactive-routes", builder -> builder
                                        .GET("/{pledgeId}", handler::show)
                                        .POST("", handler::register))
                                .build();
                    }

                    @Bean
                    public RouterFunction<ServerResponse> reactivePledgeRemoval(ReactivePledgeHandler handler) {
                        return RouterFunctions.route(RequestPredicates.DELETE("/reactive-routes/{pledgeId}"), handler::remove);
                    }
                }
                """);
        Files.writeString(dir.resolve("ReactivePledgeHandler.java"), """
                package com.example.e2e.reactive;

                import com.example.e2e.messaging.ReactivePledgeLookup;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.server.ServerRequest;
                import org.springframework.web.reactive.function.server.ServerResponse;
                import reactor.core.publisher.Mono;

                @Component
                public class ReactivePledgeHandler {
                    private final ReactivePledgeLookup lookup;

                    ReactivePledgeHandler(ReactivePledgeLookup lookup) {
                        this.lookup = lookup;
                    }

                    public Mono<ServerResponse> show(ServerRequest request) {
                        String pledgeId = request.pathVariable("pledgeId");
                        return lookup.find(pledgeId).flatMap(found -> ServerResponse.ok().bodyValue(found));
                    }

                    public Mono<ServerResponse> register(ServerRequest request) {
                        return request.bodyToMono(String.class).flatMap(body -> ServerResponse.accepted().build());
                    }

                    public Mono<ServerResponse> remove(ServerRequest request) {
                        return lookup.find(request.pathVariable("pledgeId")).then(ServerResponse.noContent().build());
                    }
                }
                """);
    };

    static final String REACTIVE = "src/main/java/com/example/e2e/reactive/";

    static final String MAIN_CLASS = "src/main/java/com/example/e2e/E2eApplication.java";

    /** #102: a WebFlux-only service's error handling: a reactive controller with request bodies and its controller advice. */
    static final IoAction WEBFLUX_ERRORS = app -> {
        Path build = app.resolve("build.gradle.kts");
        Files.writeString(build, Files.readString(build).replace("spring-boot-starter-webmvc", "spring-boot-starter-webflux"));
        Path dir = app.resolve("src/main/java/com/example/e2e/crate");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("CrateRequest.java"), """
                package com.example.e2e.crate;

                import jakarta.validation.constraints.NotBlank;

                public record CrateRequest(@NotBlank String label) {
                }
                """);
        Files.writeString(dir.resolve("CrateAnswer.java"), """
                package com.example.e2e.crate;

                public record CrateAnswer(String state) {
                }
                """);
        for (String name : List.of("CrateMissing", "CrateLate", "CrateBlocked", "CrateSealed")) {
            Files.writeString(dir.resolve(name + ".java"), """
                    package com.example.e2e.crate;

                    public class %s extends RuntimeException {
                        public %s(String message) {
                            super(message);
                        }
                    }
                    """.formatted(name, name));
        }
        Files.writeString(dir.resolve("CrateController.java"), """
                package com.example.e2e.crate;

                import jakarta.validation.Valid;
                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.PutMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;
                import org.springframework.web.reactive.function.client.WebClient;
                import reactor.core.publisher.Mono;

                @RestController
                public class CrateController {
                    private final WebClient labels = WebClient.create("http://labels");

                    @PostMapping("/crates")
                    public Mono<String> register(@Valid @RequestBody CrateRequest request) {
                        return Mono.just(request.label());
                    }

                    @PutMapping("/crates/{crateCode}")
                    public Mono<String> relabel(@PathVariable String crateCode, @RequestBody CrateRequest request) {
                        return Mono.just(crateCode + request.label());
                    }

                    @GetMapping("/crates/{crateCode}")
                    public Mono<String> show(@PathVariable String crateCode) {
                        return crateCode.isBlank() ? Mono.error(new CrateMissing("no crate code")) : Mono.just(crateCode);
                    }

                    @PostMapping("/crates/{crateCode}/seal")
                    public Mono<String> seal(@PathVariable String crateCode) {
                        return Mono.error(() -> new CrateSealed(crateCode));
                    }

                    @GetMapping("/crates/{crateCode}/label")
                    public Mono<String> label(@PathVariable String crateCode) {
                        return labels.get().uri("/labels/{code}", crateCode).retrieve().bodyToMono(String.class);
                    }

                    @GetMapping("/crates/{crateCode}/fallback-label")
                    public Mono<String> fallbackLabel(@PathVariable String crateCode) {
                        return labels.get().uri("/labels/{code}", crateCode).retrieve().bodyToMono(String.class)
                                .onErrorResume(e -> Mono.just("unlabelled"));
                    }
                }
                """);
        Files.writeString(dir.resolve("CrateErrors.java"), """
                package com.example.e2e.crate;

                import org.springframework.http.HttpStatus;
                import org.springframework.http.ProblemDetail;
                import org.springframework.http.ResponseEntity;
                import org.springframework.http.server.reactive.ServerHttpResponse;
                import org.springframework.web.bind.annotation.ExceptionHandler;
                import org.springframework.web.bind.annotation.RestControllerAdvice;
                import reactor.core.publisher.Mono;

                @RestControllerAdvice
                public class CrateErrors {
                    @ExceptionHandler(Exception.class)
                    Mono<ResponseEntity<ProblemDetail>> unexpected(Exception e) {
                        return Mono.just(ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                                .body(ProblemDetail.forStatus(HttpStatus.INTERNAL_SERVER_ERROR)));
                    }

                    @ExceptionHandler(CrateMissing.class)
                    Mono<ProblemDetail> missing(CrateMissing e) {
                        return Mono.just(ProblemDetail.forStatus(HttpStatus.NOT_FOUND));
                    }

                    @ExceptionHandler(CrateLate.class)
                    Mono<CrateAnswer> late(CrateLate e) {
                        return Mono.just(new CrateAnswer("late"));
                    }

                    @ExceptionHandler(CrateBlocked.class)
                    Mono<CrateAnswer> blocked(CrateBlocked e, ServerHttpResponse response) {
                        response.setStatusCode(HttpStatus.LOCKED);
                        return Mono.just(new CrateAnswer("blocked"));
                    }
                }
                """);
    };

    /** The e2e classpath without Spring MVC (spring-webmvc and Boot's webmvc modules): spring-webflux stays, as in a WebFlux-only service. */
    static Path withoutWebMvc(Path classpath, Path out) throws IOException {
        List<String> all = Files.readAllLines(classpath);
        List<String> kept = all.stream().filter(l -> !l.contains("webmvc")).toList();
        assertThat(kept).as("the classpath had Spring MVC").hasSizeLessThan(all.size());
        assertThat(kept).as("and Spring WebFlux").anyMatch(l -> l.contains("spring-webflux"));
        Files.write(out, kept);
        return out;
    }

    static void assertWebFluxErrorFindings(String findings) {
        assertThat(findings).as("WebFlux's property")
                .contains("Spring WebFlux errors (400 bad input, 405, 415, ...) are not RFC 9457 ProblemDetail responses")
                .contains("Set spring.webflux.problemdetails.enabled: true").doesNotContain("spring.mvc.problemdetails")
                .as("WebFlux's validation exception")
                .contains("Map WebExchangeBindException to 400").doesNotContain("MethodArgumentNotValidException")
                .contains("CrateController.relabel takes request")
                .as("a Mono<ProblemDetail> carries its status, a Mono<CrateAnswer> does not")
                .contains("Handler for CrateLate returns CrateAnswer without @ResponseStatus")
                .doesNotContain("Handler for CrateMissing").doesNotContain("returns Mono")
                .as("the status set on the reactive response").doesNotContain("Handler for CrateBlocked")
                .as("an exception signalled with Mono.error on an HTTP path is unmapped (#103)")
                .contains("CrateSealed is thrown on HTTP paths")
                .as("a non-blocking WebClient call fails into the handlers; one with onErrorResume does not (#103)")
                .contains("Failures of downstream calls (WebClient, 1× on HTTP paths, e.g. WebClient.ResponseSpec.bodyToMono in "
                        + "CrateController.label")
                .as("the trace id in error responses: proposed, not switched on (#291)")
                .contains("Error responses do not carry the trace id");
    }

    /** #51: a library jar (published OpenAPI interfaces) with a mapped interface and a composed mapping annotation. */
    static final Map<String, String> SHELF_LIBRARY = Map.of(
            "com/example/lib/shelf/ShelfApi.java", """
                    package com.example.lib.shelf;

                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RequestMapping;

                    @RequestMapping("/shelves")
                    public interface ShelfApi {
                        String SHELF = "/{shelfId}";

                        @ReadOnlyGet(SHELF)
                        String shelf(@PathVariable("shelfId") String shelfId);

                        @PostMapping(path = SHELF + "/restock")
                        String restock(@PathVariable("shelfId") String shelfId);
                    }
                    """,
            "com/example/lib/shelf/ApiController.java", """
                    package com.example.lib.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.web.bind.annotation.RestController;

                    @Target(ElementType.TYPE)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RestController
                    public @interface ApiController {
                    }
                    """,
            "com/example/lib/shelf/ReadOnlyGet.java", """
                    package com.example.lib.shelf;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;
                    import org.springframework.core.annotation.AliasFor;
                    import org.springframework.web.bind.annotation.RequestMapping;
                    import org.springframework.web.bind.annotation.RequestMethod;

                    @Target(ElementType.METHOD)
                    @Retention(RetentionPolicy.RUNTIME)
                    @RequestMapping(method = RequestMethod.GET)
                    public @interface ReadOnlyGet {
                        @AliasFor(annotation = RequestMapping.class)
                        String[] value() default {};
                    }
                    """);

    /**
     * Stand-ins for Spring Security, Spring Boot Actuator's audit types and Spring Data JPA, which are not on the e2e
     * classpath (adding them would change every scenario): only the types and members the audit scenario uses.
     */
    static final Map<String, String> AUDIT_LIBRARY_STUBS = Map.of(
            "org/springframework/security/authentication/event/AbstractAuthenticationEvent.java", """
                    package org.springframework.security.authentication.event;

                    public abstract class AbstractAuthenticationEvent extends org.springframework.context.ApplicationEvent {
                        protected AbstractAuthenticationEvent(Object source) {
                            super(source);
                        }
                    }
                    """,
            "org/springframework/security/authorization/event/AuthorizationEvent.java", """
                    package org.springframework.security.authorization.event;

                    public class AuthorizationEvent extends org.springframework.context.ApplicationEvent {
                        public AuthorizationEvent(Object source) {
                            super(source);
                        }
                    }
                    """,
            "org/springframework/security/authorization/event/AuthorizationDeniedEvent.java", """
                    package org.springframework.security.authorization.event;

                    public class AuthorizationDeniedEvent extends AuthorizationEvent {
                        public AuthorizationDeniedEvent(Object source) {
                            super(source);
                        }
                    }
                    """,
            "org/springframework/security/authorization/AuthorizationEventPublisher.java", """
                    package org.springframework.security.authorization;

                    public interface AuthorizationEventPublisher {
                    }
                    """,
            "org/springframework/boot/actuate/audit/AuditEventRepository.java", """
                    package org.springframework.boot.actuate.audit;

                    public interface AuditEventRepository {
                    }
                    """,
            "org/springframework/boot/actuate/audit/InMemoryAuditEventRepository.java", """
                    package org.springframework.boot.actuate.audit;

                    public class InMemoryAuditEventRepository implements AuditEventRepository {
                    }
                    """,
            "org/springframework/data/jpa/repository/JpaRepository.java", """
                    package org.springframework.data.jpa.repository;

                    public interface JpaRepository<T, ID> extends org.springframework.data.repository.ListCrudRepository<T, ID> {
                    }
                    """,
            "org/springframework/data/jpa/repository/Modifying.java", """
                    package org.springframework.data.jpa.repository;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Modifying {
                    }
                    """,
            "org/springframework/data/jpa/repository/Query.java", """
                    package org.springframework.data.jpa.repository;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Query {
                        String value() default "";
                    }
                    """);

    /** The stubs compiled into a jar, and a classpath file of the e2e classpath plus that jar. */
    Path auditLibraryClasspath() throws IOException {
        Path src = tmp.resolve("audit-stubs/src");
        Path out = Files.createDirectories(tmp.resolve("audit-stubs/classes"));
        List<String> args = new ArrayList<>(List.of("-d", out.toString(), "-cp",
                String.join(java.io.File.pathSeparator, Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.isBlank()).toList())));
        Map<String, String> stubs = new TreeMap<>(AUDIT_LIBRARY_STUBS);
        stubs.putAll(SECURITY_CONTEXT_STUBS);
        for (Map.Entry<String, String> e : stubs.entrySet()) {
            Path f = src.resolve(e.getKey());
            Files.createDirectories(f.getParent());
            Files.writeString(f, e.getValue());
            args.add(f.toString());
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new)))
                .as("the audit library stubs compile:\n" + err).isZero();
        // a jar, as libraries come: logast leaves class folders out of type attribution
        Path jar = tmp.resolve("audit-stubs/audit-libraries.jar");
        try (var zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(jar)); Stream<Path> s = Files.walk(out)) {
            for (Path c : s.filter(Files::isRegularFile).sorted().toList()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(out.relativize(c).toString().replace('\\', '/')));
                zip.write(Files.readAllBytes(c));
                zip.closeEntry();
            }
        }
        extraClasses = new Path[]{jar};
        Path cp = tmp.resolve("classpath-audit-libraries.txt");
        List<String> lines = new ArrayList<>(Files.readAllLines(Path.of(CLASSPATH)));
        lines.add(jar.toString());
        Files.write(cp, lines);
        return cp;
    }

    static final IoAction SHELF_AUDIT = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/shelf");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("ShelfSlot.java"), """
                package com.example.e2e.shelf;

                import org.springframework.data.annotation.Id;
                import org.springframework.data.annotation.LastModifiedBy;

                /** Audited: Spring Data fills lastModifiedBy when a slot is saved (table shelf_slot). */
                public class ShelfSlot {
                    @Id
                    private String id;
                    private String status;
                    @LastModifiedBy
                    private String lastModifiedBy;
                }
                """);
        Files.writeString(dir.resolve("ShelfSlotRepository.java"), """
                package com.example.e2e.shelf;

                import org.springframework.data.jpa.repository.JpaRepository;
                import org.springframework.data.jpa.repository.Modifying;
                import org.springframework.data.jpa.repository.Query;

                public interface ShelfSlotRepository extends JpaRepository<ShelfSlot, String> {
                    /** A bulk update: the auditing listener does not run, lastModifiedBy stays as it was. */
                    @Modifying
                    @Query("update ShelfSlot s set s.status = :status where s.id = :id")
                    int markStatus(String id, String status);

                    /** Sets the editor itself: audited. */
                    @Modifying
                    @Query("update ShelfSlot s set s.status = :status, s.lastModifiedBy = :by where s.id = :id")
                    int markStatusBy(String id, String status, String by);

                    /** A delete: no row left to say who changed it last. */
                    @Modifying
                    @Query("delete from ShelfSlot s where s.status = 'EMPTY'")
                    int purgeEmpty();
                }
                """);
        Files.writeString(dir.resolve("ShelfSlotWriter.java"), """
                package com.example.e2e.shelf;

                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.JdbcClient;
                import org.springframework.stereotype.Repository;

                @Repository
                public class ShelfSlotWriter {
                    private static final String ADD_SLOT = "insert into shelf_slot (id, status) values (?, ?)";

                    private final JdbcTemplate jdbc;
                    private final JdbcClient client;

                    public ShelfSlotWriter(JdbcTemplate jdbc, JdbcClient client) {
                        this.jdbc = jdbc;
                        this.client = client;
                    }

                    public int block(String slotId) {
                        return jdbc.update("update shelf_slot set status = 'BLOCKED' where id = ?", slotId);
                    }

                    public int release(String slotId, String by) {
                        return jdbc.update("update shelf_slot set status = 'FREE', last_modified_by = ? where id = ?", by, slotId);
                    }

                    public int add(String slotId) {
                        return client.sql(ADD_SLOT).param(slotId).param("FREE").update();
                    }
                }
                """);
        Files.writeString(dir.resolve("ShelfAuditing.java"), """
                package com.example.e2e.shelf;

                import java.util.Optional;
                import org.springframework.boot.actuate.audit.InMemoryAuditEventRepository;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.context.annotation.Profile;
                import org.springframework.data.domain.AuditorAware;

                @Configuration
                public class ShelfAuditing {
                    @Bean
                    AuditorAware<String> shelfAuditor() {
                        return () -> Optional.of("system");
                    }

                    /** Boot records logins and denied access here: in memory, bounded, gone on restart. */
                    @Bean
                    InMemoryAuditEventRepository auditEvents() {
                        return new InMemoryAuditEventRepository();
                    }

                    /** Only for local runs: what Boot recommends it for. */
                    @Bean
                    @Profile("local")
                    InMemoryAuditEventRepository localAuditEvents() {
                        return new InMemoryAuditEventRepository();
                    }
                }
                """);
        Files.writeString(dir.resolve("ShelfAccessWatch.java"), """
                package com.example.e2e.shelf;

                import java.util.concurrent.atomic.AtomicLong;
                import org.springframework.context.event.EventListener;
                import org.springframework.security.authorization.event.AuthorizationDeniedEvent;
                import org.springframework.stereotype.Component;

                /** Counts denied access, but nothing publishes authorization events. */
                @Component
                public class ShelfAccessWatch {
                    private final AtomicLong denied = new AtomicLong();

                    @EventListener
                    public void onDenied(AuthorizationDeniedEvent event) {
                        denied.incrementAndGet();
                    }
                }
                """);
    };

    /** Stand-ins for Spring Security's SecurityContextHolder, which the badge scenario reads the acting user from. */
    static final Map<String, String> SECURITY_CONTEXT_STUBS = Map.of(
            "org/springframework/security/core/Authentication.java", """
                    package org.springframework.security.core;

                    public interface Authentication extends java.security.Principal {
                    }
                    """,
            "org/springframework/security/core/context/SecurityContext.java", """
                    package org.springframework.security.core.context;

                    public interface SecurityContext {
                        org.springframework.security.core.Authentication getAuthentication();
                    }
                    """,
            "org/springframework/security/core/context/SecurityContextHolder.java", """
                    package org.springframework.security.core.context;

                    public final class SecurityContextHolder {
                        private SecurityContextHolder() {
                        }

                        public static SecurityContext getContext() {
                            return null;
                        }
                    }
                    """);

    static final IoAction BADGE_AUDIT = app -> {
        Path dir = app.resolve("src/main/java/com/example/e2e/badge");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("BadgeAuditLog.java"), """
                package com.example.e2e.badge;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;
                import org.springframework.stereotype.Component;

                /** Writes audit records as log lines on the audit logger: complete, and out the moment they are written. */
                @Component
                public class BadgeAuditLog {
                    private static final Logger AUDIT = LoggerFactory.getLogger("audit");

                    public void record(String action, String badgeId, String actor, String outcome) {
                        AUDIT.info("Badge audit record [action={}, badgeId={}, actor={}, outcome={}]", action, badgeId, actor, outcome);
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeAuditStore.java"), """
                package com.example.e2e.badge;

                import java.util.List;
                import java.util.concurrent.CopyOnWriteArrayList;
                import org.slf4j.MDC;
                import org.springframework.security.core.context.SecurityContextHolder;
                import org.springframework.stereotype.Component;

                /** Writes audit records to a store (here: in memory). */
                @Component
                public class BadgeAuditStore {
                    private final List<String> entries = new CopyOnWriteArrayList<>();

                    /** Neither the outcome nor the request it belongs to. */
                    public void note(String action, String badgeId, String actor) {
                        entries.add(actor + " " + action + " " + badgeId);
                    }

                    /** Complete: outcome and trace id passed in. */
                    public void record(String action, Object details, String actor, String outcome, String traceId) {
                        entries.add(traceId + " " + actor + " " + action + " " + details + " " + outcome);
                    }

                    /** Complete, reading the actor and the trace id itself. */
                    public void recordCurrent(String action, String badgeId, String outcome) {
                        String actor = SecurityContextHolder.getContext().getAuthentication().getName();
                        entries.add(MDC.get("traceId") + " " + actor + " " + action + " " + badgeId + " " + outcome);
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeRequest.java"), """
                package com.example.e2e.badge;

                /** What the client sends to issue a badge, its PIN included. */
                public record BadgeRequest(String badgeId, String holder, String pin) {
                }
                """);
        Files.writeString(dir.resolve("BadgeService.java"), """
                package com.example.e2e.badge;

                import java.util.Map;
                import java.util.concurrent.ConcurrentHashMap;
                import org.slf4j.MDC;
                import org.springframework.scheduling.annotation.Async;
                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class BadgeService {
                    private final Map<String, String> badges = new ConcurrentHashMap<>();
                    private final BadgeAuditLog auditLog;
                    private final BadgeAuditStore auditStore;

                    public BadgeService(BadgeAuditLog auditLog, BadgeAuditStore auditStore) {
                        this.auditLog = auditLog;
                        this.auditStore = auditStore;
                    }

                    /** The record is a log line, written before the transaction commits. */
                    @Transactional
                    public void revoke(String badgeId, String actor) {
                        badges.remove(badgeId);
                        auditLog.record("badge.revoke", badgeId, actor, "done");
                    }

                    /** The failure is recorded in the catch: the transaction rolls back and the record says so. */
                    @Transactional
                    public void suspend(String badgeId, String actor) {
                        try {
                            badges.put(badgeId, "SUSPENDED");
                        } catch (RuntimeException e) {
                            auditLog.record("badge.suspend", badgeId, actor, "failed");
                            throw e;
                        }
                    }

                    /** A record in the store, not a log line: logast cannot tell it leaves the transaction. */
                    @Transactional
                    public void renew(String badgeId, String actor) {
                        badges.put(badgeId, "ACTIVE");
                        auditStore.record("badge.renew", badgeId, actor, "done", MDC.get("traceId"));
                    }

                    /** Neither outcome nor trace id in the record. */
                    public void lock(String badgeId, String actor) {
                        badges.put(badgeId, "LOCKED");
                        auditStore.note("badge.lock", badgeId, actor);
                    }

                    /** The new PIN and the request holding the PIN go into the record; the token id does not leak it. */
                    public void changePin(String badgeId, String newPin, String tokenId, BadgeRequest request, String actor) {
                        badges.put(badgeId, newPin);
                        auditStore.record("badge.pin", newPin, actor, "done", MDC.get("traceId"));
                        auditStore.record("badge.issue", request, actor, "done", MDC.get("traceId"));
                        auditStore.record("badge.token", tokenId, actor, "done", MDC.get("traceId"));
                    }

                    /** On another thread: the store reads the security context there, which is empty. */
                    @Async
                    public void expire(String badgeId) {
                        badges.remove(badgeId);
                        auditStore.recordCurrent("badge.expire", badgeId, "done");
                    }

                    /** On another thread, with the actor read on the request thread and passed in. */
                    @Async
                    public void archive(String badgeId, String actor) {
                        badges.remove(badgeId);
                        auditStore.record("badge.archive", badgeId, actor, "done", MDC.get("traceId"));
                    }
                }
                """);
        Files.writeString(dir.resolve("BadgeController.java"), """
                package com.example.e2e.badge;

                import java.security.Principal;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RequestParam;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class BadgeController {
                    private final BadgeService badges;

                    public BadgeController(BadgeService badges) {
                        this.badges = badges;
                    }

                    @PostMapping("/badges/{badgeId}/revoke")
                    public void revoke(@PathVariable String badgeId, Principal principal) {
                        badges.revoke(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/suspend")
                    public void suspend(@PathVariable String badgeId, Principal principal) {
                        badges.suspend(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/renew")
                    public void renew(@PathVariable String badgeId, Principal principal) {
                        badges.renew(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/lock")
                    public void lock(@PathVariable String badgeId, Principal principal) {
                        badges.lock(badgeId, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/pin")
                    public void changePin(@PathVariable String badgeId, @RequestParam String newPin, @RequestParam String tokenId,
                                          @RequestBody BadgeRequest request, Principal principal) {
                        badges.changePin(badgeId, newPin, tokenId, request, principal.getName());
                    }

                    @PostMapping("/badges/{badgeId}/expire")
                    public void expire(@PathVariable String badgeId) {
                        badges.expire(badgeId);
                    }

                    @PostMapping("/badges/{badgeId}/archive")
                    public void archive(@PathVariable String badgeId, Principal principal) {
                        badges.archive(badgeId, principal.getName());
                    }
                }
                """);
        Path resources = app.resolve("src/main/resources");
        // the service's own logback file (a file appender, so the logging pack keeps it): no logger for "audit"
        Files.writeString(resources.resolve("logback-spring.xml"), """
                <configuration>
                    <appender name="FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
                        <file>logs/service.log</file>
                        <rollingPolicy class="ch.qos.logback.core.rolling.TimeBasedRollingPolicy">
                            <fileNamePattern>logs/service.%d.log</fileNamePattern>
                        </rollingPolicy>
                        <encoder>
                            <pattern>%d %level %logger %msg%n</pattern>
                        </encoder>
                    </appender>
                    <root level="INFO">
                        <appender-ref ref="FILE"/>
                    </root>
                </configuration>
                """);
        // the records are written at INFO
        Files.writeString(resources.resolve("application.properties"), "logging.level.audit=WARN\n");
    };

    static void assertBadgeFindings(String findings) {
        assertThat(findings).as("item 2: no outcome, no trace id")
                .contains("The audit records BadgeAuditStore.note writes (1 call) do not say whether the action succeeded, "
                        + "nor which request they belong to")
                .as("both passed in, or read").doesNotContain("records BadgeAuditStore.record ")
                .doesNotContain("records BadgeAuditStore.recordCurrent").doesNotContain("records BadgeAuditLog.record");
        assertThat(findings).as("item 5: a log line inside the transaction")
                .contains("The audit record record(…) in BadgeService.revoke is written inside the transaction of BadgeService.revoke")
                .as("the failure in a catch; a store").doesNotContain("in BadgeService.suspend is written inside")
                .doesNotContain("in BadgeService.renew is written inside");
        assertThat(findings).as("item 6: no logger for audit in logback-spring.xml; its level above the records")
                .contains("logback-spring.xml has no <logger name=\"audit\">")
                .contains("logging.level.audit is WARN, but audit records are written at INFO");
        assertThat(findings).as("item 7: a PIN, a request holding one; not a token id")
                .contains("in BadgeService.changePin holds a secret: newPin")
                .contains("holds a secret: request (its pin)")
                .doesNotContain("holds a secret: tokenId");
        assertThat(findings).as("item 3: the security context read on an @Async thread; not the actor passed in")
                .contains("The audit record recordCurrent(…) in BadgeService.expire reads the acting user from the security "
                        + "context on another thread")
                .doesNotContain("in BadgeService.archive reads the acting user");
    }

    /** migrate, then write the texts of the swallowed-exception fixes in the loggers package and apply them. */
    Map<String, String> migrateAndFillLoggerTexts(Path app, String classpath, IoAction prepare) throws IOException {
        migrate(app, classpath, prepare);
        long filled = editDecisions(app.resolve(".logast/decisions/messages.yaml"), root -> fillMessages(root, (hint, where) ->
                where.startsWith("src/main/java/com/example/e2e/loggers/") ? "Step failed" : null, false));
        assertThat(filled).as("messages.yaml has texts for the loggers package").isPositive();
        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", classpath);
        assertThat(third).doesNotContain("CHECK FAILED");
        Files.writeString(app.resolve("OUTPUT.txt"), Files.readString(app.resolve("OUTPUT.txt"))
                + "\n=== after writing the texts of the loggers package\n" + third);
        compile(app);
        return files(app);
    }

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

    /** #90 items 2, 6, 7: the shapes of {@link #rolloutReadinessClientsAndCachesAreReported()}. */
    static final IoAction ROLLOUT_AND_CACHES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/depot"));
        // WebClient.create() gets no Spring Boot configuration; one with its own connector is configured
        Files.writeString(dir.resolve("DepotClient.java"), """
                package com.example.e2e.depot;

                import org.springframework.http.client.reactive.ClientHttpConnector;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                public class DepotClient {
                    private final WebClient depots;

                    public DepotClient(ClientHttpConnector connector) {
                        this.depots = WebClient.builder().clientConnector(connector).baseUrl("http://depots").build();
                    }

                    public String slot(String depotId) {
                        WebClient slots = WebClient.create("http://slots");
                        return slots.get().uri("/slots/{id}", depotId).retrieve().bodyToMono(String.class).block();
                    }

                    public String depot(String depotId) {
                        return depots.get().uri("/depots/{id}", depotId).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
        // Apache HttpClient: createDefault() has no response timeout; the one with a RequestConfig is configured
        Files.writeString(dir.resolve("DepotFeeds.java"), """
                package com.example.e2e.depot;

                import java.util.concurrent.TimeUnit;
                import org.apache.hc.client5.http.config.RequestConfig;
                import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
                import org.apache.hc.client5.http.impl.classic.HttpClients;
                import org.springframework.stereotype.Component;

                @Component
                public class DepotFeeds {
                    private final CloseableHttpClient feeds = HttpClients.createDefault();
                    private final CloseableHttpClient alerts = HttpClients.custom()
                            .setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(5, TimeUnit.SECONDS).build())
                            .build();

                    public boolean ready() {
                        return feeds != null && alerts != null;
                    }
                }
                """);
        // no cache library on the classpath: Spring Boot's simple provider never evicts
        Files.writeString(dir.resolve("DepotCacheConfig.java"), """
                package com.example.e2e.depot;

                import org.springframework.cache.annotation.EnableCaching;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                @EnableCaching
                public class DepotCacheConfig {
                }
                """);
        // graceful shutdown switched off, a shutdown phase shorter than a transaction, the database in liveness
        Path yml = app.resolve("src/main/resources/application.yml");
        String text = Files.readString(yml);
        String rollout = text.replaceFirst("(?m)^spring:\n", "spring:\n  lifecycle:\n    timeout-per-shutdown-phase: 20s\n"
                + "  transaction:\n    default-timeout: 60s\n")
                + "server:\n  shutdown: immediate\n"
                + "management:\n  endpoint:\n    health:\n      group:\n        liveness:\n          include: livenessState,db\n";
        assertThat(rollout).as("the spring: block takes the lifecycle settings").contains("timeout-per-shutdown-phase");
        Files.writeString(yml, rollout);
    };

    /** #105: the shapes of {@link #idempotentCallsWithoutRetryAndNestedRetriesAreReported()}. */
    static final IoAction RATE_RETRIES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/rate"));
        Files.writeString(dir.resolve("RateConfig.java"), """
                package com.example.e2e.rate;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;

                @Configuration
                @EnableResilientMethods
                public class RateConfig {
                }
                """);
        // current: a GET a scheduled job reaches; history: a GET a request reaches; margin: a GET with @Retryable;
        // submit: a POST (a retry could book twice)
        Files.writeString(dir.resolve("RateClient.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateClient {
                    private final RestClient rest;

                    public RateClient(RestClient.Builder builder) {
                        this.rest = builder.baseUrl("http://rates").build();
                    }

                    public String current(String code) {
                        return rest.get().uri("/rates/{code}", code).retrieve().body(String.class);
                    }

                    public String history(String code) {
                        return rest.get().uri("/rates/{code}/history", code).retrieve().body(String.class);
                    }

                    @Retryable(maxRetries = 2)
                    public String margin(String code) {
                        return rest.get().uri("/margins/{code}", code).retrieve().body(String.class);
                    }

                    public void submit(String code) {
                        rest.post().uri("/quotes/{code}", code).retrieve().toBodilessEntity();
                    }
                }
                """);
        // a WebClient call with its own retry
        Files.writeString(dir.resolve("RateFeed.java"), """
                package com.example.e2e.rate;

                import java.time.Duration;
                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;
                import reactor.util.retry.Retry;

                @Component
                public class RateFeed {
                    private final WebClient client;

                    public RateFeed(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://feed").build();
                    }

                    public String latest(String code) {
                        return client.get().uri("/latest/{code}", code).retrieve().bodyToMono(String.class)
                                .retryWhen(Retry.backoff(2, Duration.ofMillis(200))).block();
                    }
                }
                """);
        // a retried method calling another retried method: the attempts multiply
        Files.writeString(dir.resolve("RateLedger.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Service;

                @Service
                public class RateLedger {
                    private final RateClient client;

                    public RateLedger(RateClient client) {
                        this.client = client;
                    }

                    @Retryable(maxRetries = 2)
                    public String record(String code) {
                        return client.margin(code);
                    }
                }
                """);
        Files.writeString(dir.resolve("RateSync.java"), """
                package com.example.e2e.rate;

                import org.springframework.scheduling.annotation.Scheduled;
                import org.springframework.stereotype.Component;

                @Component
                public class RateSync {
                    private final RateClient client;
                    private final RateFeed feed;

                    public RateSync(RateClient client, RateFeed feed) {
                        this.client = client;
                        this.feed = feed;
                    }

                    @Scheduled(fixedDelay = 60000)
                    public void refresh() {
                        System.out.println(client.current("EUR") + feed.latest("EUR"));
                    }
                }
                """);
        Files.writeString(dir.resolve("RateController.java"), """
                package com.example.e2e.rate;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class RateController {
                    private final RateClient client;
                    private final RateLedger ledger;

                    public RateController(RateClient client, RateLedger ledger) {
                        this.client = client;
                        this.ledger = ledger;
                    }

                    @GetMapping("/rates/{code}/history")
                    public String history(@PathVariable String code) {
                        return client.history(code);
                    }

                    @GetMapping("/rates/{code}/margin")
                    public String margin(@PathVariable String code) {
                        return ledger.record(code);
                    }

                    @PostMapping("/rates/{code}/quotes")
                    public void quote(@PathVariable String code) {
                        client.submit(code);
                    }

                    @GetMapping("/rates/{code}/archive")
                    public String archive(@PathVariable String code) {
                        return archive.archived(code) + spread.spread(code);
                    }
                }
                """.replace("    private final RateLedger ledger;\n", "    private final RateLedger ledger;\n    private final RateArchive archive;\n"
                + "    private final RateSpread spread;\n").replace("RateController(RateClient client, RateLedger ledger) {\n",
                "RateController(RateClient client, RateLedger ledger, RateArchive archive, RateSpread spread) {\n"
                + "        this.archive = archive;\n        this.spread = spread;\n"));
        // #109: a retry the proxy never sees (a private helper called on itself), and a call made through such a helper
        Files.writeString(dir.resolve("RateArchive.java"), """
                package com.example.e2e.rate;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateArchive {
                    private final RestClient rest = RestClient.create("http://rates");

                    public String archived(String code) {
                        return fetch(code);
                    }

                    @Retryable(maxRetries = 2)
                    private String fetch(String code) {
                        return rest.get().uri("/rates/{code}/archive", code).retrieve().body(String.class);
                    }
                }
                """);
        Files.writeString(dir.resolve("RateSpread.java"), """
                package com.example.e2e.rate;

                import org.springframework.stereotype.Component;
                import org.springframework.web.client.RestClient;

                @Component
                public class RateSpread {
                    private final RestClient rest = RestClient.create("http://rates");

                    public String spread(String code) {
                        return fetch(code);
                    }

                    private String fetch(String code) {
                        return rest.get().uri("/rates/{code}/spread", code).retrieve().body(String.class);
                    }
                }
                """);
    };

    /** #104: stand-ins for Spring Retry 2.x (not on the e2e classpath): the attributes the retry settings scenario uses. */
    static final Map<String, String> SPRING_RETRY_STUBS = Map.of(
            "org/springframework/retry/annotation/Retryable.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    @Target({ElementType.METHOD, ElementType.TYPE})
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Retryable {
                        Class<? extends Throwable>[] value() default {};

                        Class<? extends Throwable>[] retryFor() default {};

                        int maxAttempts() default 3;

                        String maxAttemptsExpression() default "";

                        Backoff backoff() default @Backoff();
                    }
                    """,
            "org/springframework/retry/annotation/Backoff.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;

                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface Backoff {
                        long value() default 1000;

                        long delay() default 0;

                        long maxDelay() default 0;

                        double multiplier() default 0;

                        String delayExpression() default "";

                        String maxDelayExpression() default "";

                        String multiplierExpression() default "";

                        boolean random() default false;
                    }
                    """,
            "org/springframework/retry/annotation/EnableRetry.java", """
                    package org.springframework.retry.annotation;

                    import java.lang.annotation.ElementType;
                    import java.lang.annotation.Retention;
                    import java.lang.annotation.RetentionPolicy;
                    import java.lang.annotation.Target;

                    @Target(ElementType.TYPE)
                    @Retention(RetentionPolicy.RUNTIME)
                    public @interface EnableRetry {
                    }
                    """);

    /** #104: the shapes of {@link #retrySettingsMoveIntoConfiguration()}. */
    static final IoAction PARCEL_RETRIES = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/parcel"));
        Files.writeString(dir.resolve("ParcelConfig.java"), """
                package com.example.e2e.parcel;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;
                import org.springframework.retry.annotation.EnableRetry;

                @Configuration
                @EnableResilientMethods
                @EnableRetry
                public class ParcelConfig {
                }
                """);
        // Spring Framework 7: two usages with the same settings share them, one with settings of its own (in seconds)
        // keeps them, one that already reads the team's own property is left alone
        Files.writeString(dir.resolve("ParcelClient.java"), """
                package com.example.e2e.parcel;

                import java.io.IOException;
                import java.util.concurrent.TimeUnit;
                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelClient {
                    @Retryable(maxRetries = 2, delay = 500)
                    public String track(String parcelId) {
                        return "in transit";
                    }

                    @Retryable(maxRetries = 2, delay = 500)
                    public String quote(String parcelId) {
                        return "4.20";
                    }

                    @Retryable(value = IOException.class, maxRetries = 5, delay = 2, multiplier = 2.0, timeUnit = TimeUnit.SECONDS)
                    public String label(String parcelId) throws IOException {
                        return "label";
                    }

                    @Retryable(maxRetriesString = "${parcel.audit.retries:1}")
                    public String audit(String parcelId) {
                        return "audited";
                    }
                }
                """);
        // Spring Retry: a backoff with a multiplier, and a bare @Retryable on the library's defaults
        Files.writeString(dir.resolve("ParcelGateway.java"), """
                package com.example.e2e.parcel;

                import org.springframework.retry.annotation.Backoff;
                import org.springframework.retry.annotation.Retryable;
                import org.springframework.stereotype.Component;

                @Component
                public class ParcelGateway {
                    @Retryable(retryFor = IllegalStateException.class, maxAttempts = 4, backoff = @Backoff(delay = 200, multiplier = 1.5))
                    public void send(String parcelId) {
                        System.out.println(parcelId);
                    }

                    @Retryable
                    public void cancel(String parcelId) {
                        System.out.println(parcelId);
                    }
                }
                """);
    };

    /** #90 item 5, the retry follow-up and the WebClient.Builder: the shapes of {@link #poisonMessagesNestedRetriesAndWebClientTimeouts()}. */
    static final IoAction STOCK = app -> {
        Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/stock"));
        Files.writeString(dir.resolve("StockConfig.java"), """
                package com.example.e2e.stock;

                import org.springframework.context.annotation.Configuration;
                import org.springframework.resilience.annotation.EnableResilientMethods;

                @Configuration
                @EnableResilientMethods
                public class StockConfig {
                }
                """);
        // reserve joins book's transaction: its retries run in a transaction already marked rollback-only; release has
        // a transaction of its own per attempt; restock is not called inside a transaction
        Files.writeString(dir.resolve("StockWriter.java"), """
                package com.example.e2e.stock;

                import org.springframework.resilience.annotation.Retryable;
                import org.springframework.stereotype.Component;
                import org.springframework.transaction.annotation.Propagation;
                import org.springframework.transaction.annotation.Transactional;

                @Component
                public class StockWriter {
                    @Retryable(maxRetries = 2)
                    @Transactional
                    public int reserve(String itemId, int quantity) {
                        return quantity;
                    }

                    @Retryable(maxRetries = 2)
                    @Transactional(propagation = Propagation.REQUIRES_NEW)
                    public int release(String itemId) {
                        return 0;
                    }

                    @Retryable(maxRetries = 2)
                    @Transactional
                    public int restock(String itemId) {
                        return 1;
                    }
                }
                """);
        Files.writeString(dir.resolve("StockLedger.java"), """
                package com.example.e2e.stock;

                import org.springframework.stereotype.Service;
                import org.springframework.transaction.annotation.Transactional;

                @Service
                public class StockLedger {
                    private final StockWriter writer;

                    public StockLedger(StockWriter writer) {
                        this.writer = writer;
                    }

                    @Transactional
                    public int book(String itemId, int quantity) {
                        return writer.reserve(itemId, quantity) + writer.release(itemId);
                    }

                    public int refill(String itemId) {
                        return writer.restock(itemId);
                    }
                }
                """);
        // onReturn is requeued forever when it throws; onAudit acknowledges itself; StockRejects rejects for good
        Files.writeString(dir.resolve("StockEvents.java"), """
                package com.example.e2e.stock;

                import org.springframework.amqp.rabbit.annotation.RabbitListener;
                import org.springframework.stereotype.Component;

                @Component
                public class StockEvents {
                    private final StockLedger ledger;

                    public StockEvents(StockLedger ledger) {
                        this.ledger = ledger;
                    }

                    @RabbitListener(queues = "stock-returns")
                    public void onReturn(String itemId) {
                        ledger.refill(itemId);
                    }

                    @RabbitListener(queues = "stock-audits", ackMode = "MANUAL")
                    public void onAudit(String itemId) {
                        ledger.refill(itemId);
                    }
                }
                """);
        Files.writeString(dir.resolve("StockRejects.java"), """
                package com.example.e2e.stock;

                import org.springframework.amqp.AmqpRejectAndDontRequeueException;
                import org.springframework.amqp.rabbit.annotation.RabbitListener;
                import org.springframework.stereotype.Component;

                @Component
                public class StockRejects {
                    @RabbitListener(queues = "stock-rejects")
                    public void onReject(String itemId) {
                        if (itemId.isBlank()) {
                            throw new AmqpRejectAndDontRequeueException("blank item id");
                        }
                    }
                }
                """);
        // a WebClient built from the builder Spring Boot injects: the timeout properties reach it
        Files.writeString(dir.resolve("StockFeed.java"), """
                package com.example.e2e.stock;

                import org.springframework.stereotype.Component;
                import org.springframework.web.reactive.function.client.WebClient;

                @Component
                public class StockFeed {
                    private final WebClient client;

                    public StockFeed(WebClient.Builder builder) {
                        this.client = builder.baseUrl("http://stock").build();
                    }

                    public String level(String itemId) {
                        return client.get().uri("/levels/{id}", itemId).retrieve().bodyToMono(String.class).block();
                    }
                }
                """);
    };

    /** The scenario's build declares Spring Boot {@code version}. */
    static IoAction bootVersion(String version) {
        return app -> {
            Path build = app.resolve("build.gradle.kts");
            String text = Files.readString(build);
            String declared = text.replace("plugins { java }", "plugins {\n    java\n    id(\"org.springframework.boot\") version \""
                    + version + "\"\n}");
            assertThat(declared).as("the scenario declares the target Spring Boot version").isNotEqualTo(text);
            Files.writeString(build, declared);
        };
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

    /**
     * e2e/platform as the receiver of a shape export rebuilds it: the company library (outside the public groups) with
     * its words replaced as the export's mapping says, the public stand-ins as they are.
     */
    static Path platformAsExported(Path mappingFile) throws IOException {
        Map<String, String> alias = new HashMap<>();
        for (String line : Files.readAllLines(mappingFile)) {
            int eq = line.indexOf(" = ");
            if (!line.startsWith("#") && eq > 0) {
                alias.put(line.substring(eq + 3), line.substring(0, eq));
            }
        }
        java.util.regex.Pattern word = java.util.regex.Pattern.compile("[A-Z]+(?![a-z])|[A-Z]?[a-z]+|[0-9]+");
        java.util.function.UnaryOperator<String> mapId = id -> javax.lang.model.SourceVersion.isKeyword(id) || id.equals("record")
                ? id : word.matcher(id).replaceAll(m -> {
            String w = m.group();
            String a = alias.get(w.toLowerCase(Locale.ROOT));
            return a == null ? w : w.length() > 1 && w.equals(w.toUpperCase(Locale.ROOT)) ? a.toUpperCase(Locale.ROOT)
                    : Character.isUpperCase(w.charAt(0)) ? Character.toUpperCase(a.charAt(0)) + a.substring(1) : a;
        });
        Path out = Files.createTempDirectory("logast-e2e-platform-shape");
        List<String> args = new ArrayList<>(List.of("-d", out.resolve("classes").toString()));
        try (Stream<Path> s = Files.walk(BEFORE.resolveSibling("platform"))) {
            for (Path f : s.filter(p -> p.toString().endsWith(".java")).toList()) {
                String text = Files.readString(f).replaceAll("(?s)/\\*.*?\\*/", "");
                String name = f.getFileName().toString().replace(".java", "");
                java.util.regex.Matcher pkg = java.util.regex.Pattern.compile("package\\s+([\\w.]+)").matcher(text);
                if (pkg.find() && !dev.logast.ShapeExport.publicName(pkg.group(1), List.of())) {
                    text = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*").matcher(text).replaceAll(m -> mapId.apply(m.group()));
                    name = mapId.apply(name);
                }
                Path dst = out.resolve("src").resolve(pkg.group(1)).resolve(name + ".java");
                Files.createDirectories(dst.getParent());
                Files.writeString(dst, text);
                args.add(dst.toString());
            }
        }
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        assertThat(ToolProvider.getSystemJavaCompiler().run(null, null, err, args.toArray(String[]::new))).as(err.toString()).isZero();
        return out.resolve("classes");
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

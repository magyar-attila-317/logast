package dev.logast.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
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

/** #397: e2e scenarios: apply itself: setup, steps, decisions, dry runs, the logging pack on the sample service. */
abstract class E2eApplyScenarios extends E2eBase {

    @Test
    void migrationMatchesTheGoldenSnapshot() throws IOException {
        golden(EXPECTED, migrate(tmp.resolve("app"), CLASSPATH, app -> {
        }));
    }

    /**
     * #7 (metamorphic relation): a class unrelated to the rest (its own package, nothing calls it, it calls nothing of
     * the service) changes nothing in the other files: every source file of e2e/before migrates exactly as in the main
     * snapshot. Catches leaks between files (a rule that sees a callee it should not, a shared counter, a key that
     * collides).
     */
    @Test
    void anUnrelatedClassChangesNothingElse() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/unrelated"));
            Files.writeString(dir.resolve("WeatherCache.java"), """
                    package com.example.e2e.unrelated;

                    import java.util.HashMap;
                    import java.util.Map;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    public class WeatherCache {
                        private static final Logger log = LoggerFactory.getLogger(WeatherCache.class);
                        private final Map<String, Integer> temperatures = new HashMap<>();

                        public void put(String city, int celsius) {
                            temperatures.put(city, celsius);
                            log.debug("Cached temperature for " + city);
                        }
                    }
                    """);
        });
        Map<String, String> expected = files(EXPECTED);
        List<String> differ = new ArrayList<>();
        for (var e : expected.entrySet()) {
            if (e.getKey().startsWith("src/") && !e.getValue().equals(actual.get(e.getKey()))) {
                differ.add(e.getKey());
            }
        }
        assertThat(differ).as("source files that migrate differently next to an unrelated class").isEmpty();
    }

    /**
     * #7 (metamorphic relation): the order logast visits the files in changes nothing. With the files analysed in
     * reverse order, every source file of e2e/before migrates exactly as in the main snapshot. Catches a rule that
     * keeps state across files (a first-seen name, a counter, a key chosen by whichever file came first).
     */
    @Test
    void theFileOrderChangesNothing() throws IOException {
        System.setProperty(dev.logast.parse.ProjectParser.REVERSE_ORDER, "true");
        Map<String, String> actual;
        try {
            actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            });
        } finally {
            System.clearProperty(dev.logast.parse.ProjectParser.REVERSE_ORDER);
        }
        Map<String, String> expected = files(EXPECTED);
        List<String> differ = new ArrayList<>();
        for (var e : expected.entrySet()) {
            if (e.getKey().startsWith("src/") && !e.getValue().equals(actual.get(e.getKey()))) {
                differ.add(e.getKey());
            }
        }
        assertThat(differ).as("source files that migrate differently when the files are visited in reverse order").isEmpty();
    }

    /**
     * #7 (metamorphic relation): a call through an interface with a single implementation migrates like the direct
     * call. PledgeController gets OrderService behind an interface of its three public methods; mapped back (the field
     * and parameter type, the import, the implements clause), every source file equals the main snapshot. Catches a rule
     * that loses a callee, an MDC key or a value when the call goes through interface dispatch.
     */
    @Test
    void aCallThroughASingleImplementationInterfaceMigratesLikeTheDirectCall() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path order = app.resolve("src/main/java/com/example/e2e/order");
            Files.writeString(order.resolve("Orders.java"), """
                    package com.example.e2e.order;

                    public interface Orders {
                        void placeAndReward(Order order);

                        void place(Order order);

                        void ship(java.util.List<Order> orders, int batchNumber);
                    }
                    """);
            Path service = order.resolve("OrderService.java");
            Files.writeString(service, Files.readString(service).replace("public class OrderService {", "public class OrderService implements Orders {"));
            Path controller = app.resolve("src/main/java/com/example/e2e/web/PledgeController.java");
            Files.writeString(controller, Files.readString(controller).replace("import com.example.e2e.order.OrderService;",
                    "import com.example.e2e.order.Orders;").replace("private final OrderService orders;", "private final Orders orders;")
                    .replace("PledgeRepository repository, OrderService orders)", "PledgeRepository repository, Orders orders)"));
        });
        Map<String, String> expected = files(EXPECTED);
        List<String> differ = new ArrayList<>();
        for (var e : expected.entrySet()) {
            if (!e.getKey().startsWith("src/")) {
                continue;
            }
            String got = actual.get(e.getKey());
            if (got != null) {
                got = got.replace("public class OrderService implements Orders {", "public class OrderService {")
                        .replace("import com.example.e2e.order.Orders;", "import com.example.e2e.order.OrderService;")
                        .replace("private final Orders orders;", "private final OrderService orders;")
                        .replace("PledgeRepository repository, Orders orders)", "PledgeRepository repository, OrderService orders)");
            }
            if (!e.getValue().equals(got)) {
                differ.add(e.getKey());
            }
        }
        assertThat(differ).as("source files that migrate differently when the call goes through an interface").isEmpty();
    }

    /**
     * #7 ("behaviour preserved"): with the logging pack alone, a migration changes only observability code. Every Java
     * file of e2e/before, compared with its migrated version after both are reduced to the statements that are not
     * logging, MDC, metrics or observation code (comments, imports, blank lines and braces dropped: MDC and observation
     * wrappers move a body into a block or lambda without changing what it does), must be the same. Other packs change
     * behaviour on purpose (a cause kept, a timeout set, a retry added) and are not part of this check.
     */
    @Test
    void theLoggingPackChangesOnlyObservabilityCode() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [logging]"));
        });
        Map<String, String> before = files(BEFORE);
        List<String> changed = new ArrayList<>();
        for (var e : before.entrySet()) {
            if (!e.getKey().endsWith(".java") || !actual.containsKey(e.getKey())) {
                continue;
            }
            List<String> was = behaviour(e.getValue());
            List<String> now = behaviour(actual.get(e.getKey()));
            if (!was.equals(now)) {
                List<String> gone = new ArrayList<>(was);
                gone.removeAll(now);
                List<String> added = new ArrayList<>(now);
                added.removeAll(was);
                changed.add(e.getKey() + "\n  gone:  " + gone + "\n  added: " + added);
            }
        }
        assertThat(changed).as("non-observability statements the logging pack changed").isEmpty();
        // the check sees a real change: one call swapped in a migrated file
        String job = actual.get("src/main/java/com/example/e2e/pledge/PledgeCleanupJob.java");
        assertThat(behaviour(job.replace("findOpen()", "findAll()"))).as("a changed call is a behaviour change")
                .isNotEqualTo(behaviour(job));
    }

    /**
     * #120: a WARN / ERROR or outcome line that leaves out the business id its method has at hand gets it: one
     * candidate is added ([orderId={}] before the exception); two are a decision; an id MDC already carries is not
     * repeated. Every file must equal e2e/expected-log-id-missing.
     */
    @Test
    void aLogLineGetsTheIdItsMethodHasAtHand() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/settlement"));
            Files.writeString(dir.resolve("SettlementDesk.java"), """
                    package com.example.e2e.settlement;

                    import com.example.e2e.logging.MdcScope;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class SettlementDesk {
                        private static final Logger log = LoggerFactory.getLogger(SettlementDesk.class);

                        public void settle(String orderId, long amountCents) {
                            try {
                                charge(amountCents);
                            } catch (IllegalStateException e) {
                                log.warn("Order settlement failed", e);
                            }
                        }

                        public void reconcile(String orderId, String pledgeId) {
                            log.error("Pledge reconciliation failed");
                        }

                        public void close(String orderId) {
                            try (var mdc = MdcScope.of("orderId", orderId)) {
                                log.warn("Order closing failed");
                            }
                        }

                        private void charge(long amountCents) {
                            if (amountCents < 0) {
                                throw new IllegalStateException("negative amount");
                            }
                        }
                    }
                    """);
        });
        String desk = actual.get("src/main/java/com/example/e2e/settlement/SettlementDesk.java");
        assertThat(desk).as("one candidate: added, the value before the exception")
                .contains("log.warn(\"Order settlement failed [orderId={}]\", orderId, e);")
                .as("two candidates: a decision, the line unchanged").contains("log.error(\"Pledge reconciliation failed\");")
                .as("MDC carries it: not repeated").contains("log.warn(\"Order closing failed\");");
        assertThat(actual.get("FINDINGS.txt")).as("the two-candidate line is reported")
                .contains("LOG_ID_MISSING  src/main/java/com/example/e2e/settlement/SettlementDesk.java:");
        golden(EXPECTED.resolveSibling("expected-log-id-missing"), actual);
    }

    /**
     * #122: one command adopts logast. e2e/before without logast.yml and without a classpath file, a clean git repo:
     * {@code logast apply .} with no flag reads the classpath (a stand-in gradlew writes it; no Gradle run in the test),
     * writes logast.yaml (every pack, the support classes copied in) and changes the code; the result compiles, settles
     * in one pass and leaves no "check the starter resolves" step. #131: a second apply on the uncommitted result runs and
     * changes nothing; a file edited after it, or one logast did not write, blocks it (--force goes on); once committed it changes nothing.
     */
    @Test
    void oneCommandOnAServiceWithNothingSetUp() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Files.delete(app.resolve("logast.yml"));
        Path gradlew = app.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\nmkdir -p .logast\ncp '" + CLASSPATH + "' .logast/classpath-main.txt\n");
        assertThat(gradlew.toFile().setExecutable(true)).isTrue();
        git(app, "init", "--quiet");
        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "before");

        String first = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as(first + STDERR).isZero();
        assertThat(app.resolve(".logast/classpath-main.txt")).as("the classpath, read by apply itself").exists();
        String policy = Files.readString(app.resolve("logast.yaml"));
        assertThat(policy).as("the policy apply wrote: every pack, the defaults written out")
                .contains("packs: [logging, tracing, metrics, resilience, errors, audit]", "keyStyle: camel",
                        "rewriteExistingMessages: true", "structuredFormat: ecs   # what this service already uses", "vocabulary:")
                .doesNotContain("\nsupport:");
        assertThat(app.resolve("src/main/java/com/example/e2e/logging/MdcScope.java")).as("support classes copied in (vendor)").exists();
        assertThat(Files.readString(app.resolve("build.gradle.kts"))).as("no starter to publish").doesNotContain("logging-support");
        assertThat(first).as("no publishing step").doesNotContain("resolves");
        assertThat(first).as("#122: what was done, then what is optional, with one pointer; no required step\n" + first)
                .containsSubsequence("Set up: logast.yaml written (", "classpath read with Gradle (", "✓ ", "review: git diff",
                        "Worth a look (optional) — the service works without these:", "→ logast review", "→ logast scan .")
                .doesNotContain("logast vocabulary .").doesNotContain("--auto --write").doesNotContain("Waiting on you")
                .doesNotContain("can't continue");
        String trace = Files.readString(app.resolve(".logast/reports/apply-trace.txt"));
        String afterPass1 = trace.contains("== pass 2") ? trace.substring(trace.indexOf("== pass 2")) : "";
        assertThat(afterPass1).as("pass 2 of the first apply applies nothing:\n" + trace).doesNotContain("applying");

        // #131: apply → review → apply again, without a commit: the first apply's own changes do not block it
        STDERR.setLength(0);
        String again = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as("#131: logast's own uncommitted changes don't count\n" + again + STDERR).isZero();
        assertThat(again).as("the second apply changes nothing").contains("nothing to change");
        List<String> logastChanged = git(app, "diff", "--name-only", "--", "src").lines().toList();
        assertThat(logastChanged).as("the first apply's changes are still uncommitted").isNotEmpty();
        // a file logast changed, edited afterwards, is the user's change
        Path edited = app.resolve(logastChanged.get(0));
        String asApplied = Files.readString(edited);
        Files.writeString(edited, asApplied + "// edited after apply\n");
        STDERR.setLength(0);
        String refused = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as("a file edited after apply: refused\n" + refused + STDERR).isEqualTo(2);
        assertThat(STDERR.toString()).contains("uncommitted changes (" + logastChanged.get(0) + ")").contains("--force");
        Files.writeString(edited, asApplied);
        // a tracked file logast did not change
        String untouchedName = git(app, "ls-files", "src").lines().filter(f -> f.endsWith(".java") && !logastChanged.contains(f)).findFirst().orElseThrow();
        Path untouched = app.resolve(untouchedName);
        String original = Files.readString(untouched);
        Files.writeString(untouched, original + "// edited\n");
        STDERR.setLength(0);
        refused = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as("a file logast never wrote: refused\n" + refused + STDERR).isEqualTo(2);
        assertThat(STDERR.toString()).contains("uncommitted changes (" + untouchedName + ")");
        run(app, "apply", app.toString(), "--force");
        assertThat(LAST_EXIT).as("--force writes anyway").isZero();
        Files.writeString(untouched, original);

        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "logast apply");
        String second = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).isZero();
        assertThat(second).as("a second apply changes nothing").contains("nothing to change")
                .as("#317: and leaves nothing out as changed back by hand").doesNotContain("Left as you changed them");
        assertThat(git(app, "status", "--porcelain")).as("nothing for git either").isEmpty();
        assertThat(first + second).doesNotContain("CHECK FAILED");
        compile(app);

        // #249: the apply undone with git, then a build file changed (a revert of what an apply added, a pulled dependency
        // change): the classpath .logast kept is older than the build, so the next apply reads it again first, else it
        // would decide what the build needs from dependencies the build no longer has
        git(app, "reset", "--quiet", "--hard", "HEAD~1");
        Path build = app.resolve("build.gradle.kts");
        Files.writeString(build, Files.readString(build) + "\n// dependencies reviewed\n");
        git(app, "commit", "--quiet", "-am", "build change");
        STDERR.setLength(0);
        String redo = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as(redo + STDERR).isZero();
        assertThat(redo).as(redo).contains("classpath read again with Gradle, build.gradle.kts changed since it was read (");
        compile(app);
    }

    /**
     * #127: the support jar was published where the service's build resolves from (install.sh): the classpath run says
     * so ({@code .logast/support-resolvable.txt}) and apply, with nothing chosen in logast.yaml, adds the jar instead of
     * copying its classes in, and no repository line (the build already reaches it). The stand-in gradlew answers as
     * the classpath init script does; once the build names the starter, its classes are on the classpath it writes.
     */
    @Test
    void aSupportJarTheBuildResolvesIsAddedAsADependency() throws IOException {
        Path app = serviceWithoutSetup(true);

        String first = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as(first + STDERR).isZero();
        String build = Files.readString(app.resolve("build.gradle.kts"));
        assertThat(build).as("the starter, from the build's own repositories")
                .contains("implementation(\"dev.logast:logging-support:" + dev.logast.policy.Policy.Support.releaseVersion() + "\")")
                .doesNotContain("maven").doesNotContain("repositories");
        assertThat(app.resolve("src/main/java/com/example/e2e/logging")).as("nothing copied in").doesNotExist();
        assertThat(Files.readString(app.resolve("logast.yaml"))).as("a decision of this machine: not written down").doesNotContain("\nsupport:");
        assertThat(first + STDERR).as("it resolves: nothing to check, nothing to publish")
                .doesNotContain("resolves").doesNotContain("isn't in this build's repositories").doesNotContain("CHECK FAILED");

        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "logast apply");
        String second = run(app, "apply", app.toString());
        assertThat(second).as("a second apply changes nothing").contains("nothing to change");
        compile(app, "UTF-8", PLATFORM, Path.of(System.getProperty("logast.e2e.support")));
    }

    /** #127: the classpath run could not resolve the support jar: its classes are copied in, with the one line on how to wire it in. */
    @Test
    void aSupportJarTheBuildCannotResolveIsCopiedInWithAHint() throws IOException {
        Path app = serviceWithoutSetup(false);

        String first = run(app, "apply", app.toString());
        assertThat(LAST_EXIT).as(first + STDERR).isZero();
        assertThat(app.resolve("src/main/java/com/example/e2e/logging/MdcScope.java")).as("copied in (vendor)").exists();
        assertThat(Files.readString(app.resolve("build.gradle.kts"))).doesNotContain("logging-support");
        assertThat(first).as("one line in the Set up header: publish it to wire it in")
                .containsOnlyOnce("the support jar isn't in this build's repositories: publish it (install.sh) to wire it in instead");
        compile(app);
    }

    /**
     * #117: the first apply adds dependencies (the OpenTelemetry starter, logging-support) whose types setup decisions
     * depend on (service identity's OTel attributes and meter tags, the support classes that need Micrometer). Before
     * the classpath logast reads has them, those decisions come out one apply late. When apply refreshed the classpath
     * itself, it runs one more round with it: a second apply changes nothing. The refresh is a stand-in gradlew that
     * writes the full classpath (no Gradle run in the test); the service starts without Micrometer and OpenTelemetry.
     */
    @Test
    void anApplyThatAddsDependenciesSettlesWithTheRefreshedClasspath() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        List<String> full = Files.readAllLines(Path.of(CLASSPATH));
        Path cp = app.resolve(".logast/classpath-main.txt");
        Files.createDirectories(cp.getParent());
        Files.write(cp, full.stream().filter(l -> !l.contains("micrometer") && !l.contains("opentelemetry")).toList());
        Path fullCp = tmp.resolve("full-classpath.txt");
        Files.write(fullCp, full);
        Path gradlew = app.resolve("gradlew");
        // #126: a real Gradle prints JVM warnings on stderr: noise when it worked
        Files.writeString(gradlew, "#!/bin/sh\necho 'WARNING: java.lang.System::load has been called' >&2\n"
                + "cp '" + fullCp + "' .logast/classpath-main.txt\n");
        assertThat(gradlew.toFile().setExecutable(true)).isTrue();

        STDERR.setLength(0);
        String first = runDefault(app, "apply", app.toString(), "--auto", "--write");
        assertThat(first).as("the dependencies changed and the classpath refreshed: one more round, with what the new types allow\n" + first)
                .contains("one more round with the refreshed classpath");
        // #126: one summary, and it counts both runs: every file that differs from the service as it was
        java.util.regex.Matcher done = java.util.regex.Pattern.compile("(?m)^✓ (\\d+) changes? in (\\d+) files?").matcher(first);
        assertThat(done.find()).as(first).isTrue();
        String changes = done.group(1);
        int files = Integer.parseInt(done.group(2));
        assertThat(done.find()).as("one summary for both runs\n" + first).isFalse();
        long differ;
        try (Stream<Path> s = Files.walk(app)) {   // every file, the copied support classes too (files() leaves them out)
            differ = s.filter(Files::isRegularFile).map(p -> app.relativize(p).toString().replace('\\', '/'))
                    // #321: logast.yml only gained the two lines naming its schema: not a change of the migration
                    .filter(rel -> !rel.startsWith(".logast/") && !rel.equals("gradlew") && !rel.equals("logast.yml"))
                    .filter(rel -> {
                        try {
                            Path was = BEFORE.resolve(rel);
                            return !Files.exists(was) || Files.mismatch(was, app.resolve(rel)) >= 0;
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }).count();
        }
        assertThat(files).as("the files of both runs\n" + first).isEqualTo((int) differ);
        assertThat(Files.readString(app.resolve(dev.logast.LogastDir.LAST_APPLY)))
                .as("last-apply.txt: both runs too").startsWith(changes + " change");
        System.out.println(first);   // the sample in the report
        assertThat(first).as("ids and file lists only with --verbose").doesNotContainPattern("(?m)^applied \\(").doesNotContainPattern("(?m)^files \\(");
        assertThat(first + STDERR).as("a Gradle run that worked stays quiet").doesNotContain("WARNING: java.lang");
        String second = run(app, "apply", app.toString(), "--auto", "--write", "--verbose");
        assertThat(second).as("settled in that one apply").contains("nothing to change").contains("applied (0):").contains("files (0):");
    }

    /** #126: a nested Gradle run that fails shows what Gradle printed (it is captured, and hidden only when it works). */
    @Test
    void aFailingClasspathRunShowsWhatGradlePrinted() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path gradlew = app.resolve("gradlew");
        Files.writeString(gradlew, "#!/bin/sh\necho 'Cannot find a Java installation matching languageVersion=99' >&2\nexit 1\n");
        assertThat(gradlew.toFile().setExecutable(true)).isTrue();
        STDERR.setLength(0);
        run(app, "apply", app.toString(), "--auto", "--write");
        assertThat(LAST_EXIT).isEqualTo(2);
        assertThat(STDERR.toString()).contains("Cannot find a Java installation matching languageVersion=99").contains("Gradle failed (exit 1)")
                .as("not a broken jar: no hint about one").doesNotContain("empty or broken");

        // an empty jar in ~/.m2 or the Gradle cache (an interrupted download): Gradle's error, then what to do about it
        Files.writeString(gradlew, "#!/bin/sh\necho 'Could not resolve all files for configuration: "
                + "java.util.zip.ZipException: zip file is empty' >&2\nexit 1\n");
        STDERR.setLength(0);
        run(app, "apply", app.toString(), "--auto", "--write");
        assertThat(LAST_EXIT).isEqualTo(2);
        assertThat(STDERR.toString()).contains("zip file is empty").contains(ClasspathCmd.BROKEN_JAR);
    }

    @Test
    void aBrokenJarIsRecognisedInGradlesOutput() {
        assertThat(ClasspathCmd.brokenJar("> error in opening zip file")).isTrue();
        assertThat(ClasspathCmd.brokenJar("java.util.zip.ZipException: invalid LOC header")).isTrue();
        assertThat(ClasspathCmd.brokenJar("Could not find a Java toolchain")).isFalse();
    }

    /**
     * #112: the whole e2e service with logging.keyStyle: dotted keeps every invariant (one pass, a second apply changes
     * nothing, no CHECK FAILED, compiles): a value MDC carries under run.code leaves a [runCode={}] / [run.code={}]
     * suffix like it does under camel (the key names the Java value runCode). Every file must equal
     * e2e/expected-key-style-dotted.
     */
    @Test
    void dottedKeyStyleKeepsTheInvariants() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("keyStyle: camel", "keyStyle: dotted"));
        });
        assertThat(actual.get("src/main/java/com/example/e2e/job/BaseRunJob.java")).contains("MdcScope.of(\"run.code\", runCode)");
        assertThat(actual.get("src/main/java/com/example/e2e/job/PublishRunJob.java")).as("MDC carries run.code: not in the messages")
                .contains("log.info(\"Publishing started\");").doesNotContain("run.code={}");
        golden(EXPECTED.resolveSibling("expected-key-style-dotted"), actual);
    }

    /**
     * #18: one line logs a plain [order=…], another the property order.id: the search index maps order as an object
     * and rejects the first line (Elasticsearch expands dotted names; Boot's ECS format nests them). Reported, with
     * both places. (keyStyle: keep: the keys as written; dotted is #112.) Every file must equal
     * e2e/expected-key-nesting-conflict.
     */
    @Test
    void aFieldNextToItsDottedSubFieldIsReported() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("keyStyle: camel", "keyStyle: keep"));
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/shipment"));
            Files.writeString(dir.resolve("ShipmentLog.java"), """
                    package com.example.e2e.shipment;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class ShipmentLog {
                        private static final Logger log = LoggerFactory.getLogger(ShipmentLog.class);

                        public void shipped(String order, String shipmentId) {
                            log.info("Shipment sent [order={}]", order);
                            log.atInfo().addKeyValue("order.id", shipmentId).log("Shipment confirmed");
                        }
                    }
                    """);
        });
        assertThat(actual.get("FINDINGS.txt")).as("the plain order next to the property order.id")
                .contains("REPORT-ONLY  LOG_KEY_NESTING_CONFLICT  src/main/java/com/example/e2e/shipment/ShipmentLog.java:12")
                .contains("also fixes: LOG_KEY_NESTING_CONFLICT src/main/java/com/example/e2e/shipment/ShipmentLog.java:13");
        golden(EXPECTED.resolveSibling("expected-key-nesting-conflict"), actual);
    }

    /**
     * #21: BUSINESS_EVENT_UNMEASURED reads the wording a team really uses: the phrasing variants ("Starting X" …
     * "Finished X") and "Processing X" with X's completion in the same method ("Ledger import done"). "Processing X"
     * alone (a per-item line) is no business event, and it is not a phrasing variant: the line keeps its words. Every
     * file must equal e2e/expected-business-event-wording.
     */
    @Test
    void businessEventsInTheTeamsOwnWording() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/ledger"));
            Files.writeString(dir.resolve("LedgerJobs.java"), """
                    package com.example.e2e.ledger;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class LedgerJobs {
                        private static final Logger log = LoggerFactory.getLogger(LedgerJobs.class);

                        public void syncRefunds() {
                            log.info("Starting refund sync");
                            work();
                            log.info("Finished refund sync");
                        }

                        public void importLedger() {
                            log.info("Processing ledger import");
                            work();
                            log.info("Ledger import done");
                        }

                        public void touchOrders() {
                            log.info("Processing order batch");
                            work();
                        }

                        private void work() {
                        }
                    }
                    """);
        });
        String jobs = actual.get("src/main/java/com/example/e2e/ledger/LedgerJobs.java");
        assertThat(jobs).as("both wordings are business events: each is counted")
                .contains("ObservedContext.entrypoint(LedgerMetrics.REFUND_SYNC)")
                .contains("ObservedContext.entrypoint(LedgerMetrics.LEDGER_IMPORT)")
                .as("\"Processing X\" alone is no business event, and keeps its words").doesNotContain("ORDER_BATCH")
                .contains("\"Processing order batch\"");
        golden(EXPECTED.resolveSibling("expected-business-event-wording"), actual);
    }

    /**
     * #274: two packages that end in {@code event} each get their own {@code EventMetrics} catalog. A metric first used
     * in {@code alpha.event} lives in alpha's catalog; {@code beta.event} uses it next to its own catalog, and a third
     * package uses both. Importing a catalog by its simple name would hide beta's own {@code EventMetrics}, or import
     * two classes of the same name: such a catalog is named by its full name. The result compiles.
     */
    @Test
    void catalogsOfTheSameNameInSeveralPackagesAreNamedByPackage() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            // package, class, the business events it runs (one method each)
            for (String[] c : new String[][]{{"alpha.event", "AlphaHandler", "refund sync"},
                    {"beta.event", "BetaHandler", "refund sync", "ledger import"}, {"gamma", "GammaHandler", "refund sync", "ledger import"}}) {
                Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/" + c[0].replace('.', '/')));
                StringBuilder methods = new StringBuilder();
                for (int i = 2; i < c.length; i++) {
                    methods.append("""

                                public void run%d() {
                                    log.info("Starting %s");
                                    work();
                                    log.info("Finished %s");
                                }
                            """.formatted(i - 1, c[i], c[i]));
                }
                Files.writeString(dir.resolve(c[1] + ".java"), """
                        package com.example.e2e.%s;

                        import org.slf4j.Logger;
                        import org.slf4j.LoggerFactory;
                        import org.springframework.stereotype.Component;

                        @Component
                        public class %s {
                            private static final Logger log = LoggerFactory.getLogger(%s.class);
                        %s
                            private void work() {
                            }
                        }
                        """.formatted(c[0], c[1], c[1], methods));
            }
        });
        String base = "src/main/java/com/example/e2e/";
        assertThat(actual).as("one EventMetrics per event package").containsKeys(base + "alpha/event/EventMetrics.java",
                base + "beta/event/EventMetrics.java");
        assertThat(actual.get(base + "beta/event/BetaHandler.java")).as("alpha's catalog next to beta's own: full name, no import")
                .contains("com.example.e2e.alpha.event.EventMetrics.REFUND_SYNC")
                .doesNotContain("import com.example.e2e.alpha.event.EventMetrics;");
        assertThat(actual.get(base + "beta/event/BetaHandler.java")).as("beta's own catalog by its simple name")
                .contains("ObservedContext.entrypoint(EventMetrics.LEDGER_IMPORT)");
        assertThat(actual.get(base + "gamma/GammaHandler.java")).as("a third package calls both catalogs by their full names")
                .contains("com.example.e2e.alpha.event.EventMetrics.REFUND_SYNC")
                .contains("com.example.e2e.beta.event.EventMetrics.LEDGER_IMPORT");
        golden(EXPECTED.resolveSibling("expected-catalog-same-name"), actual);
    }

    /**
     * #106: the Splunk fields follow the format the service really writes. Here nothing configures Spring's structured
     * logging and logast.yaml keeps the default (ecs), but logback-spring.xml uses the Logstash encoder: the queries
     * use its fields ({@code level}, {@code logger_name}), not ECS's ({@code log.level}).
     */
    @Test
    void queriesUseTheFieldsOfTheEncoderTheServiceUses() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path yml = app.resolve("logast.yml");
        Files.writeString(yml, Files.readString(yml).replace("  structuredFormat: logstash\n", "")
                + "queries:\n  splunk:\n    index: shop-logs\n");
        Path props = app.resolve("src/main/resources/application.yml");
        Files.writeString(props, Files.readString(props).replace("logging:\n  structured:\n    format:\n      console: ecs\n", ""));
        Files.writeString(app.resolve("src/main/resources/logback-spring.xml"), """
                <configuration>
                  <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder class="net.logstash.logback.encoder.LogstashEncoder"/>
                  </appender>
                  <root level="INFO"><appender-ref ref="JSON"/></root>
                </configuration>
                """);
        String q = run(app, "explain", "queries", app.toString(), "--classpath-file", CLASSPATH);
        assertThat(q).as("Logstash fields").contains("in the `logstash` format")
                .contains("index=shop-logs \"service.name\"=\"e2e-shop\" level=ERROR\n| stats count latest(_time) as last by logger_name, message")
                .doesNotContain("log.level");

        // only logast.yaml says logstash, Spring's property still says ecs (no apply yet): logast.yaml wins, as apply makes it so
        Path policyOnly = tmp.resolve("policy-only");
        copy(BEFORE, policyOnly);
        Files.writeString(policyOnly.resolve("logast.yml"), Files.readString(policyOnly.resolve("logast.yml"))
                + "queries:\n  splunk:\n    index: shop-logs\n");
        assertThat(Files.readString(policyOnly.resolve("src/main/resources/application.yml"))).contains("console: ecs");
        assertThat(run(policyOnly, "explain", "queries", policyOnly.toString(), "--classpath-file", CLASSPATH))
                .as("the format of logast.yaml").contains("in the `logstash` format").contains(" level=ERROR").doesNotContain("log.level");
    }

    /**
     * #125: every apply (after writing) and every scan writes metrics.md, queries.md and lifecycle.txt to
     * .logast/reports: exactly what `logast explain metrics|queries|lifecycle` prints for the code as it then stands,
     * and the run's last line says where they are.
     */
    /**
     * #278: JSON logs where the service is deployed only: with logging.structuredProfiles: [prod] the console format goes
     * into application-prod.yml, application.yml (dev, test, local) keeps plain logs, and the starter's log defaults
     * (JSON in every profile) stay off.
     */
    @Test
    void jsonLogsOnlyInTheDeployedProfiles() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^logging:\n", "logging:\n  structuredProfiles: [prod]\n"));
            Path config = app.resolve("src/main/resources/application.yml");
            String unformatted = Files.readString(config).replace("logging:\n  structured:\n    format:\n      console: ecs\n", "");
            assertThat(unformatted).as("the service sets no console log format").doesNotContain("console:");
            Files.writeString(config, unformatted);
        });
        assertThat(actual.get("src/main/resources/application.yml")).as("dev, test and local keep plain logs")
                .doesNotContain("console:").doesNotContain("log-defaults");
        assertThat(actual.get("src/main/resources/application-prod.yml")).as("JSON where it is deployed")
                .contains("format:\n      console: logstash");
    }

    /**
     * #278: a team that logs exceptions by class only (they may carry personal data or a response body): with
     * logging.exceptionStack/exceptionMessage never, no log line of the service attaches the caught exception or logs
     * its message afterwards; the class goes in as [errorType=…], and the result still compiles and settles.
     */
    @Test
    void exceptionsLoggedByClassOnlyWhenThePolicySaysSo() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^logging:\n", "logging:\n  exceptionStack: never\n  exceptionMessage: never\n"));
        });
        java.util.regex.Pattern attached = java.util.regex.Pattern.compile("\\b(?:log|LOG|logger)\\.(?:warn|error|info|debug)\\((?:[^;]|\\n)*?,\\s*(?:e|ex|exception|cause)\\);");
        java.util.regex.Pattern message = java.util.regex.Pattern.compile("\\b(?:log|LOG|logger)\\.\\w+\\((?:[^;]|\\n)*?\\b(?:e|ex|exception)\\.get(?:Localized)?Message\\(\\)");
        List<String> offenders = new ArrayList<>();
        boolean errorType = false;
        for (var e : actual.entrySet()) {
            if (!e.getKey().startsWith("src/main/java/") || e.getKey().contains("/e2e/logging/")) {
                continue;
            }
            if (attached.matcher(e.getValue()).find() || message.matcher(e.getValue()).find()) {
                offenders.add(e.getKey());
            }
            errorType |= e.getValue().contains("errorType=");
        }
        assertThat(offenders).as("no log line attaches the exception or logs its message").isEmpty();
        assertThat(errorType).as("the class goes in instead").isTrue();
    }

    /**
     * #291: the trace id in every error body changes what callers see, so it is proposed, not switched on; once the
     * service sets the property (here: false) it is decided and no longer reported.
     */
    @Test
    void theTraceIdInErrorBodiesIsProposedNotSwitchedOn() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> { });
        assertThat(actual.getOrDefault("src/main/resources/application.yml", "")).doesNotContain("problem-trace-id");
        assertThat(actual.get("FINDINGS.txt")).containsPattern("REPORT-ONLY\\s+ERROR_RESPONSE_UNTRACED");
        Map<String, String> decided = migrate(tmp.resolve("decided"), CLASSPATH, app -> {
            Path yml = app.resolve("src/main/resources/application.yml");
            Files.writeString(yml, Files.readString(yml) + "logging-support:\n  problem-trace-id:\n    enabled: false\n");
        });
        assertThat(decided.get("FINDINGS.txt")).doesNotContain("ERROR_RESPONSE_UNTRACED");
    }

    /**
     * #279, #333: a fix that changes a constructor (the hand-built WebClient now comes from Spring Boot's builder): a
     * test that calls it directly gets a plain builder as the new argument and still compiles; one that reaches it in
     * a way the fix cannot follow (a constructor reference) is reported: the run says which test no longer compiles
     * and why, and exits 1, instead of reporting success.
     */
    @Test
    void aTestBrokenByAChangedSignatureIsReported() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        ROLLOUT_AND_CACHES.run(app);
        Path test = app.resolve("src/test/java/com/example/e2e/depot/DepotClientCheck.java");
        Files.createDirectories(test.getParent());
        Files.writeString(test, """
                package com.example.e2e.depot;

                import org.springframework.http.client.reactive.ClientHttpConnector;

                class DepotClientCheck {
                    DepotClient client(ClientHttpConnector connector) {
                        return new DepotClient(connector);
                    }
                }
                """);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(app.resolve("src/main/java/com/example/e2e/depot/DepotClient.java")))
                .as("the fix is applied").contains("WebClient.Builder");
        assertThat(Files.readString(test)).as("#333: the direct call passes a plain builder")
                .contains("new DepotClient(connector, WebClient.builder())")
                .contains("import org.springframework.web.reactive.function.client.WebClient;");
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        assertThat(LAST_EXIT).isZero();

        Path again = tmp.resolve("again");
        copy(BEFORE, again);
        ROLLOUT_AND_CACHES.run(again);
        Path referenced = again.resolve("src/test/java/com/example/e2e/depot/DepotClientFactoryCheck.java");
        Files.createDirectories(referenced.getParent());
        Files.writeString(referenced, """
                package com.example.e2e.depot;

                import java.util.function.Function;
                import org.springframework.http.client.reactive.ClientHttpConnector;

                class DepotClientFactoryCheck {
                    Function<ClientHttpConnector, DepotClient> factory() {
                        return DepotClient::new;
                    }
                }
                """);
        out = run(again, "apply", again.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).contains("CHECK FAILED")
                .contains("src/test/java/com/example/e2e/depot/DepotClientFactoryCheck.java: no longer compiles against the changed code");
        assertThat(LAST_EXIT).isEqualTo(1);
    }

    /**
     * #288: a big service in batches: --path applies only the findings in files matching the glob (setup changes,
     * which the code needs, still apply); the rest stay open for the next batch.
     */
    @Test
    void pathLimitsAnApplyToOneBatch() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        git(app, "init", "--quiet");
        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "before");
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--path", "src/main/java/com/example/e2e/web/**",
                "--classpath-file", CLASSPATH);
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        List<String> changed = git(app, "status", "--porcelain", "--", "src/main/java").lines()
                .map(l -> l.substring(3)).filter(f -> !f.contains("/e2e/logging/")).toList();
        assertThat(changed).as("only the batch's files (and the support classes setup copies)").isNotEmpty()
                .allMatch(f -> f.startsWith("src/main/java/com/example/e2e/web/"));
    }

    /**
     * #237: a build that applies a formatter plugin gets its fix task run once after apply writes (a stand-in wrapper
     * records the call here); --no-format leaves it out, and a build without one runs nothing.
     */
    @Test
    void theBuildsFormatterRunsAfterApply() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path build = app.resolve("build.gradle.kts");
        Files.writeString(build, Files.readString(build).replace("plugins { java }",
                "plugins {\n    java\n    id(\"io.spring.javaformat\") version \"0.0.47\"\n}"));
        Path wrapper = app.resolve("gradlew");
        // like a real formatter: it lays out every file its own way (here: a tab for the first indent level)
        Files.writeString(wrapper, "#!/bin/sh\necho \"$@\" >> \"$(dirname \"$0\")/formatted.txt\"\n"
                + "find \"$(dirname \"$0\")/src\" -name '*.java' -exec sed -i -e 's/^    /\\t/' -e 's/^\\( *\\* .\\{30\\}[^ ]*\\) /\\1\\n * /' {} +\n");
        wrapper.toFile().setExecutable(true);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).contains("formatted with the build's io.spring.javaformat (format)").doesNotContain("CHECK FAILED");
        assertThat(Files.readString(app.resolve("formatted.txt"))).isEqualTo("-q --console=plain format\n");
        // the corpus found it on a service with spring-javaformat: the reformatted support copies are up to date, or every
        // apply copied them again (and the formatter undid it)
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--force", "--classpath-file", CLASSPATH);
        assertThat(again).as(again).contains("nothing to change");
        Path other = tmp.resolve("other");
        copy(BEFORE, other);
        Files.writeString(other.resolve("build.gradle.kts"), Files.readString(build));
        Files.copy(wrapper, other.resolve("gradlew"));
        other.resolve("gradlew").toFile().setExecutable(true);
        String skipped = run(other, "apply", other.toString(), "--auto", "--write", "--no-format", "--classpath-file", CLASSPATH);
        assertThat(skipped).as(skipped).doesNotContain("formatted with");
        assertThat(other.resolve("formatted.txt")).doesNotExist();
    }

    /**
     * #322: two packages with a catalog of the same name (job.JobMetrics, billing.job.JobMetrics): each catalog's
     * registration bean is named after the catalog's full name. Unnamed, Spring names both "jobMetrics.Registration"
     * and the application does not start (ConflictingBeanDefinitionException).
     */
    @Test
    void sameNamedCatalogsInTwoPackagesGetBeansOfTheirOwn() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = Files.createDirectories(app.resolve("src/main/java/com/example/e2e/billing/job"));
            Files.writeString(dir.resolve("InvoiceRunJob.java"), """
                    package com.example.e2e.billing.job;

                    import com.example.e2e.job.SettlementJob;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.context.annotation.Profile;
                    import org.springframework.stereotype.Component;

                    @Component
                    @Profile("invoices")
                    public class InvoiceRunJob extends SettlementJob {
                        private static final Logger log = LoggerFactory.getLogger(InvoiceRunJob.class);

                        @Override
                        protected void doExecute() {
                            log.info("Invoice run done");
                        }
                    }
                    """);
        });
        List<String> beans = new ArrayList<>();
        for (String catalog : List.of("src/main/java/com/example/e2e/job/JobMetrics.java", "src/main/java/com/example/e2e/billing/job/JobMetrics.java")) {
            assertThat(actual).as(catalog).containsKey(catalog);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("@org\\.springframework\\.stereotype\\.Component\\(\"([^\"]+)\"\\)\\s+static final class Registration")
                    .matcher(actual.get(catalog));
            assertThat(m.find()).as(catalog + " names its registration bean\n" + actual.get(catalog)).isTrue();
            beans.add(m.group(1));
        }
        assertThat(beans).containsExactly("com.example.e2e.job.JobMetrics.Registration", "com.example.e2e.billing.job.JobMetrics.Registration");
    }

    /**
     * #321: an apply leaves the schemas the IDE checks logast's files with in .logast/schemas/ (kept in git), and every
     * YAML file it writes or reads names its own for IntelliJ and VS Code; the first logast.yaml ends with every setting
     * and its default.
     */
    @Test
    void schemasComeWithTheFiles() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Files.delete(app.resolve("logast.yml"));
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        for (String name : List.of("logast", "messages", "metrics", "retry", "traffic", "vocabulary-worksheet")) {
            assertThat(app.resolve(".logast/schemas/" + name + ".schema.json")).as(name).isRegularFile();
        }
        String policy = Files.readString(app.resolve("logast.yaml"));
        assertThat(policy).startsWith("# $schema: .logast/schemas/logast.schema.json\n# yaml-language-server: $schema=.logast/schemas/logast.schema.json\n")
                .contains("# Every setting with its built-in default", "#   keyStyle: camel   #");
        for (String decision : List.of("messages.yaml", "metrics.yaml", "traffic.yaml")) {
            String name = decision.replace(".yaml", "");
            assertThat(Files.readString(app.resolve(".logast/decisions/" + decision))).as(decision)
                    .startsWith("# $schema: ../schemas/" + name + ".schema.json\n").contains("# Example:\n");
        }
        assertThat(Files.readString(app.resolve(".gitignore"))).contains("!.logast/schemas/");
        // an existing logast.yaml gets the two lines on top, once
        Path other = tmp.resolve("other");
        copy(BEFORE, other);
        run(other, "apply", other.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String once = Files.readString(other.resolve("logast.yml"));
        assertThat(once).startsWith("# $schema: .logast/schemas/logast.schema.json\n")
                .endsWith(Files.readString(BEFORE.resolve("logast.yml")));
        run(other, "apply", other.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(other.resolve("logast.yml"))).isEqualTo(once);
    }

    /**
     * #288: --commit-per-step makes one commit per step that changed something, each of which compiles on its own, and
     * the last state is what one apply writes; a dirty tree is refused.
     */
    @Test
    void commitPerStepMakesOneCommitPerStep() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        git(app, "init", "--quiet");
        git(app, "config", "user.name", "e2e");
        git(app, "config", "user.email", "e2e@localhost");
        git(app, "config", "commit.gpgsign", "false");
        git(app, "add", "-A");
        git(app, "commit", "--quiet", "-m", "before");
        Files.writeString(app.resolve("NOTES.md"), "draft\n");
        STDERR.setLength(0);
        run(app, "apply", app.toString(), "--commit-per-step", "--classpath-file", CLASSPATH);
        assertThat(LAST_EXIT).isEqualTo(2);
        assertThat(STDERR.toString()).contains("without uncommitted changes");
        Files.delete(app.resolve("NOTES.md"));
        String out = run(app, "apply", app.toString(), "--commit-per-step", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        List<String> subjects = git(app, "log", "--format=%s", "--reverse").lines().toList();
        assertThat(subjects).as(out).startsWith("before", "logast apply: setup step").contains("logast apply: messages step")
                .hasSizeGreaterThan(4);
        assertThat(git(app, "status", "--porcelain")).as("everything is committed").isBlank();
        // each step's commit builds: the one after setup (support classes, build file) and the one after messages
        for (String subject : List.of("logast apply: setup step", "logast apply: messages step")) {
            String sha = git(app, "log", "--format=%h", "--grep=^" + subject + "$").strip();
            Path at = tmp.resolve("at-" + sha);
            git(app, "worktree", "add", "--quiet", "--detach", at.toString(), sha);
            compile(at);
        }
        String again = run(app, "apply", app.toString(), "--commit-per-step", "--classpath-file", CLASSPATH);
        assertThat(again).as(again).contains("0 commits: nothing to change");
    }

    /**
     * #287: steps of a pack can be left out (--skip=lines,levels): the others apply as usual and the result compiles,
     * the skipped steps change nothing and their findings stay open; an unknown step name is refused.
     */
    @Test
    void skippedStepsChangeNothingTheOthersApply() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        STDERR.setLength(0);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--skip=lines,levels", "--classpath-file", CLASSPATH);
        assertThat(LAST_EXIT).as(out + STDERR).isZero();
        // #293: off a terminal each step that runs says so on a line of its own; a skipped one does not
        assertThat(STDERR.toString()).as(STDERR.toString()).contains("migrating… step 5/8: log messages")
                .doesNotContain("step 3/8").doesNotContain("step 7/8");
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        Path steps = app.resolve(".logast/reports/steps");
        List<String> written;
        try (var files = Files.list(steps)) {
            written = files.map(p -> p.getFileName().toString()).sorted().toList();
        }
        assertThat(written).as("the skipped steps changed nothing").noneMatch(n -> n.endsWith("-lines.diff") || n.endsWith("-levels.diff"))
                .anyMatch(n -> n.endsWith("-messages.diff"));
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--skip=lines,levels", "--classpath-file", CLASSPATH);
        assertThat(again).as("the same steps again change nothing\n" + again).contains("nothing to change");
        STDERR.setLength(0);
        run(app, "apply", app.toString(), "--skip=line", "--classpath-file", CLASSPATH);
        assertThat(LAST_EXIT).isEqualTo(2);
        assertThat(STDERR.toString()).contains("--skip: no step 'line'", "lines, mdc");
    }

    /**
     * #285: lines logast adds follow the measured rate. A quiet write endpoint (a traffic pattern says 10/day) gets its
     * started line, and its save no line of its own (#318: the flow already logs); an endpoint with no known rate gets
     * no started line (the access log records it) and its saved line at DEBUG.
     */
    @Test
    void addedLinesFollowTheMeasuredRate() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path order = app.resolve("src/main/java/com/example/e2e/order");
        Files.writeString(order.resolve("RecordDesk.java"), """
                package com.example.e2e.order;

                import org.springframework.stereotype.Service;

                @Service
                public class RecordDesk {
                    private final OrderRecordRepository records;

                    public RecordDesk(OrderRecordRepository records) {
                        this.records = records;
                    }

                    public void keep(OrderRecord record) {
                        records.save(record);
                    }

                    public void store(OrderRecord record) {
                        records.save(record);
                    }
                }
                """);
        Files.writeString(order.resolve("RecordDeskController.java"), """
                package com.example.e2e.order;

                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class RecordDeskController {
                    private final RecordDesk desk;

                    public RecordDeskController(RecordDesk desk) {
                        this.desk = desk;
                    }

                    @PostMapping("/quiet/records")
                    public void keep(@RequestBody OrderRecord record) {
                        desk.keep(record);
                    }

                    @PostMapping("/busy/records")
                    public void store(@RequestBody OrderRecord record) {
                        desk.store(record);
                    }
                }
                """);
        Path traffic = app.resolve(".logast/decisions/traffic.yaml");
        Files.createDirectories(traffic.getParent());
        Files.writeString(traffic, "patterns:\n  \"POST /quiet/**\": 10\nentrypoints: {}\n");
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        String controller = Files.readString(order.resolve("RecordDeskController.java"));
        String desk = Files.readString(order.resolve("RecordDesk.java"));
        String quiet = controller.substring(controller.indexOf("void keep("), controller.indexOf("void store("));
        String busy = controller.substring(controller.indexOf("void store("));
        // #323 H4: at DEBUG: the access log records the request at INFO
        assertThat(quiet).as("a quiet endpoint says it started\n" + controller).contains("log.debug(");
        assertThat(busy).as("an endpoint with no known rate: the access log records it\n" + controller).doesNotContain("log.");
        // #323 H4: the quiet path's started line is DEBUG now, so the save says what happened, at INFO (the path is quiet)
        assertThat(desk.substring(desk.indexOf("void keep("), desk.indexOf("void store("))).as("saved on a quiet path: INFO\n" + desk)
                .contains("log.info(\"Order saved");
        assertThat(desk.substring(desk.indexOf("void store("))).as("saved on a path nobody measured: DEBUG\n" + desk)
                .contains("log.debug(").doesNotContain("log.info(");
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(again).as("a second apply changes nothing\n" + again).contains("nothing to change");
    }

    /**
     * #284: a repository save inside a larger return expression ({@code save(x).getId()}, {@code describe(save(x))}) gets
     * its line before the return, with the save captured into a local: a line after the return does not compile.
     */
    @Test
    void aSaveInsideAReturnExpressionIsLoggedBeforeTheReturn() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path order = app.resolve("src/main/java/com/example/e2e/order");
        Files.writeString(order.resolve("OrderArchive.java"), """
                package com.example.e2e.order;

                import org.springframework.stereotype.Service;

                @Service
                public class OrderArchive {
                    private final OrderRecordRepository records;

                    public OrderArchive(OrderRecordRepository records) {
                        this.records = records;
                    }

                    public String archive(OrderRecord record) {
                        return records.save(record).getId();
                    }

                    public String describeArchived(OrderRecord record) {
                        return describe(records.save(record));
                    }

                    private String describe(OrderRecord record) {
                        return "record " + record.getId();
                    }
                }
                """);
        Files.writeString(order.resolve("OrderArchiveController.java"), """
                package com.example.e2e.order;

                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RequestBody;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                public class OrderArchiveController {
                    private final OrderArchive archive;

                    public OrderArchiveController(OrderArchive archive) {
                        this.archive = archive;
                    }

                    @PostMapping("/archive")
                    public String archive(@RequestBody OrderRecord record) {
                        return archive.archive(record);
                    }

                    @PostMapping("/archive/describe")
                    public String describe(@RequestBody OrderRecord record) {
                        return archive.describeArchived(record);
                    }
                }
                """);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).doesNotContain("CHECK FAILED").doesNotContain("REJECTED");
        String archive = Files.readString(order.resolve("OrderArchive.java"));
        assertThat(archive).as(archive)
                .containsPattern("var saved = records\\.save\\(record\\);\\s+\\S*log\\.\\w+\\([^\\n]*\\n\\s+return saved\\.getId\\(\\);")
                .containsPattern("var saved = records\\.save\\(record\\);\\s+\\S*log\\.\\w+\\([^\\n]*\\n\\s+return describe\\(saved\\);");
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(again).as("a second apply changes nothing\n" + again).contains("nothing to change");
    }

    /**
     * #271: a timeout changes what a request returns, so logast's own values are only proposed: without the team's
     * resilience settings no timeout is written, and the finding names the value and the setting that applies it.
     */
    @Test
    void timeoutsTheTeamDidNotChooseAreProposedNotWritten() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            String policy = Files.readString(yml);
            Files.writeString(yml, policy.substring(0, policy.indexOf("# the team's timeouts")));
        });
        String config = actual.getOrDefault("src/main/resources/application.yml", "");
        assertThat(config).as("no timeout written\n" + config)
                .doesNotContain("query-timeout", "connect-timeout", "read-timeout", "jakarta.persistence.query.timeout");
        assertThat(actual.get("FINDINGS.txt")).as("still reported").contains("DB_NO_TIMEOUT", "HTTP_CLIENT_NO_TIMEOUT");
        run(tmp.resolve("app"), "scan", tmp.resolve("app").toString(), "--classpath-file", CLASSPATH);
        String orders = Files.readString(tmp.resolve("app/.logast/reports/orders.json"));
        assertThat(orders).contains("Proposed: spring.jdbc.template.query-timeout=5m", "resilience: dbQueryTimeout",
                "Proposed: spring.http.");
    }

    /**
     * #269: a filter puts the service's own correlation id (from a header, sent back to the caller) under traceId, and
     * an error handler reads it for the response body. Deleting the put as a manual trace copy would hand the reader
     * the tracer's id: the key is renamed instead, in the put, the remove and the get, and the result compiles.
     */
    @Test
    void aCorrelationIdUnderTheTraceKeyIsRenamedNotDeleted() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path web = app.resolve("src/main/java/com/example/e2e/web");
        Files.writeString(web.resolve("CorrelationIdFilter.java"), """
                package com.example.e2e.web;

                import jakarta.servlet.FilterChain;
                import jakarta.servlet.ServletException;
                import jakarta.servlet.http.HttpServletRequest;
                import jakarta.servlet.http.HttpServletResponse;
                import java.io.IOException;
                import java.util.UUID;
                import org.slf4j.MDC;
                import org.springframework.stereotype.Component;
                import org.springframework.web.filter.OncePerRequestFilter;

                @Component
                public class CorrelationIdFilter extends OncePerRequestFilter {
                    @Override
                    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                            throws ServletException, IOException {
                        String correlationId = request.getHeader("X-Correlation-ID");
                        if (correlationId == null) {
                            correlationId = UUID.randomUUID().toString().substring(0, 8);
                        }
                        MDC.put("traceId", correlationId);
                        response.setHeader("X-Correlation-ID", correlationId);
                        try {
                            chain.doFilter(request, response);
                        } finally {
                            MDC.remove("traceId");
                        }
                    }
                }
                """);
        Files.writeString(web.resolve("ProblemIds.java"), """
                package com.example.e2e.web;

                import org.slf4j.MDC;

                public final class ProblemIds {
                    private ProblemIds() {
                    }

                    /** The id a problem-detail body shows the caller. */
                    public static String current() {
                        return MDC.get("traceId");
                    }
                }
                """);
        // a value logast cannot place (a parameter): kept and reported, not deleted as the tracer's
        Files.writeString(web.resolve("SpanEcho.java"), """
                package com.example.e2e.web;

                import org.slf4j.MDC;

                public final class SpanEcho {
                    private SpanEcho() {
                    }

                    public static void within(String spanId, Runnable work) {
                        MDC.put("spanId", spanId);
                        try {
                            work.run();
                        } finally {
                            MDC.remove("spanId");
                        }
                    }
                }
                """);
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).doesNotContain("CHECK FAILED");
        assertThat(Files.readString(web.resolve("SpanEcho.java"))).as("not known to be the tracer's: kept")
                .contains("MDC.put(\"spanId\", spanId);", "MDC.remove(\"spanId\");");
        String filter = Files.readString(web.resolve("CorrelationIdFilter.java"));
        assertThat(filter).as("the value is kept, under a key of its own\n" + filter)
                .contains("\"correlationId\", correlationId").doesNotContain("\"traceId\"");
        assertThat(Files.readString(web.resolve("ProblemIds.java"))).as("its reader follows")
                .contains("MDC.get(\"correlationId\")");
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(again).as("a second apply changes nothing\n" + again).contains("nothing to change");
    }

    /**
     * #275: a dry run writes no decision file, and a run limited by --pack keeps the entries of the packs it did not run
     * (a metrics-only dry run once emptied messages.yaml, a tracing-only run dropped every logging entry).
     */
    @Test
    void aDryRunOrAPartialRunKeepsTheDecisionsOfOtherPacks() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        run(app, "scan", app.toString(), "--classpath-file", CLASSPATH);
        Path decisions = app.resolve(".logast/decisions");
        Map<String, String> before = new TreeMap<>();
        try (var files = Files.list(decisions)) {
            for (Path p : files.toList()) {
                before.put(p.getFileName().toString(), Files.readString(p));
            }
        }
        assertThat(before.get("messages.yaml")).as("the logging pack asks for texts").contains("FMT-");
        assertThat(before).containsKey("metrics.yaml");

        String dry = run(app, "apply", app.toString(), "--pack=metrics", "--dry-run", "--classpath-file", CLASSPATH);
        Map<String, String> afterDry = new TreeMap<>();
        try (var files = Files.list(decisions)) {
            for (Path p : files.toList()) {
                afterDry.put(p.getFileName().toString(), Files.readString(p));
            }
        }
        assertThat(afterDry).as("a dry run writes no decision file\n" + dry).isEqualTo(before);
        Files.delete(decisions.resolve("messages.yaml"));
        Files.delete(decisions.resolve("metrics.yaml"));
        run(app, "apply", app.toString(), "--dry-run", "--classpath-file", CLASSPATH);
        assertThat(decisions.resolve("messages.yaml")).as("not even a missing one").doesNotExist();
        assertThat(decisions.resolve("metrics.yaml")).doesNotExist();
        Files.writeString(decisions.resolve("messages.yaml"), before.get("messages.yaml"));
        Files.writeString(decisions.resolve("metrics.yaml"), before.get("metrics.yaml"));

        run(app, "scan", app.toString(), "--pack=tracing", "--classpath-file", CLASSPATH);
        assertThat(idsOf(Files.readString(decisions.resolve("messages.yaml")))).as("a tracing-only scan keeps the logging pack's entries")
                .containsAll(idsOf(before.get("messages.yaml"))).isNotEmpty();
        assertThat(Files.readString(decisions.resolve("metrics.yaml"))).as("and the metrics pack's").isEqualTo(before.get("metrics.yaml"));
    }

    @Test
    void scanAndApplyWriteTheReportsExplainPrints() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Map<String, String> reports = Map.of("metrics", ".logast/reports/metrics.md", "queries", ".logast/reports/queries.md",
                "lifecycle", ".logast/reports/lifecycle.txt");
        String applied = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(applied).endsWith("\nreports: .logast/reports/ metrics.md queries.md lifecycle.txt "
                + "(logast explain metrics|queries|lifecycle prints them)\n");
        for (var e : reports.entrySet()) {
            assertThat(app.resolve(e.getValue())).as("written by apply").exists();
            assertThat(clean(app, Files.readString(app.resolve(e.getValue())))).as(e.getValue() + " after apply")
                    .isEqualTo(run(app, "explain", e.getKey(), app.toString(), "--classpath-file", CLASSPATH)).isNotBlank();
            Files.delete(app.resolve(e.getValue()));
        }
        assertThat(run(app, "scan", app.toString(), "--classpath-file", CLASSPATH)).contains("\nreports: .logast/reports/");
        for (var e : reports.entrySet()) {
            assertThat(clean(app, Files.readString(app.resolve(e.getValue())))).as(e.getValue() + " after scan")
                    .isEqualTo(run(app, "explain", e.getKey(), app.toString(), "--classpath-file", CLASSPATH));
        }
        assertThat(run(app, "lifecycle", app.toString(), "--classpath-file", CLASSPATH)).as("the old name prints the same")
                .isEqualTo(clean(app, Files.readString(app.resolve(reports.get("lifecycle")))));
        assertThat(STDERR.toString()).contains("`logast lifecycle` is now `logast explain lifecycle`");
    }

    /**
     * #107: scan for a person at a terminal: counts, then the decisions grouped by severity and rule, what to do per
     * rule (the first instruction of the notes), one line per finding below the application package (two findings on one line and text as one, ×2), at most four per rule.
     * Piped, scan keeps the full listing every other scenario snapshots (FINDINGS.txt). Must equal
     * e2e/expected-scan-human/SCAN.txt.
     */
    @Test
    void scanForAPersonGroupsTheDecisions() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        String human = run(app, "scan", app.toString(), "--format", "human", "--classpath-file", CLASSPATH);
        assertThat(human).as("grouped, below the application package, the same place twice as one line")
                .contains("Your decisions").contains("    async work loses the log context (4)  ASYNC_CONTEXT_LOSS\n")
                .contains("      web/QuoteController.java:18  CompletableFuture.join() without a timeout")
                .contains(" ×2\n").contains("      +2 more\n").doesNotContain("src/main/java/com/example/e2e/")
                .contains("outcomes to count or skip").contains("--rule ASYNC_CONTEXT_LOSS")
                .as("each rule says what to do: the note's first instruction, past an explanation")
                .contains("      → Pass a context-propagating executor: ContextExecutors.wrap(executor) or a Spring TaskExecutor bean.\n")
                .contains("      → Put the values into the exception (its message or a field) and log the exception there (or in an @ExceptionHand…")
                .contains("      → e.g. Record the trace or correlation id");
        String piped = run(app, "scan", app.toString(), "--classpath-file", CLASSPATH);
        assertThat(piped).as("not a terminal: the full listing").contains("REPORT-ONLY").doesNotContain("Your decisions");
        golden(EXPECTED.resolveSibling("expected-scan-human"), Map.of("SCAN.txt", human));
    }

    /**
     * A service that names itself nowhere, with the "spring:" key left empty: it is named after its folder (the
     * project's, not the scratch copy apply works in, which gave "logast-apply-1234…", a new name every run), and the
     * empty key is filled instead of kept. Every file must equal e2e/expected-unnamed.
     */
    @Test
    void anUnnamedServiceIsNamedAfterItsFolder() throws IOException {
        golden(EXPECTED.resolveSibling("expected-unnamed"), migrate(tmp.resolve("billing-service"), CLASSPATH, app -> {
            Path yml = app.resolve("src/main/resources/application.yml");
            String text = Files.readString(yml);
            String unnamed = text.replaceFirst("(?m)^ {2}application:\\n {4}name: e2e-shop\\n", "");
            assertThat(unnamed).as("the scenario's name was removed").isNotEqualTo(text).startsWith("spring:\n");
            Files.writeString(yml, unnamed);
        }));
    }

    /**
     * #108: a service set up by an earlier logast keeps its decisions in the old layout: .logast/fills.json and
     * .logast/metrics.json (JSON, with a "_readme"), traffic.yaml and the reports at the top of .logast. The next apply
     * moves them into decisions/ (as YAML) and reports/, says so in one line, and honours every decision: the result
     * equals the run in the new layout, every file must equal e2e/expected-decided.
     */
    @Test
    void decisionsInTheEarlierLayoutAreMovedAndHonoured() throws IOException {
        STDERR.setLength(0);
        decided("per-package", E2eGoldenTest::toEarlierLayout);
        assertThat(STDERR.toString()).as("one line says what moved").contains("moved to the new .logast layout: "
                + "fills.json → decisions/messages.yaml, metrics.json → decisions/metrics.yaml, traffic.yaml → decisions/traffic.yaml, "
                + "orders.json, coverage.txt, apply-trace.txt, last-apply.txt, steps, queries.md → reports/\n");
        for (String old : List.of("fills.json", "metrics.json", "traffic.yaml", "orders.json", "coverage.txt", "steps")) {
            assertThat(tmp.resolve("app/.logast").resolve(old)).as("moved: " + old).doesNotExist();
        }
    }

    /**
     * metrics.amounts: off in logast.yaml: metrics.yaml offers no amounts, and the default database counts carry no row
     * amount. Every file must equal e2e/expected-amounts-off.
     */
    @Test
    void amountsOffOffersNoAmountsAndChangesNothingElse() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml) + "metrics:\n  amounts: off\n");
        });
        assertThat(actual.get(".logast/decisions/metrics.yaml")).as("no amounts offered").doesNotContain("_amounts:");
        assertThat(actual.values().stream().filter(t -> t.contains("Outcomes.count(\"") && t.contains("// logast:metrics-catalog")).toList())
                .as("the default database count has no row amount").noneMatch(t -> t.contains("\"rows\""));
        golden(EXPECTED.resolveSibling("expected-amounts-off"), actual);
    }

    /**
     * #75: MANUAL_TRACE_MDC and MDC_KEY_ALIAS switched off in logast.yml. The MDC_NOT_CLOSEABLE rewrite of the same puts
     * keeps the trace key and the key's spelling (it used to drop and rename them anyway); a try/finally whose trace key
     * would have to go stays a report. Every file must equal e2e/expected-mdc-rules-off.
     */
    @Test
    void mdcRewriteLeavesSwitchedOffRulesAlone() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml)
                    + "rules:\n  MANUAL_TRACE_MDC: { enabled: false }\n  MDC_KEY_ALIAS: { enabled: false }\n");
            Path source = app.resolve("src/main/java/com/example/e2e/parcel/ParcelTracker.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.parcel;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;

                    class ParcelTracker {
                        private static final Logger log = LoggerFactory.getLogger(ParcelTracker.class);

                        void track(String parcelCode, String traceId) {
                            MDC.put("parcel_code", parcelCode);
                            MDC.put("traceId", traceId);
                            log.info("Parcel tracking started");
                            MDC.remove("traceId");
                            MDC.remove("parcel_code");
                        }

                        void weigh(String parcelCode) {
                            try {
                                MDC.put("parcel_code", parcelCode);
                                log.info("Parcel weighing started");
                            } finally {
                                MDC.remove("parcel_code");
                            }
                        }

                        void sort(String parcelCode, String traceId) {
                            try {
                                MDC.put("traceId", traceId);
                                MDC.put("parcel_code", parcelCode);
                                log.info("Parcel sorting started");
                            } finally {
                                MDC.clear();
                            }
                        }
                    }
                    """);
        });

        String tracker = actual.get("src/main/java/com/example/e2e/parcel/ParcelTracker.java");
        assertThat(tracker).as("the alias is not renamed").doesNotContain("\"parcelCode\"")
                .as("the trace key is not dropped").contains("MDC.put(\"traceId\", traceId);\n")
                .as("the plain puts are still scoped").contains("MdcScope.of(\"parcel_code\", parcelCode)");
        golden(EXPECTED.resolveSibling("expected-mdc-rules-off"), actual);
    }

    /**
     * #11: {@code try (var mdc = MDC.putCloseable(k, v))} removes the key on close, so a nested scope of the same key
     * wipes the outer value. It becomes {@code MdcScope.of(k, v)} (restores), with the alias renamed and a key the
     * caller already scopes unwrapped (MDC_NESTED_KEY); a putCloseable outside try-with-resources stays a report.
     * Every file must equal e2e/expected-mdc-put-closeable.
     */
    @Test
    void mdcPutCloseableBecomesMdcScope() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("vocabulary:\n", """
                    vocabulary:
                      shelf:
                        mdc:
                          key: shelfCode
                          aliases: [shelfRef]
                          sources:
                            params: [shelfCode]
                    """));
            Path source = app.resolve("src/main/java/com/example/e2e/shelf/ShelfScanJob.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.shelf;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.scheduling.annotation.Scheduled;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class ShelfScanJob {
                        private static final Logger log = LoggerFactory.getLogger(ShelfScanJob.class);

                        @Scheduled(fixedDelay = 60000)
                        public void scan() {
                            String shelfCode = nextShelf();
                            try (var mdc = MDC.putCloseable("shelfCode", shelfCode)) {
                                count(shelfCode);
                            }
                        }

                        void count(String shelfCode) {
                            try (MDC.MDCCloseable again = MDC.putCloseable("shelfCode", shelfCode)) {
                                log.info("Shelf count started");
                            }
                        }

                        void step(String scanStep) {
                            try (var mdc = MDC.putCloseable("scanStep", scanStep)) {
                                log.info("Scan step started");
                            }
                        }

                        void phases() {
                            try (MDC.MDCCloseable outer = MDC.putCloseable("scanPhase", "outer")) {
                                try (MDC.MDCCloseable inner = MDC.putCloseable("scanPhase", "inner")) {
                                    log.info("Inner phase started");
                                }
                                log.info("Outer phase completed");
                            }
                        }

                        void label(String shelfRef) {
                            try (MDC.MDCCloseable c = MDC.putCloseable("shelfRef", shelfRef)) {
                                log.info("Shelf labelling started");
                            }
                        }

                        void loose(String shelfRef) {
                            MDC.putCloseable("shelfRef", shelfRef);
                            log.info("Loose scan started");
                        }

                        private String nextShelf() {
                            return "S1";
                        }
                    }
                    """);
        });

        String job = actual.get("src/main/java/com/example/e2e/shelf/ShelfScanJob.java");
        assertThat(job).as("scoped putCloseable restores instead of removing")
                .contains("MdcScope.of(\"scanStep\", scanStep)")
                .contains("MdcScope.of(\"scanPhase\", \"outer\")").contains("MdcScope.of(\"scanPhase\", \"inner\")")
                .as("the alias is renamed").contains("MdcScope.of(\"shelfCode\", shelfRef)")
                .as("only the bare putCloseable is left, its alias renamed").containsOnlyOnce("MDC.putCloseable(")
                .contains("MDC.putCloseable(\"shelfCode\", shelfRef);");
        golden(EXPECTED.resolveSibling("expected-mdc-put-closeable"), actual);
    }

    /**
     * MDC placement settles in pass 1. #78: a callee re-puts a key its caller already scopes, with a value derived from
     * it (not the source parameter), next to a remove, a finally remove, inside a try/finally, and under a caller scope
     * MISSING_DOMAIN_MDC adds in the same run: MDC_NOT_CLOSEABLE rewrites it in pass 1. #79: MDC_NESTED_KEY keeps such
     * a scope (put or putCloseable: the derived value is not the caller's) and only reports it; a callee that re-puts the
     * unchanged source parameter (recount) is still unwrapped. #12: the started line ENTRYPOINT_SILENT adds goes inside the MDC
     * scope the method opens with (a put/remove, a putCloseable, a domain scope), so it carries the key; a scope that
     * starts later in the method stays below it. Every file must equal e2e/expected-mdc-placement.
     */
    @Test
    void mdcPlacementSettlesInOnePass() throws IOException {
        Path app = tmp.resolve("app");
        migrate(app, CLASSPATH, a -> {
            Path yml = a.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("vocabulary:\n", """
                    vocabulary:
                      locker:
                        mdc:
                          key: lockerCode
                          sources:
                            params: [lockerCode]
                    """));
            Path dir = a.resolve("src/main/java/com/example/e2e/locker");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("LockerSweepJob.java"), """
                    package com.example.e2e.locker;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.scheduling.annotation.Scheduled;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class LockerSweepJob {
                        private static final Logger log = LoggerFactory.getLogger(LockerSweepJob.class);

                        @Scheduled(fixedDelay = 60000)
                        public void sweep() {
                            process(nextLocker());
                        }

                        void process(String lockerCode) {
                            try (var mdc = MDC.putCloseable("lockerCode", lockerCode)) {
                                rotate(lockerCode);
                                relabel(lockerCode);
                                inspect(lockerCode);
                                recount(lockerCode);
                                stamp(lockerCode);
                            }
                        }

                        void recount(String lockerCode) {
                            MDC.put("lockerCode", lockerCode);
                            try {
                                log.info("Locker recounted");
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }

                        void stamp(String lockerCode) {
                            try (var mdc = MDC.putCloseable("lockerCode", lockerCode.toLowerCase())) {
                                log.info("Locker stamped");
                            }
                        }

                        void rotate(String lockerCode) {
                            String slot = lockerCode.toUpperCase();
                            MDC.put("lockerCode", slot);
                            try {
                                log.info("Locker slot rotated");
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }

                        void relabel(String lockerCode) {
                            MDC.put("lockerCode", lockerCode.strip());
                            log.info("Locker relabelled");
                            MDC.remove("lockerCode");
                        }

                        void inspect(String lockerCode) {
                            try {
                                MDC.put("lockerCode", "L-" + lockerCode);
                                log.info("Locker inspected");
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }

                        private String nextLocker() {
                            return "L1";
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LockerStore.java"), """
                    package com.example.e2e.locker;

                    import java.util.HashSet;
                    import java.util.Set;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class LockerStore {
                        private final Set<String> open = new HashSet<>();

                        public void open(String lockerCode) {
                            open.add(lockerCode);
                        }

                        public void close(String lockerCode) {
                            open.remove(lockerCode);
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LockerTidier.java"), """
                    package com.example.e2e.locker;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class LockerTidier {
                        private static final Logger log = LoggerFactory.getLogger(LockerTidier.class);

                        public void tidy(String lockerCode) {
                            MDC.put("lockerCode", lockerCode.trim());
                            try {
                                log.info("Locker tidied");
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LockerController.java"), """
                    package com.example.e2e.locker;

                    import org.slf4j.MDC;
                    import org.springframework.web.bind.annotation.PathVariable;
                    import org.springframework.web.bind.annotation.PostMapping;
                    import org.springframework.web.bind.annotation.RestController;

                    @RestController
                    public class LockerController {
                        private final LockerStore store;
                        private final LockerTidier tidier;

                        public LockerController(LockerStore store, LockerTidier tidier) {
                            this.store = store;
                            this.tidier = tidier;
                        }

                        @PostMapping("/lockers/{lockerCode}/tidy")
                        public void tidy(@PathVariable String lockerCode) {
                            tidier.tidy(lockerCode);
                        }

                        @PostMapping("/lockers/{lockerCode}/open")
                        public void open(@PathVariable String lockerCode) {
                            store.open(lockerCode);
                        }

                        @PostMapping("/lockers/{lockerCode}/close")
                        public void close(@PathVariable String lockerCode) {
                            MDC.put("lockerCode", lockerCode);
                            try {
                                store.close(lockerCode);
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }

                        @PostMapping("/lockers/{lockerCode}/reopen")
                        public void reopen(@PathVariable String lockerCode) {
                            try (var mdc = MDC.putCloseable("lockerCode", lockerCode)) {
                                store.open(lockerCode);
                            }
                        }

                        @PostMapping("/lockers/{lockerCode}/swap")
                        public void swap(@PathVariable String lockerCode, String otherCode) {
                            store.close(lockerCode);
                            MDC.put("lockerCode", otherCode);
                            try {
                                store.open(otherCode);
                            } finally {
                                MDC.remove("lockerCode");
                            }
                        }
                    }
                    """);
            // #285: started lines go only to endpoints known to be quiet; these are (a traffic pattern)
            Path traffic = a.resolve(".logast/decisions/traffic.yaml");
            Files.createDirectories(traffic.getParent());
            Files.writeString(traffic, "patterns:\n  \"POST /lockers/**\": 20\nentrypoints: {}\n");
        });
        // the started lines of the controller are written and applied: each lands inside the MDC scope its method opens with
        // (#231: the first apply writes generated ones; messages.yaml then asks for domain words in the same form)
        long filled = editDecisions(app.resolve(".logast/decisions/messages.yaml"), root -> fillMessages(root, (hint, where) ->
                (hint.matches("Entry log for [^\"]*") || hint.startsWith("Say what this is in domain terms, keeping the form '{subject} started'"))
                        && where.startsWith("src/main/java/com/example/e2e/locker/LockerController")
                        ? "Locker change started" : null, false));
        assertThat(filled).as("messages.yaml asks for the controller's started lines").isPositive();
        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        String trace = Files.readString(app.resolve(".logast/reports/apply-trace.txt"));
        assertThat(trace.contains("== pass 2") ? trace.substring(trace.indexOf("== pass 2")) : "")
                .as("pass 2 applies nothing:\n" + trace).doesNotContain("applying");
        String fourth = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(third + fourth).doesNotContain("CHECK FAILED");
        assertThat(fourth).as("a further apply changes nothing").contains("nothing to change");
        Files.writeString(app.resolve("OUTPUT.txt"), Files.readString(app.resolve("OUTPUT.txt"))
                + "\n=== after writing the controller's started lines\n" + third);
        compile(app);
        Map<String, String> actual = files(app);
        String controller = actual.get("src/main/java/com/example/e2e/locker/LockerController.java");
        assertThat(controller).as("#12: the started line is inside the scope the method opens with")
                .contains("try (var mdc = MdcScope.of(\"lockerCode\", lockerCode)) {\n            log.debug(\"Locker change started\");")
                .doesNotContain("{\n        log.debug(\"Locker change started\");\n        try (var mdc");
        String sweep = actual.get("src/main/java/com/example/e2e/locker/LockerSweepJob.java");
        assertThat(sweep).as("#79: a derived value is not the caller's: its scope stays (restoring) and is still logged")
                .contains("MdcScope.of(\"lockerCode\", slot)").contains("MdcScope.of(\"lockerCode\", lockerCode.strip())")
                .contains("MdcScope.of(\"lockerCode\", \"L-\" + lockerCode)").contains("MdcScope.of(\"lockerCode\", lockerCode.toLowerCase())")
                .as("#79: the caller's own value (the source parameter, unchanged) is unwrapped")
                .contains("void recount(String lockerCode) {\n        log.info(\"Locker recounted\");");
        assertThat(actual.get("src/main/java/com/example/e2e/locker/LockerTidier.java"))
                .contains("MdcScope.of(\"lockerCode\", lockerCode.trim())");
        assertThat(actual.get("FINDINGS.txt")).as("#79: each derived value is reported for a decision")
                .contains("sets it to slot, not provably").contains("sets it to lockerCode.strip(), not provably")
                .contains("sets it to \"L-\" + lockerCode, not provably").contains("sets it to lockerCode.toLowerCase(), not provably")
                .contains("sets it to lockerCode.trim(), not provably");
        golden(EXPECTED.resolveSibling("expected-mdc-placement"), actual);
    }

    /**
     * Lombok not on logast's classpath (missing from a copied classpath; the service still compiles with it): @Slf4j
     * loggers do not resolve. Their log calls are recognised by name, so rules see the lines they add (they used to add
     * them again on every pass), new loggers are still @Slf4j (the sources import it), apply converges in one run and
     * warns. Every file must equal e2e/expected: the same result as with Lombok, plus the warning.
     */
    @Test
    void withoutLombokOnTheClasspathItConvergesAndWarns() throws IOException {
        List<String> cp = Files.readAllLines(Path.of(CLASSPATH)).stream().filter(l -> !l.contains("lombok")).toList();
        assertThat(cp).as("the e2e classpath had Lombok").hasSizeLessThan(Files.readAllLines(Path.of(CLASSPATH)).size());
        Path cpFile = tmp.resolve("classpath-nolombok.txt");
        Files.write(cpFile, cp);
        Map<String, String> actual = migrate(tmp.resolve("app"), cpFile.toString(), app -> {
        });
        assertThat(actual.get("OUTPUT.txt")).as("apply says the loggers did not resolve").contains("recognised by name only");
        Map<String, String> withoutWarning = new TreeMap<>(actual);
        withoutWarning.put("OUTPUT.txt", actual.get("OUTPUT.txt").lines().filter(l -> !l.contains("recognised by name only"))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n")));
        assertSameAsMain(withoutWarning);
    }

    /**
     * Texts are written, then a log line is added above them in the same method (by hand, or a later logast run):
     * the ids of the lines below shift. Each text must still land on the line it was written for, never on another
     * one. Every file must equal e2e/expected-shifted.
     */
    @Test
    void writtenTextsFollowTheirLineWhenItsIdShifts() throws IOException {
        Path app = tmp.resolve("app");
        migrate(app, CLASSPATH, a -> {
        });
        writeTexts(app);
        // the reworded line in PaymentClient.charge is keyed by its place among the method's log calls
        long reworded = editDecisions(app.resolve(".logast/decisions/messages.yaml"), root -> fillMessages(root, (hint, where) ->
                hint.matches("(?s)Reword this DEBUG message[^\"]*was: Charging order.*") ? "Charging the card" : null, true));
        assertThat(reworded).as("messages.yaml asks to reword the charge line").isPositive();
        Path job = app.resolve("src/main/java/com/example/e2e/pledge/PledgeCleanupJob.java");
        String text = Files.readString(job);
        String shifted = text.replace("    public void cleanup() {\n", "    public void cleanup() {\n        log.debug(\"Cleanup tick\");\n");
        assertThat(shifted).as("the line is added").isNotEqualTo(text);
        Files.writeString(job, shifted);
        Path client = app.resolve("src/main/java/com/example/e2e/order/PaymentClient.java");
        String c = Files.readString(client);
        // D1b: the order's scope opens inside the method's own try, the line sits in it
        String cShifted = c.replace("\n                log.debug(\"Charging order", "\n                log.debug(\"Charge requested\");\n                log.debug(\"Charging order");
        assertThat(cShifted).as("a line above the reworded one").isNotEqualTo(c);
        Files.writeString(client, cShifted);

        String third = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        Files.writeString(app.resolve("OUTPUT.txt"), Files.readString(app.resolve("OUTPUT.txt"))
                + "\n=== after writing the texts and adding a line above them\n" + third);
        compile(app);
        Map<String, String> actual = files(app);
        String result = actual.get("src/main/java/com/example/e2e/pledge/PledgeCleanupJob.java");
        assertThat(result).as("each text on its own line").contains("log.info(\"Pledge sweep started\")")
                .contains("log.info(\"Pledge sweep completed [pledgeCount={}]\"").contains("log.debug(\"Cleanup tick\")");
        assertThat(actual.get("src/main/java/com/example/e2e/order/PaymentClient.java")).as("the reworded line, not the one above it")
                .contains("log.debug(\"Charge requested\");").contains("log.debug(\"Charging the card [amountCents={}]\"");
        golden(EXPECTED.resolveSibling("expected-shifted"), actual);
    }

    /**
     * init on a service without logast.yaml: everything it writes, and its output, which spells out the whole flow
     * (apply, fill in the files apply creates, apply again on the migrated code, review). The source files stay as they
     * are. Every file init writes must equal e2e/expected-init.
     */
    @Test
    void initWritesItsFilesAndSpellsOutTheFlow() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Files.delete(app.resolve("logast.yml"));
        Map<String, String> before = files(app);
        String output = run(app, "init", app.toString(), "--no-classpath");
        Files.writeString(app.resolve("OUTPUT.txt"), output);
        assertThat(output).as("the flow, in order").containsSubsequence("logast apply .", "git diff",
                "optional: logast review", "Then logast apply . again");
        assertThat(output).as("#122: nothing after the apply reads as required").doesNotContain("fill in").doesNotContain("--auto");
        Map<String, String> written = new TreeMap<>();
        files(app).forEach((k, v) -> {
            if (!v.equals(before.get(k))) {
                written.put(k, v);
            }
        });
        assertThat(written.keySet()).as("init changes no source file").noneMatch(k -> k.startsWith("src/"));
        assertThat(written).as("init does not create the files to fill in").doesNotContainKeys(".logast/decisions/messages.yaml", ".logast/decisions/metrics.yaml");
        golden(EXPECTED.resolveSibling("expected-init"), written);
    }

    /**
     * #254: the starter from GitHub Packages (support.repository on maven.pkg.github.com): the repository goes into the
     * build with GitHub's credentials convention (gpr.user / gpr.key, else GITHUB_ACTOR / GITHUB_TOKEN), as GitHub
     * Packages wants a token even for a public package; the result compiles.
     */
    @Test
    void theStarterFromGitHubPackagesComesWithItsCredentials() throws IOException {
        starterClasses = Path.of(System.getProperty("logast.e2e.support"));
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, a -> {
            Path yml = a.resolve("logast.yml");
            String text = Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [tracing]")
                    .replace("support:\n  mode: vendor\n", "support:\n  mode: dependency\n  repository: https://maven.pkg.github.com/example/logast\n");
            assertThat(text).contains("repository: https://maven.pkg.github.com/example/logast");
            Files.writeString(yml, text);
        });
        String build = actual.get("build.gradle.kts");
        assertThat(build).as(build).contains("dev.logast:logging-support", "url = uri(\"https://maven.pkg.github.com/example/logast\")",
                "name = \"githubExampleLogast\"",
                // #257: the repository's own pair first, so one machine reads packages of several owners
                "providers.gradleProperty(\"githubExampleLogastUsername\").orElse(providers.gradleProperty(\"gpr.user\"))"
                        + ".orElse(providers.environmentVariable(\"GITHUB_ACTOR\"))",
                "providers.gradleProperty(\"githubExampleLogastPassword\").orElse(providers.gradleProperty(\"gpr.key\"))"
                        + ".orElse(providers.environmentVariable(\"GITHUB_TOKEN\"))");

        // #277: the order says a token is needed even to read, and names the workflow that runs Gradle without packages: read
        Path pre = tmp.resolve("pre");
        copy(BEFORE, pre);
        Path yml = pre.resolve("logast.yml");
        Files.writeString(yml, Files.readString(yml).replaceFirst("(?m)^packs: .*$", "packs: [tracing]")
                .replace("support:\n  mode: vendor\n", "support:\n  mode: dependency\n  repository: https://maven.pkg.github.com/example/logast\n"));
        Path workflow = pre.resolve(".github/workflows/ci.yml");
        Files.createDirectories(workflow.getParent());
        Files.writeString(workflow, "on: push\njobs:\n  build:\n    runs-on: ubuntu-latest\n    steps:\n      - run: ./gradlew build\n");
        run(pre, "scan", pre.toString(), "--classpath-file", CLASSPATH);
        assertThat(Files.readString(pre.resolve(".logast/reports/orders.json")))
                .contains("needs a token even to read", "githubExampleLogastUsername", "packages: read",
                        "Workflows running Gradle without it: .github/workflows/ci.yml");
    }

    @Test
    void springBoot3UsesMicrometerTracingDependencies() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path build = app.resolve("build.gradle.kts");
            String text = Files.readString(build);
            String boot3 = text.replace("plugins { java }", "plugins {\n    java\n    id(\"org.springframework.boot\") version \"3.5.7\"\n}");
            assertThat(boot3).as("the scenario declares the target Spring Boot version").isNotEqualTo(text);
            boot3 = boot3.replace("spring-boot-starter-webmvc", "spring-boot-starter-web")
                    .replace("dependencies {", "repositories { mavenCentral() }\n\ndependencies {\n"
                            + "    implementation(platform(\"org.springframework.boot:spring-boot-dependencies:3.5.7\"))");
            // a non-OpenTelemetry agent: once the OTel dependencies are added, it must not read as the OTel Java agent
            boot3 += "\ntasks.withType<Test>().configureEach { jvmArgs(\"-javaagent:/libs/mockito-core.jar\") }\n";
            Files.writeString(build, boot3);
        });

        String build = actual.get("build.gradle.kts");
        assertThat(build).contains("org.springframework.boot:spring-boot-starter-actuator")
                .contains("io.micrometer:micrometer-tracing-bridge-otel")
                .contains("io.opentelemetry:opentelemetry-exporter-otlp")
                .doesNotContain("spring-boot-starter-opentelemetry");
        assertThat(build.split("spring-boot-starter-actuator", -1)).hasSize(2);
        assertThat(build.split("micrometer-tracing-bridge-otel", -1)).hasSize(2);
        assertThat(build.split("opentelemetry-exporter-otlp", -1)).hasSize(2);
        assertThat(actual.get("FINDINGS.txt")).doesNotContain("Java agent");
        assertBoot3PropertyNames(actual);
        assertThat(actual.get("FINDINGS.txt")).as("the Boot 3.5 endpoint property").contains("management.otlp.tracing.endpoint");
        golden(EXPECTED.resolveSibling("expected-boot3"), actual);
    }

    @Test
    void springBoot3FlagsExistingConflictingOpenTelemetrySetup() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path build = app.resolve("build.gradle.kts");
            String text = Files.readString(build);
            String boot3 = text.replace("plugins { java }", "plugins {\n    java\n    id(\"org.springframework.boot\") version \"3.5.7\"\n}")
                    .replace("spring-boot-starter-webmvc", "spring-boot-starter-web")
                    .replace("dependencies {", "repositories { mavenCentral() }\n\ndependencies {\n"
                            + "    implementation(platform(\"org.springframework.boot:spring-boot-dependencies:3.5.7\"))\n"
                            + "    implementation(\"org.springframework.boot:spring-boot-starter-opentelemetry\")\n"
                            + "    implementation(\"io.micrometer:micrometer-tracing-bridge-otel\")\n"
                            + "    implementation(\"io.micrometer:micrometer-tracing-bridge-brave\")\n"
                            + "    implementation(\"io.opentelemetry.instrumentation:opentelemetry-spring-boot-starter\")");
            boot3 += "\ntasks.withType<JavaExec>().configureEach { jvmArgs(\"-javaagent:/opt/opentelemetry-javaagent.jar\") }\n";
            assertThat(boot3).as("the scenario declares the target Spring Boot version and conflicting integrations")
                    .isNotEqualTo(text);
            Files.writeString(build, boot3);
        });

        String build = actual.get("build.gradle.kts");
        assertThat(build).contains("spring-boot-starter-opentelemetry")
                .contains("micrometer-tracing-bridge-otel")
                .contains("micrometer-tracing-bridge-brave")
                .doesNotContain("spring-boot-starter-actuator")
                .doesNotContain("opentelemetry-exporter-otlp");
        assertThat(actual.get("FINDINGS.txt")).contains("Spring Boot 4 starter")
                .contains("only one tracer bridge")
                .contains("OpenTelemetry Java agent")
                .contains("OpenTelemetry Spring Boot starter is already present");
        assertBoot3PropertyNames(actual);
        golden(EXPECTED.resolveSibling("expected-boot3-conflict"), actual);
    }

    @Test
    void springBoot4UsesOpenTelemetryStarter() throws IOException {
        Path classpath = classpathWithoutOtelStarter();
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath.toString(), app -> {
            Path build = app.resolve("build.gradle.kts");
            String text = Files.readString(build);
            String boot4 = text.replace("plugins { java }", "plugins {\n    java\n    id(\"org.springframework.boot\") version \"4.1.2\"\n}")
                    .replace("dependencies {", "repositories { mavenCentral() }\n\ndependencies {\n"
                            + "    implementation(platform(\"org.springframework.boot:spring-boot-dependencies:4.1.2\"))");
            assertThat(boot4).as("the scenario declares the target Spring Boot version").isNotEqualTo(text);
            Files.writeString(build, boot4);
        });

        String build = actual.get("build.gradle.kts");
        assertThat(build).contains("org.springframework.boot:spring-boot-starter-opentelemetry")
                .doesNotContain("micrometer-tracing-bridge-otel");
        assertThat(build.split("spring-boot-starter-opentelemetry", -1)).hasSize(2);
        golden(EXPECTED.resolveSibling("expected-boot4"), actual);
    }

    /**
     * #80: the dependencies live in a script the build file applies (Groovy, apply from: 'gradle/dependencies.gradle').
     * The OpenTelemetry starter goes into that script's dependencies block, in its DSL; what it already declares is
     * seen there and not added again, and the build file stays as it is.
     */
    @Test
    void dependenciesGoIntoTheScriptTheBuildFileApplies() throws IOException {
        Path classpath = classpathWithoutOtelStarter();
        String buildGradle = """
                plugins {
                    id 'java'
                    id 'org.springframework.boot' version '4.1.2'
                }

                repositories { mavenCentral() }

                apply from: 'gradle/dependencies.gradle'
                """;
        Map<String, String> actual = migrate(tmp.resolve("app"), classpath.toString(), app -> {
            Files.delete(app.resolve("build.gradle.kts"));
            Files.writeString(app.resolve("build.gradle"), buildGradle);
            Files.createDirectories(app.resolve("gradle"));
            Files.writeString(app.resolve("gradle/dependencies.gradle"), """
                    dependencies {
                        implementation platform('org.springframework.boot:spring-boot-dependencies:4.1.2')
                        implementation 'org.springframework.boot:spring-boot-starter-webmvc'
                        implementation 'org.springframework:spring-jdbc'
                        implementation 'io.micrometer:micrometer-observation'
                        implementation 'io.micrometer:context-propagation'
                    }
                    """);
        });

        assertThat(actual.get("build.gradle")).as("the build file has no dependencies block: left as is").isEqualTo(buildGradle);
        String dependencies = actual.get("gradle/dependencies.gradle");
        assertThat(dependencies).contains("    implementation 'org.springframework.boot:spring-boot-starter-opentelemetry'\n")
                .doesNotContain("micrometer-tracing-bridge-otel");
        assertThat(dependencies.split("spring-boot-starter-opentelemetry", -1)).hasSize(2);
        assertThat(dependencies.split("micrometer-observation", -1)).as("declared in the applied script: not added again").hasSize(2);
        assertThat(dependencies.split("context-propagation", -1)).hasSize(2);
        golden(EXPECTED.resolveSibling("expected-applied-dependencies"), actual);
    }

    @Test
    void removesCurrentClockFromBusinessEventAndKeepsBusinessTimestamp() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/timestamp/RefundJob.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.timestamp;

                    import java.time.LocalDateTime;
                    import java.time.OffsetDateTime;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class RefundJob {
                        private static final Logger log = LoggerFactory.getLogger(RefundJob.class);

                        void run(OffsetDateTime createdAt) {
                            log.info("Refund started [now={}]", LocalDateTime.now());
                            log.info("Refund completed [createdAt={}]", createdAt);
                        }
                    }
                    """);
        });

        String result = actual.get("src/main/java/com/example/e2e/timestamp/RefundJob.java");
        assertThat(result).contains("log.info(\"Refund started\")")
                .contains("log.info(\"Refund completed [createdAt={}]\", createdAt)")
                .doesNotContain("LocalDateTime.now()");
        golden(EXPECTED.resolveSibling("expected-business-timestamp"), actual);
    }

    @Test
    void marksFillAndMetricsReviewFindingsOnTheirLogStatements() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/review/ReviewMarkers.java");
            Files.createDirectories(source.getParent());
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml) + "reporting:\n  sourceComments: true\n");   // off by default (#72)
            Files.writeString(source, """
                    package com.example.e2e.review;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class ReviewMarkers {
                        private static final Logger log = LoggerFactory.getLogger(ReviewMarkers.class);

                        void run(String value) {
                            log.warn("doing {} with something something", value);
                            log.info("Refund completed");
                        }
                    }
                    """);
        });

        String source = actual.get("src/main/java/com/example/e2e/review/ReviewMarkers.java");
        assertThat(source).contains("// logast: LOG_FORMAT ").contains("// logast: METRIC_OUTCOME_UNMEASURED ");
        assertThat(actual.get(".logast/decisions/messages.yaml")).contains("FMT-").contains("doing");
        assertThat(actual.get(".logast/decisions/metrics.yaml")).contains("OUM-").contains("_where");
        golden(EXPECTED.resolveSibling("expected-source-markers"), actual);
    }

    /**
     * #72: .logast/reports/coverage.txt accounts for every log call: fixed, reported, ignored, skipped with the reason recorded
     * where the rule passes it over, or checked. e2e/before has fixed, reported, checked and some skips (a log helper,
     * a constant template, TRACE, the copied support classes); the shapes it lacks are added here: a protected message,
     * another logging API, an ignore comment, a fluent call with and without a message, a message from an argument.
     */
    @Test
    void everyLogCallIsAccountedFor() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("logging:\n",
                    "logging:\n  protectedMessages: ['^Payment gateway unavailable']\n"));
            Path dir = app.resolve("src/main/java/com/example/e2e/ledger");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("GatewayCalls.java"), """
                    package com.example.e2e.ledger;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class GatewayCalls {
                        private static final Logger log = LoggerFactory.getLogger(GatewayCalls.class);

                        void charge(String gatewayId, String reply) {
                            log.warn("Payment gateway unavailable [gatewayId={}]", gatewayId);
                            log.debug("{}", reply);
                            log.atDebug().addKeyValue("gatewayId", gatewayId).log("Gateway reply received");
                            log.atDebug().addKeyValue("gatewayId", gatewayId).log();
                            log.info("Gateway {} charged", gatewayId); // logast:ignore LOG_FORMAT METRIC_OUTCOME_UNMEASURED
                        }

                        void store(String gatewayRef) {
                            log.atInfo().addKeyValue("gateway_ref", gatewayRef).log("Gateway reply stored");
                        }
                    }
                    """);
            Files.writeString(dir.resolve("LegacyGateway.java"), """
                    package com.example.e2e.ledger;

                    import java.util.logging.Logger;

                    class LegacyGateway {
                        private static final Logger log = Logger.getLogger(LegacyGateway.class.getName());

                        void refund(String gatewayId) {
                            log.info("Gateway refund requested");
                        }
                    }
                    """);
        });

        String coverage = actual.get(".logast/reports/coverage.txt");
        assertThat(coverage).as("every outcome").contains("  fixed    ", "  reported ", "  ignored  LOG_FORMAT", "  checked  ");
        assertThat(coverage).as("every skip reason").contains("protected message", "message not a literal", "message comes from an argument",
                "fluent call", "no message", "TRACE level", "inside a log helper", "logging-support code",
                "other logging API: java.util.logging");
        assertThat(actual.get("src/main/java/com/example/e2e/ledger/GatewayCalls.java"))
                .as("#22: a property key gets the name a [k=v] key would (keyStyle camel)")
                .contains("log.atInfo().addKeyValue(\"gatewayRef\", gatewayRef).log(").doesNotContain("gateway_ref");
        assertThat(actual.get("FINDINGS.txt")).as("the one coverage line (#101)").containsPattern("(?m)^Log lines: \\d+ — .*\\d+ not checked \\(.logast/reports/coverage.txt\\)$");
        golden(EXPECTED.resolveSibling("expected-log-call-coverage"), actual);
    }

    @Test
    void flagsInlineNamedPlaceholderWithoutRewordingItsMessage() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/review/ScheduleCanceller.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.review;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class ScheduleCanceller {
                        private static final Logger log = LoggerFactory.getLogger(ScheduleCanceller.class);

                        void cancel(String orderId) {
                            log.info("No schedules found for given orderId: {}. There was nothing to cancel.", orderId);
                        }
                    }
                    """);
        });

        String source = actual.get("src/main/java/com/example/e2e/review/ScheduleCanceller.java");
        assertThat(source).contains("log.info(\"No schedules found for given orderId: {}. There was nothing to cancel.\", orderId);\n").doesNotContain("// logast:");
        assertThat(actual.get(".logast/decisions/messages.yaml")).contains("FMT-").contains("orderId");
        assertThat(actual.get("FINDINGS.txt")).contains("No schedules found for given orderId");
        golden(EXPECTED.resolveSibling("expected-inline-named-placeholder"), actual);
    }

    /** #61: an ignore names rules exactly (METRIC_TAG_KEY is a prefix of METRIC_TAG_KEYS_MISMATCH); ignore-file covers a file. */
    @Test
    void suppressesOnlyTheRulesAnIgnoreNames() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml) + "metrics:\n  tags:\n    outcome: { aliases: [result] }\n");
            Path dir = app.resolve("src/main/java/com/example/e2e/suppress");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("ParcelCounters.java"), """
                    package com.example.e2e.suppress;

                    import io.micrometer.core.instrument.MeterRegistry;

                    class ParcelCounters {
                        private final MeterRegistry registry;

                        ParcelCounters(MeterRegistry registry) {
                            this.registry = registry;
                        }

                        void shipped() {
                            // logast:ignore METRIC_TAG_KEYS_MISMATCH
                            registry.counter("parcel.shipped", "result", "ok").increment();
                        }

                        void returned() {
                            registry.counter("parcel.returned", "result", "ok").increment(); // logast:ignore METRIC_TAG_KEY
                        }

                        void held() {
                            // logast:ignore METRIC_REGISTERED_PER_CALL, METRIC_TAG_KEY -- the tag is read by an old dashboard
                            registry.counter("parcel.held", "result", "ok").increment();
                        }

                        void lost() {
                            // logast:ignore
                            registry.counter("parcel.lost", "result", "ok").increment();
                        }
                    }
                    """);
            Files.writeString(dir.resolve("ParcelGauges.java"), """
                    package com.example.e2e.suppress;

                    // logast:ignore-file METRIC_TAG_KEY

                    import io.micrometer.core.instrument.MeterRegistry;

                    class ParcelGauges {
                        private final MeterRegistry registry;

                        ParcelGauges(MeterRegistry registry) {
                            this.registry = registry;
                        }

                        void sorted() {
                            registry.counter("parcel.sorted", "result", "ok").increment();
                        }
                    }
                    """);
        });

        String counters = actual.get("src/main/java/com/example/e2e/suppress/ParcelCounters.java");
        // the ignore names another rule: the tag key is still renamed
        assertThat(counters).contains("registry.counter(\"parcel.shipped\", \"outcome\", \"ok\")")
                .contains("registry.counter(\"parcel.returned\", \"result\", \"ok\")")
                .contains("registry.counter(\"parcel.held\", \"result\", \"ok\")")
                .contains("registry.counter(\"parcel.lost\", \"result\", \"ok\")");
        assertThat(actual.get("src/main/java/com/example/e2e/suppress/ParcelGauges.java"))
                .contains("registry.counter(\"parcel.sorted\", \"result\", \"ok\")");
        golden(EXPECTED.resolveSibling("expected-suppressions"), actual);
    }

    /**
     * #69: a collection logged next to its own size is not rewritten to a second count, it is reported for rewording
     * (collections of domain objects: a list of plain values is logged as it is, D2).
     */
    @Test
    void reportsCollectionWhoseSizeIsAlreadyLogged() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/review/KeyRegistry.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.review;

                    import java.util.ArrayList;
                    import java.util.List;
                    import java.util.Set;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class KeyRegistry {
                        private static final Logger log = LoggerFactory.getLogger(KeyRegistry.class);
                        private final List<Item> items = new ArrayList<>();

                        record Key(String name) {
                        }

                        record Item(String name) {
                        }

                        List<Item> getItems() {
                            return items;
                        }

                        void register(Set<Key> existingKeys) {
                            log.warn("{} keys have an entity already associated with them: {}", existingKeys.size(), existingKeys);
                        }

                        void flush() {
                            log.info("Flushing {} pending items: {}", getItems().size(), getItems());
                        }
                    }
                    """);
        });

        String source = actual.get("src/main/java/com/example/e2e/review/KeyRegistry.java");
        assertThat(source)
                .contains("log.warn(\"{} keys have an entity already associated with them: {}\", existingKeys.size(), existingKeys);\n")
                .contains("log.info(\"Flushing {} pending items: {}\", getItems().size(), getItems());\n")
                .doesNotContain("existingKeys.size(), existingKeys.size()")
                .doesNotContain("getItems().size(), getItems().size()");
        assertThat(actual.get("FINDINGS.txt"))
                .contains("keys have an entity already associated with them")
                .contains("already logs its size (existingKeys.size())")
                .contains("Call: log.warn(\"{} keys have an entity already associated with them: {}\", existingKeys.size(), existingKeys)")
                .contains("already logs its size (getItems().size())");
        golden(EXPECTED.resolveSibling("expected-collection-size-logged"), actual);
    }

    /**
     * #13: an argument with no letter or digit ("()", "-", '(') has no name to derive a key from. The empty key wrote
     * "[binCode={}, ={}]" (logged as "[binCode=B1, =()]"), which is not house format, so every apply prepended "[=]".
     */
    @Test
    void punctuationArgumentGetsANamedSuffixKey() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve("src/main/java/com/example/e2e/review/BinChecker.java");
            Files.createDirectories(source.getParent());
            Files.writeString(source, """
                    package com.example.e2e.review;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;

                    class BinChecker {
                        private static final Logger log = LoggerFactory.getLogger(BinChecker.class);

                        void check(String binCode) {
                            log.info("Bin checked {} {}", binCode, "()");
                        }

                        void empty(char marker) {
                            log.info("Bin emptied: {}", '-');
                        }
                    }
                    """);
        });

        String source = actual.get("src/main/java/com/example/e2e/review/BinChecker.java");
        assertThat(source)
                .contains("log.info(\"Bin checked [binCode={}, value={}]\", binCode, \"()\");\n")
                .contains("log.info(\"Bin emptied [value={}]\", '-');\n")
                .doesNotContain("[=").doesNotContain(", ={}");
        assertThat(actual.get("FINDINGS.txt")).doesNotContain("[=").doesNotContain(", ={}");
        golden(EXPECTED.resolveSibling("expected-punctuation-argument"), actual);
    }

    /**
     * #64: resolver beans put the value they resolve into MDC while they are created (constructor, @PostConstruct) and a
     * job started at startup (CommandLineRunner, ApplicationReadyEvent) resolves the same value again and puts it itself.
     * The startup writes stick to the startup thread: the context belongs at the job, with the values of that run.
     */
    @Test
    void resolverContextMovesToTheJob() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path yml = app.resolve("logast.yml");
            Files.writeString(yml, Files.readString(yml).replace("vocabulary:\n", """
                    vocabulary:
                      country:
                        mdc:
                          key: countryCode
                          sources:
                            params: [countryCode]
                      week:
                        mdc:
                          key: targetWeek
                          sources:
                            params: [targetWeek]
                    """));
            Path dir = app.resolve("src/main/java/com/example/e2e/weekly");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("CountryCodeResolver.java"), """
                    package com.example.e2e.weekly;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.beans.factory.annotation.Value;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class CountryCodeResolver {
                        private static final Logger log = LoggerFactory.getLogger(CountryCodeResolver.class);
                        private final String countryCode;

                        public CountryCodeResolver(@Value("${weekly.country:HU}") String countryCode) {
                            this.countryCode = countryCode;
                            MDC.put("countryCode", countryCode);
                            log.info("Country code resolved [countryCode={}]", countryCode);
                        }

                        public String countryCode() {
                            return countryCode;
                        }
                    }
                    """);
            Files.writeString(dir.resolve("TargetWeekResolver.java"), """
                    package com.example.e2e.weekly;

                    import jakarta.annotation.PostConstruct;
                    import java.time.LocalDate;
                    import java.time.temporal.IsoFields;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class TargetWeekResolver {
                        private static final Logger log = LoggerFactory.getLogger(TargetWeekResolver.class);
                        private String targetWeek;

                        @PostConstruct
                        void init() {
                            targetWeek = String.valueOf(LocalDate.now().get(IsoFields.WEEK_OF_WEEK_BASED_YEAR));
                            MDC.put("targetWeek", targetWeek);
                            log.info("Target week resolved [targetWeek={}]", targetWeek);
                        }

                        public String forCountry(String countryCode) {
                            log.info("Target week checked [countryCode={}]", countryCode);
                            return targetWeek;
                        }

                        public String targetWeek() {
                            return targetWeek;
                        }
                    }
                    """);
            Files.writeString(dir.resolve("WeeklyCloseRunner.java"), """
                    package com.example.e2e.weekly;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.boot.CommandLineRunner;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class WeeklyCloseRunner implements CommandLineRunner {
                        private static final Logger log = LoggerFactory.getLogger(WeeklyCloseRunner.class);
                        private final CountryCodeResolver countryCodeResolver;
                        private final TargetWeekResolver targetWeekResolver;

                        public WeeklyCloseRunner(CountryCodeResolver countryCodeResolver, TargetWeekResolver targetWeekResolver) {
                            this.countryCodeResolver = countryCodeResolver;
                            this.targetWeekResolver = targetWeekResolver;
                        }

                        @Override
                        public void run(String... args) {
                            MDC.put("countryCode", countryCodeResolver.countryCode());
                            MDC.put("targetWeek", targetWeekResolver.targetWeek());
                            log.info("Weekly close started");
                            close();
                            log.info("Weekly close completed");
                            MDC.clear();
                        }

                        private void close() {
                            log.debug("Weekly close rows written [week={}]", targetWeekResolver.forCountry(countryCodeResolver.countryCode()));
                        }
                    }
                    """);
            Files.writeString(dir.resolve("WeeklyReportStarter.java"), """
                    package com.example.e2e.weekly;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.slf4j.MDC;
                    import org.springframework.boot.context.event.ApplicationReadyEvent;
                    import org.springframework.context.event.EventListener;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class WeeklyReportStarter {
                        private static final Logger log = LoggerFactory.getLogger(WeeklyReportStarter.class);
                        private final TargetWeekResolver targetWeekResolver;

                        public WeeklyReportStarter(TargetWeekResolver targetWeekResolver) {
                            this.targetWeekResolver = targetWeekResolver;
                        }

                        @EventListener(ApplicationReadyEvent.class)
                        public void onReady() {
                            MDC.put("targetWeek", targetWeekResolver.targetWeek());
                            try {
                                log.info("Weekly report started");
                            } finally {
                                MDC.remove("targetWeek");
                            }
                        }
                    }
                    """);
        });
        String weekly = "src/main/java/com/example/e2e/weekly/";
        assertThat(actual.get(weekly + "CountryCodeResolver.java") + actual.get(weekly + "TargetWeekResolver.java"))
                .as("no MDC write is left in the resolvers: the startup thread keeps no context")
                .doesNotContain("MDC").doesNotContain("MdcScope")
                .as("their startup logs have no scope to carry the value: it stays in the line")
                .contains("Country code resolved [countryCode={}]").contains("Target week resolved [targetWeek={}]");
        assertThat(actual.get(weekly + "WeeklyCloseRunner.java")).as("the job scopes the values of its run")
                .contains("try (var mdc = MdcScope.of(\"countryCode\", countryCodeResolver.countryCode(), \"targetWeek\", "
                        + "targetWeekResolver.targetWeek())) {").doesNotContain("MDC.clear()");
        assertThat(actual.get(weekly + "WeeklyReportStarter.java")).as("the startup hook scopes its own run; #272: it runs once "
                        + "per boot, so in an MdcScope, not an ObservedContext")
                .contains("        try (var mdc = MdcScope.of(\"targetWeek\", targetWeekResolver.targetWeek())) {\n")
                .doesNotContain("ObservedContext");
        golden(EXPECTED.resolveSibling("expected-resolver-context"), actual);
    }

    /**
     * #272: a method that runs once per boot and only does local work (a ready-event listener priming a cache) gets no
     * ObservedContext: a timer and span for one run per boot is noise, and so is its metrics-catalog constant. A ready
     * listener that starts work of the service (it may be the application's only entrypoint) is observed as that work,
     * named after the callee; the callee itself, also run by an hourly job, is not wrapped. A scheduled sweep that runs more
     * often than once a minute ({@code fixedDelay = 5000}, a {@code scheduleWithFixedDelay} every 5 seconds) logs no
     * INFO line per run: its outcome goes to DEBUG; an hourly job keeps its INFO lines.
     */
    @Test
    void oneShotAndFrequentJobsLogNoNoisePerRun() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = app.resolve("src/main/java/com/example/e2e/gate");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("GateWarmup.java"), """
                    package com.example.e2e.gate;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.boot.context.event.ApplicationReadyEvent;
                    import org.springframework.context.event.ContextRefreshedEvent;
                    import org.springframework.context.event.EventListener;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class GateWarmup {
                        private static final Logger log = LoggerFactory.getLogger(GateWarmup.class);

                        @EventListener(ApplicationReadyEvent.class)
                        public void warmUp() {
                            prime();
                        }

                        @EventListener
                        public void onRefresh(ContextRefreshedEvent event) {
                            prime();
                        }

                        private void prime() {
                            log.debug("Gate cache primed");
                        }
                    }
                    """);
            Files.writeString(dir.resolve("GateLoader.java"), """
                    package com.example.e2e.gate;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class GateLoader {
                        private static final Logger log = LoggerFactory.getLogger(GateLoader.class);

                        public void reload() {
                            log.info("Gate rules reloaded");
                        }
                    }
                    """);
            Files.writeString(dir.resolve("GateBoot.java"), """
                    package com.example.e2e.gate;

                    import org.springframework.boot.context.event.ApplicationReadyEvent;
                    import org.springframework.context.event.EventListener;
                    import org.springframework.scheduling.annotation.Scheduled;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class GateBoot {
                        private final GateLoader loader;

                        public GateBoot(GateLoader loader) {
                            this.loader = loader;
                        }

                        @EventListener(ApplicationReadyEvent.class)
                        public void onReady() {
                            loader.reload();
                        }

                        @Scheduled(cron = "0 15 * * * *")
                        public void refresh() {
                            loader.reload();
                        }
                    }
                    """);
            Files.writeString(dir.resolve("GateSweeper.java"), """
                    package com.example.e2e.gate;

                    import java.util.Map;
                    import java.util.concurrent.ConcurrentHashMap;
                    import java.util.concurrent.Executors;
                    import java.util.concurrent.ScheduledExecutorService;
                    import java.util.concurrent.TimeUnit;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.scheduling.annotation.Scheduled;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class GateSweeper {
                        private static final Logger log = LoggerFactory.getLogger(GateSweeper.class);
                        private final Map<String, Long> buckets = new ConcurrentHashMap<>();
                        private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

                        public GateSweeper() {
                            timer.scheduleWithFixedDelay(this::trim, 5, 5, TimeUnit.SECONDS);
                            timer.scheduleAtFixedRate(this::audit, 1, 1, TimeUnit.HOURS);
                        }

                        @Scheduled(fixedDelay = 5000)
                        public void evictIdle() {
                            buckets.entrySet().removeIf(e -> e.getValue() < System.currentTimeMillis() - 60_000);
                        }

                        @Scheduled(cron = "0 0 * * * *")
                        public void compact() {
                            buckets.clear();
                        }

                        void trim() {
                            log.debug("Gate buckets trimmed [count={}]", buckets.size());
                        }

                        void audit() {
                            log.debug("Gate buckets audited [count={}]", buckets.size());
                        }
                    }
                    """);
        });
        String gate = "src/main/java/com/example/e2e/gate/";
        assertThat(actual.get(gate + "GateWarmup.java")).as("a ready-event and a refresh listener run once per boot: no timer, "
                        + "no span, no catalog constant, no counter")
                .doesNotContain("ObservedContext").doesNotContain("GateMetrics")
                .as("they are still entrypoints: their run says it started").contains("log.info(\"Warm up started\");");
        assertThat(actual.get(gate + "GateBoot.java")).as("a ready listener that starts work is observed as that work")
                .contains("    public void onReady() {\n        ObservedContext.entrypoint(GateMetrics.GATE_LOADER_RELOAD)\n");
        assertThat(actual.get(gate + "GateLoader.java")).as("the work itself, reached by the hourly job too, is not wrapped")
                .doesNotContain("ObservedContext");
        String sweeper = actual.get(gate + "GateSweeper.java");
        assertThat(sweeper).as("fixedDelay = 5000: no started/completed INFO line per run (the scheduler observes it)")
                .contains("    @Scheduled(fixedDelay = 5000)\n    public void evictIdle() {\n        buckets.entrySet()")
                .as("an hourly job keeps its lines")
                .contains("    public void compact() {\n        log.info(\"Gate sweeper (compact) started\");");
        assertThat(sweeper).as("an executor task every 5 seconds: traced, its success line at DEBUG")
                .contains("timer.scheduleWithFixedDelay(() -> ObservedContext.entrypoint(GateMetrics.GATE_SWEEPER_TRIM).debugOnSuccess()"
                        + ".run(this::trim), 5, 5, TimeUnit.SECONDS);")
                .as("an hourly task keeps the INFO outcome")
                .contains("timer.scheduleAtFixedRate(ObservedContext.observed(\"gate-sweeper.audit\", this::audit), 1, 1, TimeUnit.HOURS);");
        assertThat(actual.get(gate + "GateMetrics.java")).as("the catalog has the sweeper's task, not the one-shots")
                .doesNotContain("WARM_UP").doesNotContain("ON_REFRESH");
    }

    /**
     * Shapes from a large service's adoption: a job polling every 60 s through a placeholder with a default and a
     * {@code timeUnit} gets no INFO line per run, and an AFTER_COMMIT listener without a rate of its own no started line
     * (#306); an {@code Object[]} passed as SLF4J's varargs array stays as it is (#303); the FAILED half of a status pair
     * before a rethrow stays (#304); the cause goes right after a multi-line argument list's last argument (#301).
     */
    @Test
    void adoptionShapesKeepTheirMeaning() throws IOException {
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path dir = app.resolve("src/main/java/com/example/e2e/board");
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("BoardPoller.java"), """
                    package com.example.e2e.board;

                    import java.util.concurrent.TimeUnit;
                    import org.springframework.scheduling.annotation.Scheduled;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class BoardPoller {
                        private final BoardSweep sweep;

                        public BoardPoller(BoardSweep sweep) {
                            this.sweep = sweep;
                        }

                        @Scheduled(fixedDelayString = "${board.poll.interval-seconds:60}", timeUnit = TimeUnit.SECONDS)
                        public void poll() {
                            sweep.refresh();
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoardMoved.java"), """
                    package com.example.e2e.board;

                    public record BoardMoved(String boardId) {
                    }
                    """);
            Files.writeString(dir.resolve("BoardMoveListener.java"), """
                    package com.example.e2e.board;

                    import org.springframework.stereotype.Component;
                    import org.springframework.transaction.event.TransactionPhase;
                    import org.springframework.transaction.event.TransactionalEventListener;

                    @Component
                    public class BoardMoveListener {
                        private final BoardSweep sweep;

                        public BoardMoveListener(BoardSweep sweep) {
                            this.sweep = sweep;
                        }

                        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
                        public void onMoved(BoardMoved event) {
                            sweep.refresh();
                        }
                    }
                    """);
            Files.writeString(dir.resolve("BoardSweep.java"), """
                    package com.example.e2e.board;

                    import java.util.List;
                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    @Component
                    public class BoardSweep {
                        private static final Logger log = LoggerFactory.getLogger(BoardSweep.class);

                        public void refresh() {
                            summary(3, 0, 12L);
                        }

                        void summary(int processed, int failed, long elapsedMs) {
                            String line = "Board sweep summary: processed={} failed={} elapsedMs={}";
                            Object[] args = {processed, failed, elapsedMs};
                            if (failed > 0) {
                                log.error(line, args);
                            } else {
                                log.info(line, args);
                            }
                        }

                        public void each(List<String> boards) {
                            for (String board : boards) {
                                long start = System.nanoTime();
                                try {
                                    clean(board);
                                    log.info("Board cleanup: board={} outcome=OK elapsedMs={}", board, (System.nanoTime() - start) / 1_000_000);
                                } catch (RuntimeException e) {
                                    log.error("Board cleanup: board={} outcome=FAILED elapsedMs={}", board, (System.nanoTime() - start) / 1_000_000);
                                    throw e;
                                }
                            }
                        }

                        public int parse(String raw) {
                            try {
                                return Integer.parseInt(raw);
                            } catch (NumberFormatException e) {
                                throw new IllegalArgumentException(
                                        "Invalid board size: " + e.getMessage()
                                );
                            }
                        }

                        void clean(String board) {
                        }

                        public void recover(String boardId, String orderId, String tenant) {
                            try {
                                clean(boardId);
                            } catch (IllegalStateException e) {
                                log.error("BOARD_RECOVERY_FAILED: board {} order {} tenant {}", boardId, orderId, tenant, e);
                            }
                        }
                    }
                    """);
            Files.writeString(app.resolve("src/main/resources/logback-spring.xml"), """
                    <configuration>
                        <include resource="org/springframework/boot/logging/logback/defaults.xml"/>
                        <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
                            <encoder class="net.logstash.logback.encoder.LogstashEncoder">
                                <includeMdcKeyName>traceId</includeMdcKeyName>
                            </encoder>
                        </appender>
                        <root level="INFO">
                            <appender-ref ref="JSON"/>
                        </root>
                    </configuration>
                    """);
        });
        golden(EXPECTED.resolveSibling("expected-adoption-shapes"), actual);
        String board = "src/main/java/com/example/e2e/board/";
        assertThat(actual.get(board + "BoardPoller.java")).as("#306: polled every 60 s").doesNotContain("started");
        assertThat(actual.getOrDefault(board + "BoardMoveListener.java", "")).as("#306: a listener without a rate").doesNotContain("started");
        String sweep = actual.get(board + "BoardSweep.java");
        assertThat(sweep).as("#303: the varargs array").contains("log.error(line, args);").doesNotContain("args.length");
        assertThat(sweep).as("#304: the FAILED status line stays").contains("outcome=FAILED");
        assertThat(sweep).as("#301: the cause after the last argument").contains("e.getMessage(), e\n");
        assertThat(actual.get("OUTPUT.txt")).as("#315: the lines whose ids moved into MDC are counted")
                .containsPattern("\\d+ log lines? no longer carr(y|ies) (their|its) ids? in the text \\(they are in MDC now\\)");
        assertThat(actual.get("OUTPUT.txt")).as("#316: the changes beyond logging are listed, file:line and method")
                .contains("Changes beyond logging (").containsPattern("src/main/java/com/example/e2e/\\S+\\.java:\\d+ \\S+ — ");
        assertThat(actual.get("src/main/resources/logback-spring.xml")).as("#296: the MDC keys the code writes reach the JSON logs")
                .contains("<includeMdcKeyName>traceId</includeMdcKeyName>\n            <includeMdcKeyName>orderId</includeMdcKeyName>");
    }

    /**
     * #316: --safe holds back every source file whose changes go beyond logging in a class no test mentions (this project
     * has no tests: all of them), and applies the rest; the result compiles.
     */
    @Test
    void safeHoldsBackChangesBeyondLoggingWithoutTests() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Map<String, String> before = new TreeMap<>();
        try (Stream<Path> s = Files.walk(app.resolve("src/main/java"))) {
            for (Path p : s.filter(Files::isRegularFile).toList()) {
                before.put(app.relativize(p).toString().replace('\\', '/'), Files.readString(p));
            }
        }
        String out = run(app, "apply", app.toString(), "--auto", "--write", "--safe", "--classpath-file", CLASSPATH);
        assertThat(out).as(out).contains("Held back (--safe, ").doesNotContain("CHECK FAILED");
        String held = out.substring(out.indexOf("Held back (--safe, ")).lines().findFirst().orElseThrow();
        String first = held.substring(held.indexOf(": ", held.indexOf("mentions")) + 2).split(", ")[0].strip();
        assertThat(Files.readString(app.resolve(first))).as("a held-back file is as it was: " + first).isEqualTo(before.get(first));
        long changed = before.entrySet().stream().filter(e -> {
            try {
                return !Files.readString(app.resolve(e.getKey())).equals(e.getValue());
            } catch (IOException x) {
                return false;
            }
        }).count();
        assertThat(changed).as("log-only changes still apply").isPositive();
        compile(app);
    }

    /**
     * #317: a fix an earlier apply made and a person changed back stays as the person left it on the next apply (said
     * in the output); --redo applies it again.
     */
    @Test
    void aFixChangedBackByHandIsLeftAsChanged() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        String rel = "src/main/java/com/example/e2e/order/OrderService.java";
        String original = Files.readString(app.resolve(rel));
        run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(Files.readString(app.resolve(rel))).as("the first apply changes the file").isNotEqualTo(original);
        Files.writeString(app.resolve(rel), original);   // a person reverts the whole file
        String again = run(app, "apply", app.toString(), "--auto", "--write", "--classpath-file", CLASSPATH);
        assertThat(again).as(again).contains("Left as you changed them (");
        assertThat(Files.readString(app.resolve(rel))).as("the person's version stands").isEqualTo(original);
        String redo = run(app, "apply", app.toString(), "--auto", "--write", "--redo", "--classpath-file", CLASSPATH);
        assertThat(redo).doesNotContain("Left as you changed them");
        assertThat(Files.readString(app.resolve(rel))).as("--redo applies them again").isNotEqualTo(original);
    }

    /**
     * #54: a project whose files end their lines with CRLF (written on Windows) gives the LF result with CRLF: edits
     * keep the file's line ending and the lines they insert use it too, so no file ends up with mixed line endings.
     */
    @Test
    void crlfFilesKeepTheirLineEndings() throws IOException {
        List<String> before = new ArrayList<>();
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            try (Stream<Path> s = Files.walk(app)) {
                for (Path p : s.filter(Files::isRegularFile).toList()) {
                    before.add(app.relativize(p).toString().replace('\\', '/'));
                    Files.writeString(p, Files.readString(p).replace("\n", "\r\n"));
                }
            }
        });
        assertThat(before).hasSizeGreaterThan(40);
        for (String rel : before) {
            if (actual.containsKey(rel)) {   // logast's own support classes are not compared
                assertThat(actual.get(rel)).as(rel + " ends every line with CRLF").doesNotContainPattern("[^\r]\n");
            }
        }
        Map<String, String> lf = new TreeMap<>();
        actual.forEach((k, v) -> lf.put(k, v.replace("\r\n", "\n")));
        assertSameAsMain(lf);
    }

    /**
     * #54: a file is read in its charset and written back in it. A Java file in ISO-8859-1 (an older service with
     * {@code options.encoding = "ISO-8859-1"}) is edited, and every byte outside the edits stays as it was (0xF5 is "õ"
     * in Latin-1 and "ő" in Latin-2: either way it survives); an application.yml with a UTF-8 BOM is edited and keeps
     * its one BOM. Every file must equal e2e/expected-encodings.
     */
    @Test
    void filesKeepTheirEncoding() throws IOException {
        String legacy = "src/main/java/com/example/e2e/legacy/PriceListImport.java";
        String comment = "        // Preisliste übernehmen: Größe, café, õ (ISO-8859-1)\n";
        sourceEncoding = "ISO-8859-1";
        Map<String, String> actual = migrate(tmp.resolve("app"), CLASSPATH, app -> {
            Path source = app.resolve(legacy);
            Files.createDirectories(source.getParent());
            Files.write(source, ("""
                    package com.example.e2e.legacy;

                    import org.slf4j.Logger;
                    import org.slf4j.LoggerFactory;
                    import org.springframework.stereotype.Component;

                    /** Imports price lists (Übersicht). */
                    @Component
                    public class PriceListImport {
                        private static final Logger log = LoggerFactory.getLogger(PriceListImport.class);

                        public void load(String listId) {
                    """ + comment + """
                            log.info("Liste importée: " + listId);
                        }
                    }
                    """).getBytes(StandardCharsets.ISO_8859_1));
            Path yml = app.resolve("src/main/resources/application.yml");
            Files.writeString(yml, "﻿" + Files.readString(yml));
        });
        byte[] bytes = Files.readAllBytes(tmp.resolve("app").resolve(legacy));
        assertThat(utf8(bytes)).as("still ISO-8859-1").isNull();
        assertThat(new String(bytes, StandardCharsets.ISO_8859_1)).as("the comment byte for byte, the edit in ISO-8859-1")
                .contains("/** Imports price lists (Übersicht). */\n").contains(comment)
                .contains("Liste importée").doesNotContain("\" + listId");
        String yml = utf8(Files.readAllBytes(tmp.resolve("app/src/main/resources/application.yml")));
        assertThat(yml).as("edited, with its one BOM at the start")
                .startsWith("﻿spring:").containsOnlyOnce("﻿").contains("observation-enabled: true");
        golden(EXPECTED.resolveSibling("expected-encodings"), actual);
    }
}

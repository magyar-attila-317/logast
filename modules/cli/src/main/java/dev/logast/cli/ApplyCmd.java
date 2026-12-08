package dev.logast.cli;

import static dev.logast.cli.Main.*;
import dev.logast.Logast;
import dev.logast.apply.Applier;
import dev.logast.apply.Fill;
import dev.logast.apply.FillValidator;
import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Ansi;
import dev.logast.orders.OrderJson;
import dev.logast.orders.ScanResult;
import dev.logast.policy.Policy;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

// scope INHERIT: every subcommand gets -h/--help and -V/--version too (#94); its own description is kept

@Command(name = "apply", description = "Change the code (--dry-run previews). Sets itself up on a service without logast.yaml "
        + "or classpath. Rescans between rounds; ids are stable.")
class ApplyCmd extends Common implements Callable<Integer> {
    @Option(names = "--fills", description = "Message texts (default: .logast/decisions/messages.yaml, kept up to date by `logast scan`)")
    Path fills;
    @Option(names = "--auto", description = "Apply every order that needs no text (including ones that appear after earlier "
            + "fixes). The default; with --only, add it to apply the rest too")
    boolean auto;
    @Option(names = "--only", split = ",", description = "Restrict to these order ids")
    Set<String> only = new LinkedHashSet<>();
    @Option(names = "--until", completionCandidates = StepNames.class, description = "Stop after this pipeline step: setup, structure, lines, mdc, messages, exceptions, levels, reports (default: all)")
    String until;
    @Option(names = "--skip", split = ",", completionCandidates = StepNames.class, description = "Leave these pipeline steps out (e.g. lines,levels): their findings stay open, the other steps apply")
    List<String> skip = new ArrayList<>();
    @Option(names = "--path", description = "Apply only to files matching this glob (repeatable), e.g. 'src/main/java/com/example/orders/**': a big service in batches; setup changes always apply")
    List<String> paths = new ArrayList<>();
    @Option(names = "--write", description = "Write changes (the default; kept for scripts)")
    boolean write;
    @Option(names = "--dry-run", description = "Print the diff only, change no file")
    boolean dryRun;
    @Option(names = "--safe", description = "Hold back the source files whose changes go beyond logging (scopes, moved "
            + "evaluations, deleted statements) in classes no test mentions; the rest applies (#316)")
    boolean safe;
    @Option(names = "--redo", description = "Apply again the fixes an earlier apply made that someone changed back by hand "
            + "(by default they are left as changed, #317)")
    boolean redo;
    @Option(names = "--force", description = "Write even though the git working tree has uncommitted changes")
    boolean force;
    @Option(names = "--commit-per-step", description = "Commit each pipeline step on its own (setup, structure, lines, …, "
            + "then what later passes add): each commit compiles, so a step is dropped with one git revert (#288). "
            + "Needs a git working tree without uncommitted changes")
    boolean commitPerStep;
    @Option(names = "--no-format", description = "Do not run the build's formatter (spring-javaformat's format, Spotless's "
            + "spotlessApply) on the result (#237)")
    boolean noFormat;
    /** #288: set on the runs --commit-per-step starts itself, one per step. */
    @Option(names = "--step-run", hidden = true)
    boolean stepRun;
    @Option(names = "--format", defaultValue = "text", description = "text | json")
    String format;
    @Option(names = "--without-classpath", description = "Apply even though the Gradle build has no classpath file "
            + "(.logast/classpath*.txt): types stay unresolved and the compile gate may reject correct fixes")
    boolean withoutClasspath;
    /** #117: set on the round apply runs itself after refreshing the classpath (once). */
    @Option(names = "--refreshed", hidden = true)
    boolean refreshed;
    @Option(names = "--verbose", description = "Also list the applied order ids and the changed files "
            + "(.logast/reports/last-apply.txt always has them)")
    boolean verbose;
    @CommandLine.Spec
    CommandLine.Model.CommandSpec spec;

    /**
     * #127: the one line when the support classes are copied in only because the build cannot resolve the jar;
     * #126: in the "Set up" header.
     */
    private void supportHint(List<String> header) {
        String hint = format.equals("json") ? null : dev.logast.policy.SupportResolvable.hint(root(), policyFile);
        if (hint != null) {
            header.add(hint);
        }
    }

    /**
     * #126: what the run before a classpath refresh did, handed to the run it starts with --refreshed (in the same
     * JVM), so the one summary at the end counts both runs.
     */
    record Carried(List<String> applied, List<String> files, Map<String, String> rejected, List<String> violations,
                   List<String> header, long t0) {
    }

    static Carried carried;

    @Override
    public Integer call() throws IOException {
        if (commitPerStep && !stepRun && !refreshed) {
            return commitPerStep();
        }
        Carried earlier = refreshed ? carried : null;
        carried = null;
        // #126: what this run set up, said once at the top of the summary (of both runs, after a refresh)
        List<String> header = new ArrayList<>(earlier == null ? List.of() : earlier.header());
        // #122: one command on a service with nothing set up; writing is the default, git is the safety net
        write = !dryRun;
        auto = auto || only.isEmpty();   // --only alone is a selection; texts in messages.yaml come with --auto
        Integer stop = setUp(header);
        if (stop != null) {
            return stop;
        }
        if (write && !refreshed && !stepRun) {
            // #321: the schemas this logast reads its files with, and logast.yaml naming its own, so an IDE checks it
            dev.logast.Schemas.writeAll(root().resolve(dev.logast.Schemas.DIR));
            // only the service's own logast.yaml: a --policy file elsewhere (a shared layer) is not ours to edit
            Path own = dev.logast.policy.PolicyLoader.defaultFile(root());
            if (policyFile == null && Files.isRegularFile(own)) {
                String text = Files.readString(own);
                String stamped = dev.logast.Schemas.stamp(own, text);
                if (!stamped.equals(text)) {
                    Files.writeString(own, stamped);
                }
            }
        }
        Map<String, Fill> fillMap = dev.logast.apply.FillsFile.forApply(root(), fills);
        String olderJdk = dev.logast.JavaTarget.warning(root());   // #5
        if (olderJdk != null) {
            Out.warn(olderJdk);
        }
        if (!fillMap.isEmpty() && earlier == null && !format.equals("json")) {
            Out.progress("using " + fillMap.size() + " message text(s) from " + (fills != null ? fills : dev.logast.apply.FillsFile.PATH));
        }
        if (!write && !format.equals("json")) {
            Out.progress("DRY RUN: previewing only, no files are changed (run without --dry-run to apply)");
        }
        long t0 = earlier != null ? earlier.t0() : System.nanoTime();
        Policy policy = policy();
        List<Path> cp = classpath();
        Path project = root();   // relative extends: resolve from the project, not from apply's scratch copy (#113)
        dev.logast.RoundScanner scanner = new dev.logast.RoundScanner(cp, root -> {
            Policy p = dev.logast.policy.PolicyLoader.load(root, null, List.of(), project);
            return packs.isEmpty() ? p : p.withPacks(packs);
        });
        // #281: the inventory sees the code before this run's changes on the first scan (a person's edits since)
        if (write) {
            scanner.onFirst = a -> {
                try {
                    inventory = dev.logast.LogInventory.load(root());
                    inventory.observe(a, dev.logast.LogInventory.PERSON);
                } catch (RuntimeException e) {
                    inventory = null;   // only a record
                }
            };
        }
        RuleCatalog.Step untilStep = until == null ? null : RuleCatalog.Step.valueOf(until.toUpperCase(java.util.Locale.ROOT));
        Set<RuleCatalog.Step> skipSteps = EnumSet.noneOf(RuleCatalog.Step.class);
        for (String s : skip) {
            try {
                skipSteps.add(RuleCatalog.Step.valueOf(s.strip().toUpperCase(java.util.Locale.ROOT)));
            } catch (IllegalArgumentException e) {
                System.err.println("--skip: no step '" + s + "' (steps: " + java.util.Arrays.stream(RuleCatalog.Step.values())
                        .map(x -> x.name().toLowerCase(java.util.Locale.ROOT)).collect(java.util.stream.Collectors.joining(", ")) + ")");
                return 2;
            }
        }
        Applier applier = new Applier(scanner, new FillValidator(policy)).until(untilStep).skip(skipSteps).paths(paths).compileWith(cp)
                .declined(redo ? Set.of() : ordersAppliedEarlier(root()), changedSinceApplied(root())).safe(safe)
                .onInvariants((work, files) -> scanner.lastAnalysis == null ? List.of() : dev.logast.Invariants.check(scanner.lastAnalysis, files,
                        (untilStep == null || untilStep.compareTo(RuleCatalog.Step.MESSAGES) >= 0) && !skipSteps.contains(RuleCatalog.Step.MESSAGES)))
                .onFinish(work -> {
                    // #125: the reports from the last scan, while the scratch copy it analysed is still there
                    if (write && scanner.lastAnalysis != null) {
                        try {
                            Reports.write(project, traffic == null ? scanner.lastAnalysis
                                    : scanner.lastAnalysis.withTraffic(dev.logast.Traffic.load(project, traffic)), scanner.lastLifecycle);
                        } catch (IOException e) {
                            throw new java.io.UncheckedIOException(e);
                        }
                    }
                });
        Applier.Result r;
        // #126: one live line on a terminal ("migrating… step 3/8: log lines"); elsewhere no per-round lines
        try (Out.Progress p = new Out.Progress("~migrating…")) {
            // #293: off a terminal (an agent, CI, a log file) each step gets one line, so a long run is not silent
            boolean stepLines = !Out.terminal();
            applier.onProgress(s -> {
                String line = ApplySummary.progress(s);
                p.update(stepLines && line.startsWith("migrating… step ") ? line : "~" + line);
            });
            r = applier.apply(root(), new Applier.Selection(auto, only, fillMap, fills == null), write);
        } catch (IllegalStateException busy) {
            System.err.println("apply: " + busy.getMessage());   // #293: another run on this project
            return 2;
        }
        // #126: both runs of a classpath refresh are one apply
        List<String> applied = new ArrayList<>(earlier == null ? List.of() : earlier.applied());
        applied.addAll(r.applied());
        Set<String> changedSet = new LinkedHashSet<>(earlier == null ? List.of() : earlier.files());
        changedSet.addAll(r.changedFiles());
        List<String> changed = new ArrayList<>(changedSet);
        Map<String, String> rejected = new LinkedHashMap<>(earlier == null ? Map.of() : earlier.rejected());
        rejected.putAll(r.rejected());
        List<String> violations = new ArrayList<>(earlier == null ? List.of() : earlier.violations());
        violations.addAll(r.violations());
        if (write) {   // #124: a fleet member reports what the code is now (a dry run changed nothing)
            FleetScans.snapshot(root(), r.after(), scanner.lastAnalysis, policy);
        }
        dev.logast.apply.FillsFile.Update fu = null;
        dev.logast.apply.FillsFile.Update mu = null;
        if (fills == null) {
            // the automatic file follows the code: created if missing, finished entries out, new ones in;
            // their state is part of the "waiting on you" block (#101)
            // a dry run writes nothing, .logast/decisions included; a --pack run leaves other packs' entries (#275)
            fu = dev.logast.apply.FillsFile.update(root(), (write ? r.after() : r.before()).orders(), ranRule(), write,
                    policy.logging().wordingQueue());
            mu = dev.logast.apply.MetricsFile.update(root(), (write ? r.after() : r.before()).orders(), ranRule(), write);
        }
        if (write && !noFormat && !r.changedFiles().isEmpty()) {
            // #237: the build checks its format: logast's own layout would fail it; before the applied state is recorded
            BuildFormatter formatter = BuildFormatter.of(root());
            if (formatter != null) {
                String failed = formatter.run(root());
                if (failed == null) {
                    header.add("formatted with the build's " + formatter.plugin() + " (" + formatter.task() + ")");
                } else {
                    Out.warn("format: " + failed + "; run it before the build's format check");
                }
            }
        }
        Written written = writeReports(r, applied, changed, scanner, policy, fu, mu);
        Outcome outcome = new Outcome(r, applied, changed, rejected, violations, header, t0);
        if (format.equals("json")) {
            System.out.println(OrderJson.MAPPER.writeValueAsString(r));
            return r.rejected().isEmpty() ? 0 : 1;
        }
        List<dev.logast.Todo.Item> also = new ArrayList<>();
        Integer again = afterBuildChange(outcome, also);
        if (again != null) {
            return again;
        }
        return summary(outcome, scanner, policy, written, also);
    }

    /**
     * #122: one command on a service with nothing set up: the dirty-tree guard, the first logast.yaml (#124), the
     * classpath (#119); an exit code when the run stops here, else null.
     */
    private Integer setUp(List<String> header) throws IOException {
        if (write && !force && !refreshed) {   // the internal re-run (#117) follows this run's own changes
            List<String> dirty = uncommitted(root());
            if (dirty != null && !dirty.isEmpty()) {
                Out.warn("logast apply: the git working tree has uncommitted changes (" + String.join(", ", dirty.stream().limit(5).toList())
                        + (dirty.size() > 5 ? ", …" : "") + "). Commit or stash them first, so `git diff` shows only what logast "
                        + "changes. Nothing applied; --force writes anyway, --dry-run previews.");
                return 2;
            }
        }
        // #124: a logast.yaml with only `fleet:` / `extends:` (after `logast fleet join`) is not set up yet either
        if (policyFile == null && dev.logast.ServiceSetup.needsSetup(root())) {
            if (write) {
                dev.logast.ServiceSetup.Bootstrap set = dev.logast.ServiceSetup.bootstrap(root(), dev.logast.ServiceSetup.Choices.defaults(), false);
                header.add("logast.yaml written (" + set.summary() + "; edit it and apply again to change them)");
            } else {
                Out.progress("no logast.yaml yet: previewing with the built-in defaults (apply without --dry-run writes one)");
            }
        }
        // #119: a Gradle build without a classpath file would resolve no library type, and the compile gate would
        // reject correct fixes with errors that look like a bug: fetch it now (#122), stop only when Gradle fails
        boolean gradleBuild = Files.exists(root().resolve("build.gradle")) || Files.exists(root().resolve("build.gradle.kts"));
        // #249: a build file changed since the classpath was read (an apply reverted with git): read it again, or the
        // classpath still has the dependencies the reverted apply added, and apply would not add them again
        String stale = gradleBuild && classpathFile == null && !withoutClasspath && !refreshed ? Logast.classpathStale(root()) : null;
        if (gradleBuild && classpathFile == null && !withoutClasspath && (stale != null || Logast.classpath(root(), null).isEmpty())) {
            ClasspathCmd.Result cpr = ClasspathCmd.run(root(), stale != null ? "~" + stale + " changed since the classpath was read: reading it again"
                    : "~reading the classpath with Gradle (nothing is compiled)");
            if (cpr.exitCode() != 0) {
                Out.warn("no classpath (.logast/classpath*.txt): Gradle failed (exit " + cpr.exitCode() + "), its output is above "
                        + "(often a JDK the build's toolchain asks for is not installed). Nothing applied; fix the build and run "
                        + "again, or --without-classpath applies anyway, with library types unresolved.");
                return 2;
            }
            header.add((stale != null ? "classpath read again with Gradle, " + stale + " changed since it was read (" : "classpath read with Gradle (")
                    + cpr.entries() + (cpr.entries() == 1 ? " entry)" : " entries)"));
            supportHint(header);
        }
        return null;
    }

    /**
     * One apply's result, merged with the run before a classpath refresh (#126: both are one apply): what was applied,
     * changed, rejected and broke an invariant, what the setup did (the header), and when it started.
     */
    private record Outcome(Applier.Result r, List<String> applied, List<String> changed, Map<String, String> rejected,
                           List<String> violations, List<String> header, long t0) {
    }

    /**
     * What an apply wrote besides the code: the log-call ledger (#72), the per-step diffs, and the state of
     * messages.yaml and metrics.yaml (#101; null when --fills names another file).
     */
    private record Written(List<dev.logast.LogLedger.Entry> ledger, List<String> stepFiles, dev.logast.apply.FillsFile.Update fu,
                           dev.logast.apply.FillsFile.Update mu) {
    }

    /** The last-apply record (#101), the applied hashes (#131), the ledger, the round trace and one diff per step. */
    /** #281: the log inventory, from the first scan of a writing apply. */
    private dev.logast.LogInventory inventory;

    private Written writeReports(Applier.Result r, List<String> applied, List<String> changed, dev.logast.RoundScanner scanner,
                                 Policy policy, dev.logast.apply.FillsFile.Update fu, dev.logast.apply.FillsFile.Update mu)
            throws IOException {
        // what the last apply that changed files did: a later scan starts with its first line ("Applied earlier",
        // #101); the ids and files follow (#126: the summary lists them only with --verbose)
        if (write && !applied.isEmpty() && !changed.isEmpty()) {
            Files.createDirectories(root().resolve(LAST_APPLY).getParent());
            Files.writeString(root().resolve(LAST_APPLY), dev.logast.Todo.plural(applied.size(), "change") + " in "
                    + dev.logast.Todo.plural(changed.size(), "file") + "\n"
                    + "applied (" + applied.size() + "): " + String.join(" ", applied) + "\n"
                    + "files (" + changed.size() + "): " + String.join(", ", changed) + "\n");
        }
        if (write && !changed.isEmpty()) {   // #131: both runs of a refresh; this one hashes what they wrote last
            recordApplied(root(), changed);
        }
        if (write && !applied.isEmpty()) {   // #317: what later runs leave alone once someone changes it back
            recordAppliedOrders(root(), applied);
        }
        // #281: every log call with an id that lasts across runs: what a person changed since, then what this run did
        if (write && inventory != null && scanner.lastAnalysis != null) {
            try {
                inventory.observe(scanner.lastAnalysis, dev.logast.LogInventory.LOGAST);
                inventory.save(root());
                inventory.saveWordingTodo(root());   // #292: the lines still in logast's words, out of the source
            } catch (IOException | RuntimeException e) {
                Out.warn("inventory: " + e.getMessage());   // only a record: the apply stands
            }
        }
        // every log call of the result, with the ones this run fixed (#72); the logging pack's report, as in scan
        List<dev.logast.LogLedger.Entry> ledger = null;
        if (write && scanner.lastAnalysis != null && policy.packSelected("logging")) {
            ledger = scanner.lastAnalysis.ledger.write(root(), scanner.lastAnalysis, r.after().orders(), r.fixed());
        }
        // what each round applied and what its rescan brought up: where extra rounds come from
        if (!r.trace().isEmpty()) {
            Files.createDirectories(root().resolve(dev.logast.LogastDir.REPORTS));
            Files.write(root().resolve(dev.logast.LogastDir.APPLY_TRACE), r.trace());
        }
        // one diff per pipeline step, applicable in order: review or drop a whole kind of change at once
        Path stepsDir = root().resolve(dev.logast.LogastDir.STEPS);
        if (Files.exists(stepsDir) && !r.stepDiffs().isEmpty()) {   // a run that changes nothing keeps the last ones
            try (var old = Files.list(stepsDir)) {
                for (Path p : old.toList()) {
                    Files.delete(p);
                }
            }
        }
        List<String> stepFiles = new ArrayList<>();
        if (!r.stepDiffs().isEmpty()) {
            Files.createDirectories(stepsDir);
            int i = 0;
            for (var e : r.stepDiffs().entrySet()) {
                String file = String.format("%02d-%s.diff", ++i, e.getKey());
                Files.writeString(stepsDir.resolve(file), e.getValue());
                stepFiles.add(file);
            }
        }
        return new Written(ledger, stepFiles, fu, mu);
    }

    /**
     * Dependencies changed (a build file, or a script it applies, #80): the classpath is refreshed and (#117) one more
     * run with it settles the setup decisions that depend on the new types; its exit code, else null.
     */
    private Integer afterBuildChange(Outcome o, List<dev.logast.Todo.Item> also) throws IOException {
        Applier.Result r = o.r();
        List<String> applied = o.applied();
        List<String> changed = o.changed();
        Map<String, String> rejected = o.rejected();
        List<String> violations = o.violations();
        List<String> header = o.header();
        long t0 = o.t0();
        boolean buildChanged = write && r.changedFiles().stream().anyMatch(fn -> fn.endsWith(".gradle") || fn.endsWith(".gradle.kts"));
        if (buildChanged && classpathFile != null) {
            // #122: the caller owns the classpath (the Gradle plugin's logastApply runs inside a build): no nested
            // Gradle run here; the caller's next apply resolves the new dependencies
            also.add(new dev.logast.Todo.Item("apply again (./gradlew logastApply)",
                    "dependencies changed; the classpath came from --classpath-file, so the new types are resolved on the next apply"));
        } else if (buildChanged) {
            // a build file, or a script it applies (gradle/dependencies.gradle, #80)
            // dependencies changed: refresh the classpath right away, so the next scan sees the new types
            ClasspathCmd.Result cpr = ClasspathCmd.run(root(), "~dependencies changed: refreshing the classpath with Gradle");
            if (cpr.exitCode() == 0) {
                if (!refreshed) {
                    // #117: the new dependencies bring types (OpenTelemetry, Micrometer, …) that setup decisions depend
                    // on; another round with the refreshed classpath settles them now, not on the next apply. #126: it
                    // gets what this run did, and its summary is the one summary of both
                    header.add("classpath refreshed for the new dependencies (" + cpr.entries()
                            + " entries), one more round with the refreshed classpath");
                    List<String> again = new ArrayList<>(spec.commandLine().getParseResult().originalArgs());   // "apply", …
                    again.add("--refreshed");
                    carried = new Carried(applied, changed, rejected, violations, header, t0);
                    int rc = new CommandLine(new Main()).execute(again.toArray(String[]::new));
                    return r.rejected().isEmpty() ? rc : 1;
                }
            } else {
                also.add(new dev.logast.Todo.Item("logast classpath .", "dependencies changed and Gradle failed (exit " + cpr.exitCode()
                        + "): fix the build, then refresh the classpath"));
            }
        }
        return null;
    }

    /**
     * #288: one apply per pipeline step ({@code --until <step>}, so each result is checked and compiles on its own),
     * each committed when it changed something; then one apply without --until for what later passes add. A run that
     * fails (exit 2) stops the series; rejections (exit 1) are committed like the rest and make the exit code 1.
     */
    private int commitPerStep() throws IOException {
        if (dryRun) {
            System.err.println("apply: --commit-per-step writes commits; it does not go with --dry-run");
            return 2;
        }
        List<String> dirty = uncommitted(root());
        if (dirty == null) {
            System.err.println("apply: --commit-per-step needs a git working tree (" + root() + " is not in one)");
            return 2;
        }
        if (!dirty.isEmpty() || !gitOut("status", "--porcelain").isBlank()) {
            System.err.println("apply: --commit-per-step needs a working tree without uncommitted changes: commit or stash them first");
            return 2;
        }
        List<String> base = new ArrayList<>();
        List<String> original = spec.commandLine().getParseResult().originalArgs();
        for (int i = 0; i < original.size(); i++) {
            String arg = original.get(i);
            if (arg.equals("--commit-per-step") || arg.startsWith("--until=")) {
                continue;
            }
            if (arg.equals("--until")) {
                i++;
                continue;
            }
            base.add(arg);
        }
        base.add("--step-run");
        RuleCatalog.Step last = until == null ? null : RuleCatalog.Step.valueOf(until.toUpperCase(java.util.Locale.ROOT));
        Set<String> skipped = new HashSet<>();
        skip.forEach(x -> skipped.add(x.strip().toLowerCase(java.util.Locale.ROOT)));
        List<String> runs = new ArrayList<>();
        for (RuleCatalog.Step step : RuleCatalog.Step.values()) {
            if (last != null && step.ordinal() > last.ordinal()) {
                break;
            }
            String name = step.name().toLowerCase(java.util.Locale.ROOT);
            if (!skipped.contains(name)) {
                runs.add(name);
            }
        }
        if (last == null) {
            runs.add(null);   // what later passes add: the full apply, on the steps' result
        }
        int rc = 0;
        List<String[]> made = new ArrayList<>();
        for (String step : runs) {
            List<String> args = new ArrayList<>(base);
            if (step != null) {
                args.add("--until");
                args.add(step);
            }
            System.out.println(Ansi.bold("== " + (step == null ? "later passes" : "step " + step)));
            int code = new CommandLine(new Main()).execute(args.toArray(String[]::new));
            if (code == 2) {
                System.err.println("apply: the " + (step == null ? "last" : step) + " run failed; the commits so far stay");
                return 2;
            }
            rc = Math.max(rc, code);
            if (gitOut("status", "--porcelain").isBlank()) {
                continue;
            }
            git("add", "-A", "--", ".");
            if (gitOut("diff", "--cached", "--name-only", "--", ".", ":(exclude).logast").isBlank() && !made.isEmpty()) {
                // only logast's own reports changed (nothing to apply): they belong to the last step's commit
                git("commit", "--quiet", "--no-verify", "--amend", "--no-edit");
                made.getLast()[0] = gitOut("rev-parse", "--short", "HEAD").strip();
                continue;
            }
            String subject = "logast apply: " + (step == null ? "later passes" : step + " step");
            git("commit", "--quiet", "--no-verify", "-m", subject, "-m",
                    "`logast apply" + (step == null ? "" : " --until " + step) + "`. "
                            + "Each step is a commit of its own and compiles: revert one to drop it (#288).");
            made.add(new String[]{gitOut("rev-parse", "--short", "HEAD").strip(), subject});
        }
        System.out.println();
        System.out.println(Ansi.bold(made.size() + (made.size() == 1 ? " commit" : " commits")) + (made.isEmpty() ? ": nothing to change" : ":"));
        made.forEach(c -> System.out.println("  " + c[0] + "  " + c[1]));
        return rc;
    }

    private String gitOut(String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(root().toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        try {
            p.waitFor();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
        return out;
    }

    private void git(String... args) throws IOException {
        List<String> cmd = new ArrayList<>(List.of("git"));
        cmd.addAll(List.of(args));
        Process p = new ProcessBuilder(cmd).directory(root().toFile()).redirectErrorStream(true).start();
        String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        try {
            if (p.waitFor() != 0) {
                throw new IOException(String.join(" ", cmd) + " failed: " + out.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    /** The run's summary: what was set up, the change counts, rejections and checks, then what is left (#126). */
    private int summary(Outcome o, dev.logast.RoundScanner scanner, Policy policy, Written written, List<dev.logast.Todo.Item> also) {
        Applier.Result r = o.r();
        List<String> applied = o.applied();
        List<String> changed = o.changed();
        Map<String, String> rejected = o.rejected();
        List<String> violations = o.violations();
        List<String> header = o.header();
        long t0 = o.t0();
        List<String> stepFiles = written.stepFiles();
        List<dev.logast.LogLedger.Entry> ledger = written.ledger();
        dev.logast.apply.FillsFile.Update fu = written.fu();
        dev.logast.apply.FillsFile.Update mu = written.mu();
        if (!header.isEmpty()) {
            System.out.println(Ansi.bold("Set up: ") + String.join("; ", header));
            System.out.println();
        }
        if (!write && !r.diff().isEmpty()) {
            System.out.print(colorDiff(r.diff()));
            System.out.println();
        }
        String counts = dev.logast.Todo.plural(applied.size(), "change") + " in " + dev.logast.Todo.plural(changed.size(), "file");
        if (write && !changed.isEmpty()) {
            System.out.println(Ansi.ok() + " " + Ansi.bold(counts) + Ansi.dim(" (" + Out.seconds(t0) + ")"));
            String support = scanner.lastAnalysis == null || !policy.support().vendor() ? null : scanner.lastAnalysis.supportPackage;
            ApplySummary.kinds(applied, changed, support).forEach(l -> System.out.println("  " + l));
            System.out.println("  review: " + Ansi.cyan("git diff") + Ansi.dim("   (one diff per kind: .logast/reports/steps/)"));
        } else if (write) {
            System.out.println(Ansi.ok() + " nothing to change: the code has everything logast applies itself"
                    + Ansi.dim(" (" + Out.seconds(t0) + ")"));
        } else {
            System.out.println(Ansi.bold("would apply " + counts) + Ansi.dim(" (" + Out.seconds(t0) + ")"));
            ApplySummary.kinds(applied, changed, null).forEach(l -> System.out.println("  " + l));
        }
        if (verbose) {
            System.out.println(Ansi.dim((write ? "applied (" : "would apply (") + applied.size() + "): " + String.join(" ", applied)));
            System.out.println(Ansi.dim("files (" + changed.size() + "): " + String.join(", ", changed) + "  ·  " + r.rounds() + " rounds"));
            if (!r.resolvedIndirectly().isEmpty()) {
                System.out.println(Ansi.dim("resolved by other changes: " + String.join(" ", r.resolvedIndirectly())));
            }
            if (!stepFiles.isEmpty()) {
                System.out.println(Ansi.dim("per step (apply in order, drop what you don't want): .logast/reports/steps/ "
                        + String.join(" ", stepFiles)));
            }
        }
        rejected.forEach((id, why) -> System.out.println(Ansi.red("REJECTED " + id) + ": " + why));
        if (r.before() != null && r.before().stats() != null && r.before().stats().logCallsByName() > 0) {
            System.out.println(Ansi.warn(loggersByNameLine(r.before().stats().logCallsByName())));
        }
        if (!violations.isEmpty()) {
            System.out.println(Ansi.warn("CHECK FAILED (" + violations.size() + "): the result breaks a rule every migrated file must follow"));
            violations.forEach(v -> System.out.println("  " + v));
        }
        // #317: fixes an earlier apply made that are back as open orders: someone changed them back
        List<String> kept = r.keptByHand() == null ? List.of() : r.keptByHand();
        if (!kept.isEmpty()) {
            System.out.println("Left as you changed them (" + kept.size() + "): fixes an earlier apply made and someone changed "
                    + "back; --redo applies them again" + (verbose ? ": " + String.join(" ", kept) : ""));
        }
        // #273: counters added by default, to review: the list, not comments in the code
        List<String> review = r.metricReview() == null ? List.of() : r.metricReview();
        if (!review.isEmpty()) {
            System.out.println(review.size() + (review.size() == 1 ? " counter" : " counters") + " added by default (metrics.defaults): "
                    + "review them" + (write ? " in .logast/reports/metrics-review.txt" : ""));
            if (write) {
                try {
                    Path reports = root().resolve(".logast/reports");
                    Files.createDirectories(reports);
                    Files.writeString(reports.resolve("metrics-review.txt"), "# counters logast added by default: file:line  "
                            + "metric{outcome}, how sure the name is (#273); keep, rename or remove each\n" + String.join("\n", review) + "\n");
                } catch (java.io.IOException e) {
                    // only a report
                }
            }
        }
        // #315: tests that assert an id in a log message read it from MDC now
        if (r.linesLosingIds() > 0) {
            System.out.println(r.linesLosingIds() + (r.linesLosingIds() == 1 ? " log line no longer carries its id" : " log lines no longer carry their ids")
                    + " in the text (they are in MDC now): a test that asserts an id in a log message needs the MDC value instead");
        }
        List<String> held = r.heldBack() == null ? List.of() : r.heldBack();
        if (!held.isEmpty()) {
            System.out.println("Held back (--safe, " + held.size() + " file" + (held.size() == 1 ? "" : "s")
                    + "): changes beyond logging in classes no test mentions: " + String.join(", ", held));
        }
        // #316: the short list to read; the rest of the diff only changes logging
        List<String> behavioural = r.behavioural() == null ? List.of() : r.behavioural();
        if (behavioural.isEmpty() && write && !r.changedFiles().isEmpty()) {
            // #324 M5: this run changed only logging and metrics: an earlier run's list would be read as this one's
            try {
                Files.deleteIfExists(root().resolve(".logast/reports/behavioural.txt"));
            } catch (java.io.IOException e) {
                // only a report
            }
        }
        if (!behavioural.isEmpty()) {
            System.out.println("Changes beyond logging (" + behavioural.size() + "): code that can now run differently; the rest of the "
                    + "diff only changes log lines" + (write ? " (.logast/reports/behavioural.txt)" : ""));
            behavioural.stream().limit(10).forEach(b -> System.out.println("  " + b));
            if (behavioural.size() > 10) {
                System.out.println("  … and " + (behavioural.size() - 10) + " more");
            }
            if (write) {
                try {
                    Path reports = root().resolve(".logast/reports");
                    Files.createDirectories(reports);
                    Files.writeString(reports.resolve("behavioural.txt"), "# changes beyond logging: file:line method — what (#316)\n"
                            + String.join("\n", behavioural) + "\n");
                } catch (java.io.IOException e) {
                    // only a report
                }
            }
        }
        dev.logast.Todo.Item next = null;
        if (!write && !applied.isEmpty()) {
            next = new dev.logast.Todo.Item("logast apply ." + (fills != null ? " --fills " + fills : "")
                    + (only.isEmpty() ? "" : " --only " + String.join(",", only)),
                    "make these " + applied.size() + " changes");
        }
        if (!violations.isEmpty()) {
            also.add(new dev.logast.Todo.Item("read the CHECK FAILED lines above", violations.size() + " places break a migration invariant: "
                    + "a logast bug, please report the shape of the code"));
        }
        if (!rejected.isEmpty()) {
            also.add(new dev.logast.Todo.Item("read the REJECTED lines above", (rejected.size() == 1 ? "1 fix" : rejected.size() + " fixes")
                    + " could not be applied; each says why"));
        }
        // what is left: optional, in plain words (#126); the follow-up checks one line each
        dev.logast.orders.ScanResult left = write ? r.after() : r.before();
        dev.logast.Todo todo = dev.logast.Todo.of(root(), left, policy, scanner.lastAnalysis, applied, write, write);
        if (write && !changed.isEmpty()) {
            // #289: the tests that use what changed, and the changed classes no test checks the log lines of
            String support = scanner.lastAnalysis == null ? null : "/" + scanner.lastAnalysis.supportPackage.replace('.', '/') + "/";
            dev.logast.TouchedTests tt = dev.logast.TouchedTests.of(root(), changed, support);
            try {
                Path report = root().resolve(dev.logast.TouchedTests.REPORT);
                Files.createDirectories(report.getParent());
                Files.writeString(report, tt.report());
            } catch (IOException e) {
                Out.warn("tests: " + e.getMessage());
            }
            if (tt.count() > 0 || !tt.unchecked().isEmpty()) {
                String unchecked = tt.unchecked().isEmpty() ? "" : "; " + tt.unchecked().size()
                        + (tt.unchecked().size() == 1 ? " changed class has no test that checks its log lines"
                        : " changed classes have no test that checks their log lines");
                also.add(new dev.logast.Todo.Item(tt.count() > 0 ? "run the " + dev.logast.Todo.plural(tt.count(), "test") + " that use the changed classes"
                        : "no test uses the changed classes", dev.logast.TouchedTests.REPORT + unchecked));
            }
        }
        also.addAll(todo.also());
        printBlocks(todo.worthALook(new dev.logast.Todo.View(next, "logast scan .", fu, mu)),
                ledgerLines(ledger, List.of()), dev.logast.Todo.alsoShort(also));
        if (write) {
            Reports.printWritten();
        }
        return exitCode(rejected, violations);
    }

    /** #288: a run with REJECTED changes or CHECK FAILED results is not a success, whatever it applied. */
    static int exitCode(Map<String, String> rejected, List<String> violations) {
        return rejected.isEmpty() && violations.isEmpty() ? 0 : 1;
    }
}

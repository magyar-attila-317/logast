package dev.logast.cli;

import static dev.logast.cli.Main.*;
import dev.logast.Logast;
import dev.logast.policy.Policy;
import picocli.CommandLine.Command;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;

// scope INHERIT: every subcommand gets -h/--help and -V/--version too (#94); its own description is kept

@Command(name = "classpath", hidden = true, description = "Run Gradle once to write <root>/.logast/classpath-*.txt (needed for type resolution)")
class ClasspathCmd implements Callable<Integer> {
    @Parameters(index = "0", defaultValue = ".")
    Path root;

    /**
     * Result of one Gradle run: exit code, classpath entries, whether compiled classes were found, and what Gradle
     * printed (#126: shown only when it failed; the JVM warnings of a run that worked are noise).
     */
    record Result(int exitCode, int entries, boolean compiledClasses, String output) {
        Result(int exitCode, int entries, boolean compiledClasses) {
            this(exitCode, entries, compiledClasses, "");
        }

        String whatWentWrong() {
            return ClasspathCmd.whatWentWrong(output);
        }

        /** Gradle's own output, on stderr, when it failed; nothing when it worked. */
        Result printIfFailed() {
            if (exitCode != 0 && !output.isBlank() && Out.Progress.quiet) {   // #196: a fleet run: one line, not Gradle's dump
                Out.warn("Gradle could not read the classpath: " + whatWentWrong() + " (scanned from the source alone; "
                        + "`./gradlew` in the repo shows the whole error)");
                return this;
            }
            if (exitCode != 0 && !output.isBlank()) {
                System.err.println(output.stripTrailing());
                if (brokenJar(output)) {
                    Out.warn(BROKEN_JAR);
                }
            }
            return this;
        }
    }

    /** #196: Gradle's failure in a line: the line after "What went wrong:", else its last line. */
    static String whatWentWrong(String output) {
        List<String> lines = output.lines().map(String::strip).filter(l -> !l.isEmpty()).toList();
        for (int i = 0; i < lines.size() - 1; i++) {
            if (lines.get(i).startsWith("* What went wrong")) {
                String w = lines.get(i + 1);
                return w.length() > 200 ? w.substring(0, 199) + "…" : w;
            }
        }
        return lines.isEmpty() ? "" : lines.getLast();
    }

    /** The hint for a Gradle failure on an empty or broken jar in a local cache. */
    static final String BROKEN_JAR = "a jar Gradle uses is empty or broken (an interrupted download?): find ~/.m2/repository "
            + "~/.gradle/caches/modules-2 -name '*.jar' -size 0, delete what it lists, run again";

    /** Gradle failed reading a jar: an empty or truncated file in ~/.m2 or the Gradle cache. */
    static boolean brokenJar(String output) {
        return output.contains("zip file is empty") || output.contains("ZipException") || output.contains("error in opening zip file");
    }

    /** Runs Gradle with the classpath init script (compiles nothing); its output is captured, not printed. */
    static Result write(Path r) throws IOException, InterruptedException {
        return write(r, null);
    }

    /**
     * @param outDir #132: where the classpath files go instead of {@code <r>/.logast} (a fleet's added member: the
     *               fleet folder); Gradle's own project cache goes there too, so the repo stays as it was. Null: .logast
     */
    static Result write(Path r, Path outDir) throws IOException, InterruptedException {
        Path init = Files.createTempFile("logast-classpath", ".init.gradle");
        Files.writeString(init, initScript());
        Path wrapper = r.resolve(System.getProperty("os.name").toLowerCase().contains("win") ? "gradlew.bat" : "gradlew");
        String gradle = Files.exists(wrapper) ? wrapper.toString() : "gradle";
        List<String> command = new ArrayList<>(List.of(gradle, "-q", "--no-configuration-cache", "--init-script", init.toString()));
        if (outDir != null) {
            Files.createDirectories(outDir);
            command.addAll(List.of("--project-cache-dir", outDir.resolve("gradle-cache").toString(),
                    "-Plogast.outputDir=" + outDir.toAbsolutePath().normalize()));
        }
        command.add("logastClasspath");
        Process p = new ProcessBuilder(command)
                .directory(r.toFile()).redirectErrorStream(true).redirectInput(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        int rc = p.waitFor();
        Files.deleteIfExists(init);
        List<Path> cp = rc != 0 ? List.of() : outDir != null ? Logast.classpathIn(outDir) : Logast.classpath(r, null);
        return new Result(rc, cp.size(), dev.logast.parse.ProjectParser.hasCompiledClasses(cp), output);
    }

    /** {@link #write} under a progress line ({@code label}); Gradle's output printed only when it failed. */
    static Result run(Path r, String label) throws IOException {
        Result res;
        try (Out.Progress p = new Out.Progress(label)) {
            res = write(r);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            res = new Result(130, 0, false);
        }
        return res.printIfFailed();   // after the progress line is gone
    }

    /** The classpath init script; its support check (#127) looks for the logging-support of this logast's release. */
    static String initScript() throws IOException {
        try (InputStream in = Main.class.getResourceAsStream("/logast-classpath.init.gradle")) {
            return new String(Objects.requireNonNull(in).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
                    .replace("@LOGAST_SUPPORT_VERSION@", Policy.Support.releaseVersion());
        }
    }

    @Override
    public Integer call() throws IOException, InterruptedException {
        Path r = root.toAbsolutePath().normalize();
        long t0 = System.nanoTime();
        Out.progress("running Gradle to read the classpath (nothing is compiled)…");
        Result res = write(r).printIfFailed();
        if (res.exitCode() != 0) {
            Out.failed("classpath", "Gradle failed (exit " + res.exitCode() + ")");
            Out.warn("run `./gradlew --init-script <script> logastClasspath` without -q in " + r + " to see why. "
                    + "Scans without a classpath leave most calls unresolved.");
            return res.exitCode();
        }
        Out.step(".logast/classpath-*.txt", res.entries() + " entries in " + Out.seconds(t0));
        return 0;
    }
}

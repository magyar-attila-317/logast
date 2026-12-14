package dev.logast.export;

import dev.logast.Logast;
import dev.logast.facts.FactWriter;
import dev.logast.facts.Header;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * #182: a whole repo's facts, whatever its layout: every Gradle build (a {@code settings.gradle(.kts)}, or a
 * {@code build.gradle(.kts)} with sources outside any other build), every folder with a helmfile, the Terragrunt units
 * wherever they are, and the repo's workflows and Ansible inventory. One facts file per root; every fact's evidence
 * carries its root, so a source reads {@code repo/apps/orders/src/…:line}.
 */
public final class RepoExport {
    private static final Set<String> SKIP = Set.of(".git", "build", "target", "out", "bin", "node_modules", ".gradle", ".idea",
            ".terragrunt-cache", ".logast", "worktrees", "dist", ".cache", "kb");

    /** One root of a repo and what reads it; #350 {@code targets} what is declared or deployed in it (null: what is found). */
    public record Root(Path dir, String kind, List<Deploys.Target> targets) {
        public Root(Path dir, String kind) {
            this(dir, kind, null);
        }
    }

    /**
     * @param classpathFor a Java root → its classpath (a shared file, the one its last build left, or its own Gradle)
     * @param flyway       null: no migrations run; else as {@code export --flyway}
     */
    public record Options(Function<Path, List<Path>> classpathFor, Export.FlywayOptions flyway, List<String> envs,
                          List<String> helmRender, Function<Path, Export.Analysed> analysed, boolean codeLevel, Deploys deploys) {
        public Options {
            deploys = deploys == null ? Deploys.NONE : deploys;
        }

        public Options(Function<Path, List<Path>> classpathFor, Export.FlywayOptions flyway, List<String> envs, List<String> helmRender,
                       Function<Path, Export.Analysed> analysed, boolean codeLevel) {
            this(classpathFor, flyway, envs, helmRender, analysed, codeLevel, Deploys.NONE);
        }

        public Options(Function<Path, List<Path>> classpathFor, Export.FlywayOptions flyway, List<String> envs, List<String> helmRender) {
            this(classpathFor, flyway, envs, helmRender, root -> null);
        }

        public Options(Function<Path, List<Path>> classpathFor, Export.FlywayOptions flyway, List<String> envs, List<String> helmRender,
                       Function<Path, Export.Analysed> analysed) {
            this(classpathFor, flyway, envs, helmRender, analysed, false);
        }

        /** #255: the same, also with the code's structure */
        public Options withCodeLevel(boolean on) {
            return new Options(classpathFor, flyway, envs, helmRender, analysed, on, deploys);
        }

        /** #350: what repos.yaml declares the repo deploys, and the paths it ignores */
        public Options withDeploys(Deploys d) {
            return new Options(classpathFor, flyway, envs, helmRender, analysed, codeLevel, d);
        }
    }

    /** What an export wrote and what went wrong. */
    public record Result(List<Path> files, List<String> problems) {
    }

    private RepoExport() {
    }

    /** The roots of a repo, by what is in each folder (no configuration). */
    public static List<Root> roots(Path repo) {
        return roots(repo, Deploys.NONE, new ArrayList<>());
    }

    /**
     * #350: the roots, Helm and Terraform from evidence: what {@code deploys} declares of a family, else what the repo's
     * workflows deploy, else what is found (a {@code helmfile.yaml}, Terragrunt units), with other candidates in
     * {@code problems}: listed, not read.
     */
    public static List<Root> roots(Path repo, Deploys deploys, List<String> problems) {
        Path r = repo.toAbsolutePath().normalize();
        List<Path> dirs = new ArrayList<>();
        walk(r, dirs);
        List<Root> out = new ArrayList<>();
        List<Path> builds = new ArrayList<>();
        for (Path d : dirs) {   // Gradle builds: a settings file, else a build file with sources and no build above
            if (Files.isRegularFile(d.resolve("settings.gradle.kts")) || Files.isRegularFile(d.resolve("settings.gradle"))) {
                builds.add(d);
            }
        }
        for (Path d : dirs) {
            boolean build = Files.isRegularFile(d.resolve("build.gradle.kts")) || Files.isRegularFile(d.resolve("build.gradle"))
                    || Files.isRegularFile(d.resolve("pom.xml")) || Files.isDirectory(d.resolve("src/main/java"));   // sources alone too
            if (build && Files.isDirectory(d.resolve("src/main")) && builds.stream().noneMatch(b -> d.startsWith(b))) {
                builds.add(d);
            }
        }
        builds.stream().sorted().forEach(b -> out.add(new Root(b, "java")));
        List<Deploys.Target> helm = deploys.declares("helm") ? deploys.declared(r, "helm", problems) : deploys.deployed(r, "helm", problems);
        if (!helm.isEmpty()) {
            out.add(new Root(r, "helm", helm));
        } else if (!deploys.declares("helm")) {
            for (Path d : dirs) {
                Path hf = HelmExtractor.helmfile(d);
                if (hf != null && !deploys.ignored(Deploys.rel(r, hf)) && out.stream().noneMatch(x -> x.kind().equals("helm") && d.startsWith(x.dir()))) {
                    out.add(new Root(d, "helm"));
                }
            }
        }
        if (!deploys.declares("helm")) {   // a declaration says what to read; else the other helmfiles are listed, not read
            java.util.Set<String> read = new java.util.HashSet<>();
            helm.forEach(t -> read.add(t.path()));
            for (Path d : dirs) {   // #350: a name is no evidence; #400: also next to the helmfiles a workflow deploys
                try (Stream<Path> s = Files.list(d)) {
                    for (Path f : s.filter(Files::isRegularFile).sorted().toList()) {
                        String n = f.getFileName().toString();
                        String rel = Deploys.rel(r, f);
                        if (n.startsWith("helmfile") && n.matches(".*\\.ya?ml(\\.gotmpl)?") && !read.contains(rel)
                                && !(helm.isEmpty() && f.equals(HelmExtractor.helmfile(d))) && !deploys.ignored(rel)) {
                            problems.add(rel + ": helmfile not declared or deployed by a workflow: not read"
                                    + (helm.isEmpty() ? "" : " (the workflows deploy " + helm.stream().map(Deploys.Target::path).distinct().sorted()
                                    .collect(java.util.stream.Collectors.joining(", ")) + ")")
                                    + " (declare it under deploy: in repos.yaml, or ignore: it)");
                        }
                    }
                } catch (IOException e) {
                    // an unreadable folder: nothing in it
                }
            }
        }
        for (Path d : dirs) {   // #222: a Node.js package using TypeORM, not inside another one
            if (TypeOrmMigrations.applies(d) && out.stream().noneMatch(x -> x.kind().equals("node") && d.startsWith(x.dir()))) {
                out.add(new Root(d, "node"));
            }
        }
        List<Deploys.Target> tf = deploys.declares("terraform") ? deploys.declared(r, "terraform", problems)
                : deploys.deployed(r, "terraform", problems);
        if (!tf.isEmpty()) {
            out.add(new Root(r, "terraform", tf));
        } else if (!deploys.declares("terraform") && TerraformExtractor.applies(r)) {
            out.add(new Root(r, "terraform"));
        }
        // #392: Docker Compose files as deployments, one root for the repo
        if (dirs.stream().anyMatch(d -> ComposeExtractor.files(d).stream().anyMatch(f -> !deploys.ignored(Deploys.rel(r, f))))) {
            out.add(new Root(r, "compose"));
        }
        if (WorkflowExtractor.applies(r) || AnsibleRunners.applies(r)) {
            out.add(new Root(r, "workflows"));
        }
        return out;
    }

    private static void walk(Path dir, List<Path> out) {
        if (!out.isEmpty() && Files.isRegularFile(dir.resolve(".git"))) {
            return;   // a git worktree or submodule inside the repo: another checkout
        }
        out.add(dir);
        try (Stream<Path> s = Files.list(dir)) {
            for (Path c : s.filter(Files::isDirectory).sorted().toList()) {
                String n = c.getFileName().toString();
                if (!SKIP.contains(n) && !Files.isSymbolicLink(c)) {
                    walk(c, out);
                }
            }
        } catch (IOException e) {
            // an unreadable folder: nothing in it
        }
    }

    /** Exports every root of {@code repo} into {@code outDir} (one {@code <root>.jsonl} each; the folder's old files are replaced). */
    public static Result export(Path repo, String repoName, String version, Options opts, Path outDir) throws IOException {
        Path r = repo.toAbsolutePath().normalize();
        Files.createDirectories(outDir);
        try (Stream<Path> s = Files.list(outDir)) {   // what an earlier export wrote here, and only that
            for (Path old : s.filter(p -> p.getFileName().toString().endsWith(".jsonl")).toList()) {
                Files.delete(old);
            }
        }
        List<Path> files = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        boolean repoFactsDone = false;
        List<Root> roots = roots(r, opts.deploys(), problems);
        List<String> areas = new ArrayList<>(java.util.Collections.nCopies(problems.size(), "not read"));
        for (Root root : roots) {
            String rel = r.relativize(root.dir()).toString().replace('\\', '/');
            String prefix = rel.isEmpty() ? null : rel;
            String slug = (rel.isEmpty() ? "repo" : rel.replace('/', '_')) + (root.kind().equals("java") ? "" : "." + root.kind());
            Path file = outDir.resolve(slug + ".jsonl");
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                switch (root.kind()) {
                    case "java" -> {
                        boolean repoFacts = !repoFactsDone && root.dir().equals(r);
                        Export.Analysed done = opts.analysed().apply(root.dir());   // #184: the fleet scan's, when it made one
                        problems.addAll(prefixed(rel, Export.java(root.dir(), done != null ? done
                                        : Export.analyse(root.dir(), opts.classpathFor().apply(root.dir()), Logast.policy(root.dir(), null)),
                                repoName, version, opts.flyway(), w, prefix, repoFacts, opts.codeLevel())));
                        repoFactsDone |= repoFacts;
                    }
                    case "helm" -> problems.addAll(prefixed(rel, Export.helm(root.dir(), repoName, version, opts.envs(), opts.helmRender(),
                            null, w, prefix, false, root.targets())));
                    case "terraform" -> problems.addAll(Export.terraform(r, repoName, version, w, false, root.targets(), opts.deploys()::ignored));
                    case "compose" -> {
                        List<Path> dirs = new ArrayList<>();
                        walk(r, dirs);
                        try (FactWriter fw = new FactWriter(w, Header.of(ComposeExtractor.ID, version, repoName, dev.logast.Repos.commit(r)))) {
                            problems.addAll(ComposeExtractor.extract(r, dirs.stream()
                                    .filter(d -> ComposeExtractor.files(d).stream().anyMatch(f -> !opts.deploys().ignored(Deploys.rel(r, f)))).toList(), fw));
                        }
                    }
                    case "node" -> problems.addAll(prefixed(rel, Export.node(root.dir(), repoName, version, opts.flyway(), w, prefix)));
                    default -> {
                        if (!repoFactsDone) {
                            try (FactWriter fw = new FactWriter(w, Header.of(WorkflowExtractor.ID, version, repoName, dev.logast.Repos.commit(r)))) {
                                problems.addAll(Export.workflows(r, repoName, fw));
                            }
                            repoFactsDone = true;
                        }
                    }
                }
                files.add(file);
            } catch (IOException | RuntimeException e) {
                problems.add((rel.isEmpty() ? "." : rel) + " (" + root.kind() + "): " + e.getMessage());
            }
            while (areas.size() < problems.size()) {
                areas.add(root.kind());
            }
        }
        writeProblems(outDir, repoName, version, r, problems, areas);
        // a root that wrote only its header (workflows already written with the repo's Java root): no file
        for (Path f : List.copyOf(files)) {
            if (Files.readAllLines(f).size() <= 1) {
                Files.delete(f);
                files.remove(f);
            }
        }
        return new Result(files, problems);
    }

    /** The {@code kind} of the facts that say what an export could not read (#354). */
    public static final String PROBLEM_KIND = "export-problem";
    static final String PROBLEMS_FILE = "export-problems.jsonl";

    /**
     * #354: what the export could not read, as facts of the repo, so that an agent tells "failed to read" from "not
     * there": one {@code export-problem} node each (repo, area: helm, terraform, java, …, or "not read" for what was
     * only listed; text). No file when there is none.
     */
    private static void writeProblems(Path outDir, String repoName, String version, Path repo, List<String> problems, List<String> areas)
            throws IOException {
        if (problems.isEmpty()) {
            return;
        }
        try (FactWriter fw = new FactWriter(Files.newBufferedWriter(outDir.resolve(PROBLEMS_FILE), StandardCharsets.UTF_8),
                Header.of("export", version, repoName, dev.logast.Repos.commit(repo)))) {
            for (int i = 0; i < problems.size(); i++) {
                fw.node(dev.logast.facts.Node.of(PROBLEM_KIND, repoName + ":" + (i + 1),
                        java.util.Map.of("repo", repoName, "area", areas.get(i), "text", problems.get(i)),
                        dev.logast.facts.Evidence.at(problemFile(repo, problems.get(i)), null)));
            }
        }
    }

    /** The repo's file a problem names (an absolute path in it, or the path it starts with); "." when none. */
    static String problemFile(Path repo, String problem) {
        String abs = repo.toString() + "/";
        int at = problem.indexOf(abs);
        if (at >= 0) {
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("[^\\s:\"',)]+").matcher(problem.substring(at + abs.length()));
            if (m.lookingAt() && Files.exists(repo.resolve(m.group()))) {
                return m.group();
            }
        }
        int colon = problem.indexOf(':');
        String lead = colon > 0 ? problem.substring(0, colon).replaceFirst(" \\(.*\\)$", "") : "";
        return !lead.isEmpty() && !lead.contains(" ") && Files.exists(repo.resolve(lead)) ? lead : ".";
    }

    private static List<String> prefixed(String rel, List<String> problems) {
        return problems.stream().map(p -> (rel.isEmpty() ? "" : rel + ": ") + p).toList();
    }
}

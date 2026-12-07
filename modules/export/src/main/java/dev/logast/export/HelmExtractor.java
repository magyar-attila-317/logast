package dev.logast.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #160: a Helm repo's facts per environment. With the helmfile CLI: {@code helmfile -e <env> list} for every release
 * and {@code helmfile -e <env> template} for the ones whose chart is in the repo plus those asked for (third-party
 * charts that carry company resources); without it, manifests rendered elsewhere ({@code <dir>/<env>.yaml}). The
 * manifests become facts through {@link HelmManifests}.
 */
public final class HelmExtractor implements Extractor {
    public static final String ID = "helm";
    private static final List<String> HELMFILES = List.of("helmfile.yaml", "helmfile.yaml.gotmpl", "helmfile.yml");
    private static final Pattern ENVIRONMENTS = Pattern.compile("(?m)^environments:\\s*\\n((?:[ \\t]+.*\\n?|\\s*\\n)+)");
    private static final Pattern ENV_KEY = Pattern.compile("(?m)^  ([A-Za-z0-9][\\w.-]*):");
    private static final Pattern BASES = Pattern.compile("(?m)^bases:\\s*\\n((?:[ \\t]*-.*\\n?)+)");
    private static final Pattern FLOW_BASES = Pattern.compile("(?m)^bases:[ \\t]*\\[([^\\]]*)]");
    private static final Pattern BASE = Pattern.compile("(?m)^[ \\t]*-[ \\t]*['\"]?([^'\"#\\s]+)");

    private final List<String> envs;
    private final List<String> render;
    private final Path rendered;
    private final List<String> problems = new ArrayList<>();
    private final Map<String, String> namespaces = new LinkedHashMap<>();

    /**
     * @param envs     the environments (empty: the helmfile's {@code environments:})
     * @param render   third-party releases to render too (their charts carry topics, users, dashboards)
     * @param rendered a folder of {@code <env>.yaml} manifests rendered elsewhere, instead of the CLI; null to use it
     */
    public HelmExtractor(List<String> envs, List<String> render, Path rendered) {
        this(envs, render, rendered, "helmfile");
    }

    /** @param binary the helmfile to run (a test's stand-in) */
    HelmExtractor(List<String> envs, List<String> render, Path rendered, String binary) {
        this.envs = envs == null ? List.of() : envs;
        this.render = render == null ? List.of() : render;
        this.rendered = rendered;
        this.binary = binary;
    }

    private final String binary;

    private List<Deploys.Target> targets;
    private String helmBinary = "helm";

    /**
     * #350: read these (declared in repos.yaml, or what the repo's workflows deploy) instead of the folder's helmfile;
     * {@code helm} the helm to run for a standalone chart (a test's stand-in).
     */
    HelmExtractor withTargets(List<Deploys.Target> targets, String helm) {
        this.targets = targets;
        if (helm != null) {
            this.helmBinary = helm;
        }
        return this;
    }

    public HelmExtractor withTargets(List<Deploys.Target> targets) {
        return withTargets(targets, null);
    }

    @Override
    public String id() {
        return ID;
    }

    public List<String> problems() {
        return List.copyOf(problems);
    }

    /** The repo's helmfile, or null when it has none (then it is no Helm repo for this extractor). */
    public static Path helmfile(Path root) {
        return HELMFILES.stream().map(root::resolve).filter(Files::isRegularFile).findFirst().orElse(null);
    }

    /** The environments a helmfile declares (its top-level {@code environments:} keys). */
    static List<String> environments(String helmfile) {
        List<String> out = new ArrayList<>();
        Matcher m = ENVIRONMENTS.matcher(helmfile);
        if (m.find()) {
            Matcher k = ENV_KEY.matcher(m.group(1));
            while (k.find()) {
                out.add(k.group(1));
            }
        }
        return out;
    }

    /**
     * The environments a helmfile declares, its own and those of its {@code bases:} (local files, relative to it; a
     * templated or remote base is not followed): helmfile merges the bases in, so an environment declared in one is
     * the file's too, and {@code -e} must be passed for it.
     */
    static List<String> environments(Path helmfile) {
        List<String> out = new ArrayList<>();
        environments(helmfile, out, new java.util.HashSet<>(), 0);
        return out;
    }

    private static void environments(Path file, List<String> out, java.util.Set<Path> seen, int depth) {
        Path f = file.toAbsolutePath().normalize();
        if (depth > 8 || !seen.add(f) || !Files.isRegularFile(f)) {
            return;
        }
        String text = read(f);
        List<String> bases = new ArrayList<>();
        Matcher b = BASES.matcher(text);
        if (b.find()) {
            Matcher e = BASE.matcher(b.group(1));
            while (e.find()) {
                bases.add(e.group(1));
            }
        }
        Matcher fb = FLOW_BASES.matcher(text);
        if (fb.find()) {
            for (String one : fb.group(1).split(",")) {
                bases.add(one.strip().replaceAll("^['\"]|['\"]$", ""));
            }
        }
        for (String base : bases) {
            if (!base.isEmpty() && !base.contains("{{") && !base.contains("::") && !base.contains("://")) {
                environments(f.resolveSibling(base), out, seen, depth + 1);
            }
        }
        for (String env : environments(text)) {
            if (!out.contains(env)) {
                out.add(env);
            }
        }
    }

    @Override
    public void extract(Path root, FactSink out) {
        Map<String, Path> charts = charts(root);
        if (targets != null && rendered == null) {
            for (Deploys.Target t : targets) {
                target(root, t, charts, out);
            }
            return;
        }
        Path file = helmfile(root);
        List<String> environments = envs;
        if (environments.isEmpty() && rendered != null) {
            environments = renderedEnvs();
        }
        if (environments.isEmpty() && file != null) {
            environments = environments(file);
        }
        if (environments.isEmpty()) {
            environments = List.of("default");
        }
        for (String env : environments) {
            String manifests;
            if (rendered != null) {
                Path f = rendered.resolve(env + ".yaml");
                if (!Files.isRegularFile(f)) {
                    problems.add(env + ": no " + f);
                    continue;
                }
                manifests = read(f);
            } else {
                if (file == null) {
                    problems.add("no helmfile.yaml in " + root + " (or give --rendered)");
                    return;
                }
                manifests = helmfile(root, file, env, env, Map.of("source", "found"), out);
                if (manifests == null) {
                    continue;
                }
            }
            manifests(root, env, manifests, charts, out);
        }
    }

    private void manifests(Path root, String env, String manifests, Map<String, Path> charts, FactSink out) {
        try {
            HelmManifests hm = new HelmManifests(env, source -> sourceEvidence(root, charts, source), name -> valuesLine(root, name, rendered))
                    .withReleaseNamespaces(namespaces);
            hm.extract(manifests, out);
            hm.problems().forEach(p -> problems.add(env + ": " + p));   // #377: each document that could not be read
        } catch (IOException | RuntimeException e) {
            problems.add(env + ": the manifests could not be read: " + e.getMessage());
        }
    }

    /** #350: a declared or deployed helmfile (one environment, or each it declares) or standalone chart. */
    private void target(Path root, Deploys.Target t, Map<String, Path> charts, FactSink out) {
        Path at = root.resolve(t.path());
        if (t.tool().equals("helmfile")) {
            List<String> environments = t.env() != null ? java.util.Collections.singletonList(t.env()) : environments(at);
            if (environments.isEmpty()) {
                environments = java.util.Collections.singletonList(null);
            }
            for (String env : environments) {
                String helmfileEnv = t.env() != null ? t.helmfileEnv() : env;
                String label = env != null ? env : "default";
                String manifests = helmfile(root, at, helmfileEnv, label, t.origin(), out);
                if (manifests != null) {
                    manifests(root, label, manifests, charts, out);
                }
            }
            return;
        }
        String env = t.env() != null ? t.env() : "default";
        if (t.chart() != null) {
            at = t.chart();   // #364: a chart in another fleet member
        }
        String name = t.release() != null ? t.release()
                : at.getFileName() != null && !t.path().isEmpty() ? at.getFileName().toString() : root.getFileName().toString();
        Path chart = withDependencies(at, env);
        List<String> cmd = new ArrayList<>(List.of(helmBinary, "template", name, chart.toString()));
        if (t.namespace() != null) {
            cmd.add("--namespace");
            cmd.add(t.namespace());
            namespaces.put(name, t.namespace());
        }
        for (String f : t.files()) {
            cmd.add("-f");
            cmd.add(root.resolve(f).toString());
        }
        Map<String, Object> attrs = new TreeMap<>(t.origin());
        attrs.put("chart", t.path().isEmpty() ? "." : t.path());
        attrs.put("rendered", true);
        // another repo's chart: the evidence is this repo's first values file (the chart's lines are not this repo's)
        String evidence = t.chart() != null ? (t.files().isEmpty() ? "repos.yaml" : t.files().get(0))
                : t.path().isEmpty() ? "Chart.yaml" : t.path() + "/Chart.yaml";
        out.node(new Node("release:" + name, "release", env, attrs, Evidence.at(evidence, null)));
        String manifests = run(root, env, cmd);
        if (!chart.equals(at)) {
            deleteTree(chart.getParent());
        }
        if (manifests != null) {
            manifests(root, env, manifests, charts, out);
            // #378: a release that renders no workload says so, with what it rendered: values, branch or namespace differ
            java.util.Set<String> kinds = new java.util.TreeSet<>();
            java.util.regex.Matcher km = java.util.regex.Pattern.compile("(?m)^kind:\\s*(\\S+)").matcher(manifests);
            while (km.find()) {
                kinds.add(km.group(1));
            }
            if (kinds.stream().noneMatch(HelmManifests.WORKLOAD_KINDS::contains)) {
                problems.add(env + ": " + String.join(" ", cmd.subList(0, Math.min(3, cmd.size()))) + " rendered no workload ("
                        + (kinds.isEmpty() ? "nothing" : String.join(", ", kinds)) + ") with " + String.join(", ", t.files())
                        + (t.namespace() != null ? " in namespace " + t.namespace() : "") + ": its deployments are not in the facts");
            }
        }
    }

    /**
     * #364: a chart whose {@code Chart.yaml} lists dependencies not in its {@code charts/} folder is copied to a temporary
     * folder and its dependencies fetched there ({@code helm dependency build}, or {@code update} without a
     * {@code Chart.lock}), so the clone stays as it is; the chart itself when nothing is missing or the copy fails.
     */
    private Path withDependencies(Path chart, String env) {
        if (!missingDependencies(chart)) {
            return chart;
        }
        try {
            Path tmp = Files.createTempDirectory("logast-chart");
            Path copy = tmp.resolve(chart.getFileName() == null ? "chart" : chart.getFileName().toString());
            try (Stream<Path> s = Files.walk(chart)) {
                for (Path p : s.toList()) {
                    Path to = copy.resolve(chart.relativize(p).toString());
                    if (Files.isDirectory(p)) {
                        Files.createDirectories(to);
                    } else {
                        Files.copy(p, to);
                    }
                }
            }
            String verb = Files.isRegularFile(copy.resolve("Chart.lock")) ? "build" : "update";
            if (run(copy, env, List.of(helmBinary, "dependency", verb, copy.toString())) == null) {
                problems.add(env + ": the dependencies of " + chart.getFileName() + " could not be fetched (are its chart repositories "
                        + "reachable from here?): rendered without them");
            }
            return copy;
        } catch (IOException e) {
            problems.add(env + ": the chart " + chart + " could not be copied to fetch its dependencies: " + e.getMessage());
            return chart;
        }
    }

    /** Whether a chart lists dependencies ({@code Chart.yaml}'s {@code dependencies:}) of which its {@code charts/} has none. */
    static boolean missingDependencies(Path chart) {
        try {
            JsonNode deps = new com.fasterxml.jackson.databind.ObjectMapper(new com.fasterxml.jackson.dataformat.yaml.YAMLFactory())
                    .readTree(chart.resolve("Chart.yaml").toFile()).path("dependencies");
            if (!deps.isArray() || deps.isEmpty()) {
                return false;
            }
            Path charts = chart.resolve("charts");
            if (!Files.isDirectory(charts)) {
                return true;
            }
            try (Stream<Path> s = Files.list(charts)) {
                return s.findAny().isEmpty();
            }
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            // a temporary folder left behind
        }
    }

    private List<String> renderedEnvs() {
        try (Stream<Path> s = Files.list(rendered)) {
            return s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".yaml")).map(n -> n.substring(0, n.length() - 5)).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /**
     * Lists the releases (all become facts) and renders the local and requested ones; null when helmfile failed.
     *
     * @param helmfileEnv the {@code -e} to pass; null for none (#350: a helmfile of one environment that declares none)
     * @param origin      #350: where the helmfile came from (declared, deployed, found), on its releases
     */
    private String helmfile(Path root, Path file, String helmfileEnv, String env, Map<String, Object> origin, FactSink out) {
        List<String> list = new ArrayList<>(List.of(binary, "-f", file.toString()));
        if (helmfileEnv != null) {
            list.addAll(List.of("-e", helmfileEnv));
        }
        list.addAll(List.of("list", "--output", "json"));
        String json = run(root, env, list);
        if (json == null) {
            return null;
        }
        List<String> selected = new ArrayList<>();
        try {
            for (JsonNode r : new ObjectMapper().readTree(json)) {
                String name = r.path("name").asText();
                String chart = r.path("chart").asText();
                boolean local = chart.startsWith("./") || chart.startsWith("../") || chart.startsWith("/")
                        || Files.isDirectory(file.getParent().resolve(chart));
                boolean rendered = r.path("enabled").asBoolean(true) && (local || render.contains(name));
                Map<String, Object> attrs = new TreeMap<>(origin);
                attrs.put("chart", chart);
                attrs.put("rendered", rendered);
                if (!r.path("namespace").asText("").isBlank()) {
                    namespaces.put(name, r.path("namespace").asText());
                }
                for (String f : List.of("namespace", "version")) {
                    if (!r.path(f).asText("").isBlank()) {
                        attrs.put(f, r.path(f).asText());
                    }
                }
                if (!r.path("enabled").asBoolean(true)) {
                    attrs.put("enabled", false);
                }
                out.node(new Node("release:" + name, "release", env, attrs, Evidence.at(rel(root, file), null)));
                if (rendered) {
                    selected.add(name);
                }
            }
        } catch (IOException e) {
            problems.add(env + ": helmfile list printed no JSON: " + e.getMessage());
            return null;
        }
        if (selected.isEmpty()) {
            return "";
        }
        List<String> cmd = new ArrayList<>(List.of(binary, "-f", file.toString()));
        if (helmfileEnv != null) {
            cmd.addAll(List.of("-e", helmfileEnv));
        }
        cmd.add("template");
        for (String s : selected) {
            cmd.add("--selector");
            cmd.add("name=" + s);
        }
        return run(root, env, cmd);
    }

    private String run(Path root, String env, List<String> cmd) {
        try {
            Path err = Files.createTempFile("logast-helmfile", ".err");
            Process p = new ProcessBuilder(cmd).directory(root.toFile()).redirectError(err.toFile()).start();
            String stdout = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(10, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                problems.add(env + ": " + String.join(" ", cmd.subList(0, Math.min(5, cmd.size()))) + " took longer than 10 minutes");
                return null;
            }
            String stderr = Files.readString(err);
            Files.deleteIfExists(err);
            if (p.exitValue() != 0) {
                problems.add(env + ": " + cmd.get(0) + " " + cmd.get(cmd.size() > 5 ? 5 : cmd.size() - 1) + " failed: "
                        + stderr.lines().filter(l -> !l.isBlank()).reduce((a, b) -> b).orElse("exit " + p.exitValue()));
                return null;
            }
            return stdout;
        } catch (IOException e) {
            problems.add(env + ": cannot run " + cmd.get(0) + " (is it installed and on PATH?): " + e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** Chart name → its folder in the repo (every Chart.yaml, subcharts of umbrella charts too). */
    static Map<String, Path> charts(Path root) {
        Map<String, Path> out = new LinkedHashMap<>();
        try (Stream<Path> s = Files.walk(root)) {
            s.filter(p -> p.getFileName().toString().equals("Chart.yaml") && !p.toString().contains("/.git/")).sorted().forEach(p -> {
                Matcher m = Pattern.compile("(?m)^name:\\s*['\"]?([^'\"\\s]+)").matcher(read(p));
                if (m.find()) {
                    out.putIfAbsent(m.group(1), p.getParent());
                }
            });
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out;
    }

    /**
     * {@code # Source: umbrella/charts/orders/templates/deployment.yaml} → the template in the repo: the deepest chart
     * the path names ({@code charts/<sub>/…} inside an umbrella chart), else the path as it is.
     */
    static Evidence sourceEvidence(Path root, Map<String, Path> charts, String source) {
        String[] parts = source.split("/");
        int chartAt = 0;
        for (int i = 0; i + 1 < parts.length; i++) {
            if (parts[i].equals("charts") && i + 1 < parts.length && charts.containsKey(parts[i + 1])) {
                chartAt = i + 1;
            }
        }
        Path chart = charts.get(parts[chartAt]);
        if (chart == null) {
            return Evidence.at(source, null);
        }
        Path file = chart.resolve(String.join("/", java.util.Arrays.asList(parts).subList(chartAt + 1, parts.length)));
        return Evidence.at(rel(root, Files.exists(file) ? file : chart.resolve("Chart.yaml")), null);
    }

    /** The first line of a values file (not a template) that names {@code name}: where people edit it. */
    static Evidence valuesLine(Path root, String name, Path skip) {
        Path skipped = skip == null ? null : skip.toAbsolutePath().normalize();
        Pattern exact = Pattern.compile("(^|[\\s:\"'\\-])" + Pattern.quote(name) + "($|[\\s\"',])");
        try (Stream<Path> s = Files.walk(root)) {
            for (Path p : s.filter(f -> Files.isRegularFile(f) && f.getFileName().toString().matches(".*\\.(ya?ml|gotmpl)")
                    && !f.toString().contains("/templates/") && !f.toString().contains("/.git/")
                    && !f.getFileName().toString().equals("Chart.yaml")
                    && (skipped == null || !f.toAbsolutePath().normalize().startsWith(skipped))).sorted().toList()) {
                List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (exact.matcher(lines.get(i)).find()) {
                        return Evidence.at(rel(root, p), i + 1);
                    }
                }
            }
        } catch (IOException | UncheckedIOException e) {
            return null;
        }
        return null;
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String rel(Path root, Path p) {
        return root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

}

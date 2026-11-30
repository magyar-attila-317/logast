package dev.logast.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #350: what a repo deploys, and to which environment, from evidence rather than file names. Declared in the fleet's
 * {@code repos.yaml} ({@code deploy:}, always wins), else what its GitHub workflows run ({@code helmfile}, {@code helm
 * upgrade|install}, {@code terraform}, {@code terragrunt}). Paths take wildcards ({@code *}, {@code **}, {@code ?}) and
 * {@code {env}}: filled from {@code envs:}, or, without them, the folder it matches is the environment. {@code ignore:}
 * keeps paths out of what is found or deployed.
 */
public final class Deploys {
    /** A {@code deploy:} entry: {@code tool} helmfile, helm, terraform or terragrunt. */
    public record Entry(String tool, String path, List<String> envs, List<String> files) {
        public Entry {
            envs = envs == null ? List.of() : List.copyOf(envs);
            files = files == null ? List.of() : List.copyOf(files);
        }
    }

    /**
     * One thing to read: {@code path} the helmfile, chart folder, root module or Terragrunt folder from the repo's root;
     * {@code env} its environment (null: the tool's own, a helmfile's {@code environments:}); {@code helmfileEnv} the
     * {@code -e} to pass (null: none); {@code files} values or var files from the repo's root, in order; {@code source}
     * declared or deployed; {@code via} where that was said (repos.yaml, a workflow's job).
     */
    public record Target(String tool, String path, String env, String helmfileEnv, List<String> files, String source, String via) {
        public Target {
            files = files == null ? List.of() : List.copyOf(files);
        }

        public String family() {
            return Deploys.family(tool);
        }

        /** The attributes a fact of it carries: where it came from. */
        public Map<String, Object> origin() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("source", source);
            if (via != null) {
                m.put("via", via);
            }
            if (!files.isEmpty()) {
                m.put(tool.startsWith("terra") ? "varFiles" : "values", files);
            }
            return m;
        }
    }

    public static final List<String> TOOLS = List.of("helmfile", "helm", "terraform", "terragrunt");
    public static final Deploys NONE = new Deploys(List.of(), List.of());
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());
    private static final Set<String> SKIP = Set.of(".git", ".terraform", ".terragrunt-cache", "node_modules", "build", "target", ".gradle");
    private static final Pattern EXPR = Pattern.compile("\\$\\{\\{\\s*((?:github\\.event\\.)?inputs|matrix)\\.([A-Za-z0-9_-]+)\\s*}}");

    private final List<Entry> entries;
    private final List<String> ignore;
    private final List<Pattern> ignored;

    public Deploys(List<Entry> entries, List<String> ignore) {
        this.entries = List.copyOf(entries);
        this.ignore = List.copyOf(ignore);
        this.ignored = this.ignore.stream().map(g -> glob(g, false)).toList();
    }

    public List<Entry> entries() {
        return entries;
    }

    public List<String> ignore() {
        return ignore;
    }

    public boolean isEmpty() {
        return entries.isEmpty() && ignore.isEmpty();
    }

    /**
     * #351: this (a repo's own) over a fleet default: the default's entries of a family this declares none of, and both
     * {@code ignore:} lists.
     */
    public Deploys over(Deploys defaults) {
        List<Entry> e = new ArrayList<>(entries);
        defaults.entries.stream().filter(d -> !declares(family(d.tool()))).forEach(e::add);
        List<String> i = new ArrayList<>(ignore);
        defaults.ignore.stream().filter(x -> !i.contains(x)).forEach(i::add);
        return new Deploys(e, i);
    }

    /** helm (helmfile, helm) or terraform (terraform, terragrunt). */
    static String family(String tool) {
        return tool.startsWith("helm") ? "helm" : "terraform";
    }

    /** Whether the declaration covers a family: then only what it names of that family is read. */
    public boolean declares(String family) {
        return entries.stream().anyMatch(e -> family(e.tool()).equals(family));
    }

    /** Whether a path from the repo's root (a file or a folder) is ignored: it, or a folder it is in. */
    public boolean ignored(String rel) {
        String p = rel.replace('\\', '/');
        while (!p.isEmpty()) {
            String q = p;
            if (ignored.stream().anyMatch(g -> g.matcher(q).matches())) {
                return true;
            }
            p = p.contains("/") ? p.substring(0, p.lastIndexOf('/')) : "";
        }
        return false;
    }

    /** What the options key of an export says of it: a change of the declaration exports the repo again. */
    public String key() {
        return isEmpty() ? "" : "deploy=" + entries + " ignore=" + ignore;
    }

    /** A repo entry's {@code deploy:} and {@code ignore:} (of repos.yaml, or a file of the same shape). */
    public static Deploys parse(JsonNode n, List<String> problems) {
        List<Entry> entries = new ArrayList<>();
        for (JsonNode e : n.path("deploy")) {
            String tool = TOOLS.stream().filter(e::hasNonNull).findFirst().orElse(null);
            if (tool == null) {
                problems.add("deploy: an entry names none of " + TOOLS + ": " + e);
                continue;
            }
            List<String> envs = strings(e.path("envs"));
            if (envs.isEmpty() && e.hasNonNull("env")) {
                envs = List.of(e.get("env").asText());
            }
            List<String> files = strings(e.has("values") ? e.path("values") : e.path("varFiles"));
            entries.add(new Entry(tool, e.get(tool).asText().strip(), envs, files));
        }
        return new Deploys(entries, strings(n.path("ignore")));
    }

    /** A file with {@code deploy:} and {@code ignore:} ({@code logast export --deploy}). */
    public static Deploys read(Path file, List<String> problems) throws IOException {
        return parse(YAML.readTree(Files.readString(file)), problems);
    }

    private static List<String> strings(JsonNode n) {
        List<String> out = new ArrayList<>();
        if (n.isTextual()) {
            out.add(n.asText().strip());
        } else {
            n.forEach(x -> out.add(x.asText().strip()));
        }
        return out;
    }

    /** The declared targets of a family; a pattern that matches nothing, or a missing values file, is a problem. */
    public List<Target> declared(Path root, String family, List<String> problems) {
        List<Target> out = new ArrayList<>();
        Candidates c = new Candidates(root);
        for (Entry e : entries) {
            if (!family(e.tool()).equals(family)) {
                continue;
            }
            int before = out.size();
            boolean anyMissing = false;
            List<String> envs = e.envs().isEmpty() ? java.util.Collections.singletonList(null) : e.envs();
            for (String env : envs) {
                String pattern = env != null ? e.path().replace("{env}", env) : e.path();
                for (Map.Entry<String, String> m : c.match(e.tool(), pattern).entrySet()) {
                    String targetEnv = env != null ? env : m.getValue();
                    // a helmfile with environments: -e picks one; a helmfile per environment ({env} in its name) only when it declares it
                    String helmfileEnv = null;
                    if (e.tool().equals("helmfile") && targetEnv != null) {
                        boolean perEnv = e.path().contains("{env}");
                        helmfileEnv = !perEnv || HelmExtractor.environments(read(root.resolve(m.getKey()))).contains(targetEnv) ? targetEnv : null;
                    }
                    List<String> files = new ArrayList<>();
                    boolean missing = false;
                    for (String f : e.files()) {
                        String rel = ShellCommands.join(m.getKey(), targetEnv != null ? f.replace("{env}", targetEnv) : f);
                        if (!Files.isRegularFile(root.resolve(rel))) {
                            problems.add(e.tool() + " " + m.getKey() + (targetEnv != null ? " (" + targetEnv + ")" : "") + ": no " + rel
                                    + " (declared in repos.yaml): not read");
                            missing = true;
                        }
                        files.add(rel);
                    }
                    anyMissing |= missing;
                    if (!missing) {
                        out.add(new Target(e.tool(), m.getKey(), targetEnv, helmfileEnv, files, "declared", "repos.yaml"));
                    }
                }
            }
            if (out.size() == before && !anyMissing) {
                problems.add(e.tool() + ": " + e.path() + " (declared in repos.yaml) matches no " + what(e.tool()) + " in the repo");
            }
        }
        return out;
    }

    private static String what(String tool) {
        return switch (tool) {
            case "helmfile" -> "helmfile";
            case "helm" -> "chart (a folder with Chart.yaml)";
            case "terraform" -> "folder with .tf files";
            default -> "folder with terragrunt.hcl units";
        };
    }

    /**
     * #350: what the repo's GitHub workflows deploy: each {@code run:} step's helmfile, helm, terraform and terragrunt
     * commands, expanded over the matrix and choice inputs they use; the environment from the command, else the job's
     * {@code environment:}. Paths that stay variable, are outside the repo or are ignored are not targets.
     */
    public List<Target> deployed(Path root, String family, List<String> problems) {
        Map<String, Target> out = new LinkedHashMap<>();
        Path dir = root.resolve(".github/workflows");
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        Candidates c = new Candidates(root);
        List<Path> files;
        try (Stream<Path> s = Files.list(dir)) {
            files = s.filter(f -> f.getFileName().toString().matches(".*\\.ya?ml")).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
        for (Path f : files) {
            JsonNode wf;
            try {
                wf = YAML.readTree(f.toFile());
            } catch (IOException e) {
                continue;
            }
            if (wf == null) {
                continue;
            }
            String rel = ".github/workflows/" + f.getFileName();
            Map<String, List<String>> inputs = new LinkedHashMap<>();
            JsonNode on = wf.has("on") ? wf.path("on") : wf.path("true");   // YAML 1.1 reads a bare `on` as true
            on.path("workflow_dispatch").path("inputs").fields().forEachRemaining(i -> {
                List<String> opts = strings(i.getValue().path("options"));
                if (!opts.isEmpty()) {
                    inputs.put("inputs." + i.getKey(), opts);
                    inputs.put("github.event.inputs." + i.getKey(), opts);
                }
            });
            String wfDir = wf.path("defaults").path("run").path("working-directory").asText("");
            for (var j = wf.path("jobs").fields(); j.hasNext(); ) {
                var job = j.next();
                JsonNode jn = job.getValue();
                Map<String, List<String>> values = new LinkedHashMap<>(inputs);
                jn.path("strategy").path("matrix").fields().forEachRemaining(m -> {
                    if (m.getValue().isArray() && !m.getKey().equals("include") && !m.getKey().equals("exclude")) {
                        values.put("matrix." + m.getKey(), strings(m.getValue()));
                    }
                });
                JsonNode envNode = jn.path("environment");
                String jobEnv = envNode.isTextual() ? envNode.asText() : envNode.path("name").asText(null);
                String jobDir = jn.path("defaults").path("run").path("working-directory").asText(wfDir);
                for (JsonNode step : jn.path("steps")) {
                    String run = step.path("run").asText(null);
                    if (run == null) {
                        continue;
                    }
                    String stepDir = step.path("working-directory").asText(jobDir);
                    for (Map<String, String> combo : combos(run + "\n" + stepDir + "\n" + (jobEnv == null ? "" : jobEnv), values)) {
                        String env0 = jobEnv == null ? null : substitute(jobEnv, combo);
                        String cwd = ShellCommands.join("", substitute(stepDir, combo));
                        for (ShellCommands.Deploy d : ShellCommands.deploys(substitute(run, combo), cwd)) {
                            if (!family(d.tool()).equals(family)) {
                                continue;
                            }
                            String via = rel + " job " + job.getKey() + " line " + d.line();
                            if (variable(d.path()) || d.files().stream().anyMatch(Deploys::variable)) {
                                String said = d.tool() + " in " + via + ": the path " + d.path() + " is not known before the run: "
                                        + "declare it under deploy: in repos.yaml";
                                if (!problems.contains(said)) {
                                    problems.add(said);
                                }
                                continue;
                            }
                            String path = resolved(c, d);
                            if (path == null || ignored(path)) {
                                continue;
                            }
                            String env = d.env() != null && !variable(d.env()) ? d.env() : env0 != null && !variable(env0) ? env0 : null;
                            String helmfileEnv = d.tool().equals("helmfile") && d.env() != null && !variable(d.env()) ? d.env() : null;
                            Target t = new Target(d.tool(), path, env, helmfileEnv, d.files(), "deployed", via);
                            out.putIfAbsent(t.tool() + "|" + t.path() + "|" + t.env() + "|" + t.files(), t);
                        }
                    }
                }
            }
        }
        return List.copyOf(out.values());
    }

    /** The repo path a deploy command reads, or null when it is not in the repo (a remote chart, a helmfile not there). */
    private static String resolved(Candidates c, ShellCommands.Deploy d) {
        String p = d.path();
        if (p.startsWith("/") || p.startsWith("~") || p.startsWith("..")) {
            return null;
        }
        return switch (d.tool()) {
            case "helmfile" -> {
                if (Files.isRegularFile(c.root.resolve(p))) {
                    yield p;
                }
                Path f = Files.isDirectory(c.root.resolve(p)) ? HelmExtractor.helmfile(c.root.resolve(p)) : null;
                yield f == null ? null : rel(c.root, f);
            }
            case "helm" -> Files.isRegularFile(c.root.resolve(p).resolve("Chart.yaml")) ? p : null;
            case "terraform" -> c.tfDirs().contains(p) ? p : null;
            default -> c.unitDirs().stream().anyMatch(u -> p.isEmpty() || u.equals(p) || u.startsWith(p + "/")) ? p : null;
        };
    }

    private static boolean variable(String s) {
        return s.contains("$");
    }

    /** Every assignment of the variables {@code text} uses ({@code ${{ matrix.x }}}, {@code ${{ inputs.x }}}), at most 64. */
    private static List<Map<String, String>> combos(String text, Map<String, List<String>> values) {
        Set<String> used = new LinkedHashSet<>();
        Matcher m = EXPR.matcher(text);
        while (m.find()) {
            String k = m.group(1) + "." + m.group(2);
            if (values.containsKey(k)) {
                used.add(k);
            }
        }
        List<Map<String, String>> out = new ArrayList<>(List.of(Map.of()));
        for (String k : used) {
            List<Map<String, String>> next = new ArrayList<>();
            for (Map<String, String> c : out) {
                for (String v : values.get(k)) {
                    if (next.size() < 64) {
                        Map<String, String> n = new LinkedHashMap<>(c);
                        n.put(k, v);
                        next.add(n);
                    }
                }
            }
            out = next;
        }
        return out;
    }

    private static String substitute(String text, Map<String, String> combo) {
        Matcher m = EXPR.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String v = combo.get(m.group(1) + "." + m.group(2));
            m.appendReplacement(sb, Matcher.quoteReplacement(v != null ? v : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /**
     * A glob over paths from the repo's root: {@code **} any folders (none too), {@code *} and {@code ?} within one
     * name, {@code {env}} one name, captured when {@code capture}.
     */
    public static Pattern glob(String g, boolean capture) {
        StringBuilder re = new StringBuilder();
        String s = g.replace('\\', '/').replaceFirst("^\\./", "").replaceFirst("/+$", "");
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (s.startsWith("**/", i)) {
                re.append("(?:.*/)?");
                i += 2;
            } else if (s.startsWith("/**", i) && i + 3 == s.length()) {
                re.append("(?:/.*)?");
                i += 2;
            } else if (s.startsWith("**", i)) {
                re.append(".*");
                i += 1;
            } else if (s.startsWith("{env}", i)) {
                re.append(capture ? "([^/]+)" : "[^/]+");
                i += 4;
            } else if (ch == '*') {
                re.append("[^/]*");
            } else if (ch == '?') {
                re.append("[^/]");
            } else {
                re.append(Pattern.quote(String.valueOf(ch)));
            }
        }
        return Pattern.compile(re.toString());
    }

    /** The repo's files and folders, walked once, for matching. */
    private static final class Candidates {
        final Path root;
        private List<String> files;
        private List<String> dirs;

        Candidates(Path root) {
            this.root = root.toAbsolutePath().normalize();
        }

        private void walk() {
            if (files != null) {
                return;
            }
            files = new ArrayList<>();
            dirs = new ArrayList<>();
            dirs.add("");
            walk(root);
        }

        private void walk(Path dir) {
            try (Stream<Path> s = Files.list(dir)) {
                for (Path p : s.sorted().toList()) {
                    String n = p.getFileName().toString();
                    if (Files.isDirectory(p) && !Files.isSymbolicLink(p)) {
                        if (!SKIP.contains(n) && !Files.isRegularFile(p.resolve(".git"))) {
                            dirs.add(rel(root, p));
                            walk(p);
                        }
                    } else if (Files.isRegularFile(p)) {
                        files.add(rel(root, p));
                    }
                }
            } catch (IOException e) {
                // an unreadable folder: nothing in it
            }
        }

        List<String> tfDirs() {
            walk();
            return dirs.stream().filter(d -> files.stream().anyMatch(f -> f.endsWith(".tf") && parent(f).equals(d))).toList();
        }

        List<String> unitDirs() {
            return TerraformExtractor.units(root).stream().map(u -> rel(root, u.getParent())).toList();
        }

        /** Matching paths → the environment {@code {env}} captured (null without it). */
        Map<String, String> match(String tool, String pattern) {
            walk();
            Pattern p = glob(pattern, true);
            List<String> pool = switch (tool) {
                case "helmfile" -> files;
                case "helm" -> dirs.stream().filter(d -> files.contains(d.isEmpty() ? "Chart.yaml" : d + "/Chart.yaml")).toList();
                case "terraform" -> tfDirs();
                default -> unitDirs();
            };
            Map<String, String> out = new LinkedHashMap<>();
            if (tool.equals("terragrunt")) {   // the folder named: every unit in it, or under it
                for (String d : dirs) {
                    Matcher m = p.matcher(d);
                    if (m.matches() && pool.stream().anyMatch(u -> d.isEmpty() || u.equals(d) || u.startsWith(d + "/"))
                            && out.keySet().stream().noneMatch(k -> k.isEmpty() || d.startsWith(k + "/"))) {
                        out.put(d, m.groupCount() > 0 ? m.group(1) : null);
                    }
                }
                return out;
            }
            for (String c : pool) {
                Matcher m = p.matcher(c);
                if (m.matches()) {
                    out.put(c, m.groupCount() > 0 ? m.group(1) : null);
                }
            }
            return out;
        }

        private static String parent(String f) {
            return f.contains("/") ? f.substring(0, f.lastIndexOf('/')) : "";
        }
    }

    static String rel(Path root, Path p) {
        return root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            return "";
        }
    }
}

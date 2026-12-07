package dev.logast.export;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import dev.logast.facts.Edge;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;
import dev.logast.facts.Secrets;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #392: Docker Compose files as deployments. Each service of a Compose file ({@code compose.yaml},
 * {@code docker-compose.yml}, and their {@code compose.<env>.yaml} variants) is a {@code deployment:<name>} in the
 * environment its file names ({@code compose.prod.yaml} → prod; a file without one: {@code compose}), with the env vars
 * its {@code environment:} (map or list) and {@code env_file:} set, its image ({@code deploys image:<repository>}) and its
 * build context (the folder it is built from, which links it to the service whose build is there). A {@code ${VAR}} a
 * {@code .env} next to the file sets is filled in, as Compose does; any other stays a reference. Values that look like a
 * secret are redacted.
 */
public final class ComposeExtractor {
    public static final String ID = "compose";
    private static final Pattern FILE = Pattern.compile("(?:docker-)?compose(?:\\.([A-Za-z0-9_-]+))?\\.ya?ml");
    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z_][A-Za-z0-9_]*)(?::?-([^}]*))?}|\\$([A-Za-z_][A-Za-z0-9_]*)");

    private ComposeExtractor() {
    }

    /** The Compose files of a folder, by name. */
    static List<Path> files(Path dir) {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).filter(f -> FILE.matcher(f.getFileName().toString()).matches()).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    /** The environment a Compose file deploys to: the part between {@code compose.} and the extension. */
    static String env(Path file) {
        Matcher m = FILE.matcher(file.getFileName().toString());
        return m.matches() && m.group(1) != null ? m.group(1) : "compose";
    }

    /** Writes the deployments of every Compose file in {@code dirs}; returns what could not be read. */
    static List<String> extract(Path repo, List<Path> dirs, FactSink out) {
        List<String> problems = new ArrayList<>();
        ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
        for (Path dir : dirs) {
            for (Path file : files(dir)) {
                String rel = repo.relativize(file).toString().replace('\\', '/');
                JsonNode root;
                try {
                    root = yaml.readTree(file.toFile());
                } catch (IOException e) {
                    problems.add(rel + ": " + e.getMessage());
                    continue;
                }
                if (root == null || !root.path("services").isObject()) {
                    continue;
                }
                Map<String, String> dotEnv = dotEnv(dir.resolve(".env"));
                String env = env(file);
                root.path("services").fields().forEachRemaining(e -> service(repo, dir, rel, env, e.getKey(), e.getValue(), dotEnv, out));
            }
        }
        return problems;
    }

    private static void service(Path repo, Path dir, String rel, String env, String name, JsonNode s, Map<String, String> dotEnv, FactSink out) {
        String id = "deployment:" + name;
        Evidence at = Evidence.at(rel, null);
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("source", ID);
        Map<String, String> vars = new TreeMap<>();
        for (JsonNode f : s.path("env_file").isArray() ? iterable(s.path("env_file")) : List.of(s.path("env_file"))) {
            String path = f.isTextual() ? f.asText() : f.path("path").asText("");
            if (!path.isBlank()) {
                dotEnv(dir.resolve(path).normalize()).forEach((k, v) -> vars.put(k, v));
            }
        }
        JsonNode environment = s.path("environment");
        if (environment.isObject()) {
            environment.fields().forEachRemaining(v -> vars.put(v.getKey(), v.getValue().isNull() ? "" : v.getValue().asText()));
        } else if (environment.isArray()) {
            environment.forEach(v -> {
                String t = v.asText();
                int eq = t.indexOf('=');
                vars.put(eq < 0 ? t : t.substring(0, eq), eq < 0 ? "" : t.substring(eq + 1));
            });
        }
        Map<String, String> clean = new TreeMap<>();
        vars.forEach((k, v) -> clean.put(k, Secrets.clean(k, interpolate(v, dotEnv))));
        if (!clean.isEmpty()) {
            attrs.put("env", clean);
        }
        String image = interpolate(s.path("image").asText(""), dotEnv);
        if (!image.isBlank()) {
            attrs.put("images", List.of(image));
        }
        JsonNode build = s.path("build");
        String context = build.isTextual() ? build.asText() : build.path("context").asText(null);
        if (context != null && !context.isBlank() && !context.contains("://")) {
            Path c = dir.resolve(interpolate(context, dotEnv)).normalize();
            if (c.startsWith(repo)) {
                attrs.put("buildContext", repo.relativize(c).toString().replace('\\', '/'));
            }
        }
        out.node(new Node(id, "deployment", env, attrs, at));
        if (!image.isBlank()) {
            String[] rt = dev.logast.facts.Images.split(image);
            out.edge(Edge.extracted(id, "deploys", "image:" + rt[0], rt[1] == null ? null : Map.of("tag", rt[1]), at).inEnv(env));
        }
    }

    private static List<JsonNode> iterable(JsonNode array) {
        List<JsonNode> out = new ArrayList<>();
        array.forEach(out::add);
        return out;
    }

    /** {@code ${VAR}}, {@code ${VAR:-default}}, {@code $VAR}: from the {@code .env}, else the default, else as written. */
    static String interpolate(String value, Map<String, String> dotEnv) {
        Matcher m = VAR.matcher(value);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String name = m.group(1) != null ? m.group(1) : m.group(3);
            String v = dotEnv.get(name);
            if (v == null && m.group(2) != null) {
                v = m.group(2);
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(v != null ? v : m.group()));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** {@code KEY=VALUE} lines (comments, blanks and {@code export } left out; quotes stripped); empty when missing. */
    static Map<String, String> dotEnv(Path file) {
        Map<String, String> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) {
            return out;
        }
        try {
            for (String line : Files.readAllLines(file)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                if (t.startsWith("export ")) {
                    t = t.substring(7).strip();
                }
                int eq = t.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String v = t.substring(eq + 1).strip();
                if (v.length() >= 2 && (v.startsWith("\"") && v.endsWith("\"") || v.startsWith("'") && v.endsWith("'"))) {
                    v = v.substring(1, v.length() - 1);
                }
                out.put(t.substring(0, eq).strip(), v);
            }
        } catch (IOException e) {
            // unreadable: nothing from it
        }
        return out;
    }
}

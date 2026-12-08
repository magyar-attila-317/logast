package dev.logast.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.logast.catalog.RuleCatalog;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * #330: logast's documentation by name for {@code logast_docs}: a page of the install's {@code docs/} (the release
 * ships it, so it matches the version), a rule (where the pages describe it), a setting of logast.yaml (from its
 * schema: description, type, default, values), and (#352) {@code mappings}: how to write one, with the stub
 * {@code logast facts new-mapping} writes.
 */
final class LogastDocs implements dev.logast.kb.Docs {
    private final Path dir;
    private Map<String, JsonNode> settings;

    /** @param dir the docs folder (null: no pages; rules come from the pages, so only their packs then) */
    LogastDocs(Path dir) {
        this.dir = dir;
    }

    /** The install's docs ({@code <home>/docs}), else {@code LOGAST_DOCS}, else none. */
    static LogastDocs installed() {
        Path home = UpdateCmd.home();
        Path d = home != null ? home.resolve("docs") : System.getenv("LOGAST_DOCS") != null ? Path.of(System.getenv("LOGAST_DOCS")) : null;
        return new LogastDocs(d != null && Files.isDirectory(d) ? d : null);
    }

    private List<String> pages() {
        if (dir == null) {
            return List.of();
        }
        try (Stream<Path> s = Files.walk(dir)) {
            return s.filter(p -> p.toString().endsWith(".md")).map(p -> dir.relativize(p).toString().replace('\\', '/'))
                    .map(n -> n.substring(0, n.length() - 3)).sorted().toList();
        } catch (IOException e) {
            return List.of();
        }
    }

    @Override
    public String summary() {
        return "Pages: " + String.join(", ", pages()) + "; guides: mappings; rules by id; settings by dotted key.";
    }

    @Override
    public List<String> names() {
        List<String> out = new ArrayList<>();
        out.add("pages: " + String.join(", ", pages()));
        out.add("guides: mappings (how to write a kb/mappings file, with a stub)");
        out.add("rules: " + String.join(", ", RuleCatalog.all()));
        out.add("settings: " + String.join(", ", settings().keySet()));
        return out;
    }

    @Override
    public String get(String name) {
        String n = name.strip().replaceFirst("^docs/", "").replaceFirst("\\.md$", "");
        if (n.equalsIgnoreCase("mappings") || n.equalsIgnoreCase("mapping")) {
            return mappings();
        }
        if (pages().contains(n)) {
            return read(dir.resolve(n + ".md"));
        }
        String rule = RuleCatalog.all().stream().filter(r -> r.equalsIgnoreCase(n)).findFirst().orElse(null);
        if (rule != null) {
            return rule(rule);
        }
        JsonNode s = settings().get(n);
        if (s == null) {
            s = settings().entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(n)).map(Map.Entry::getValue).findFirst().orElse(null);
        }
        if (s != null) {
            return setting(n, s);
        }
        return null;
    }

    /** #352: how to write a mapping (the facts.md section) and the stub to start from. */
    String mappings() {
        String section = "";
        if (dir != null && Files.isRegularFile(dir.resolve("facts.md"))) {
            String facts = read(dir.resolve("facts.md"));
            int a = facts.indexOf("## Company-specific facts");
            if (a >= 0) {
                int b = facts.indexOf("\n## ", a + 3);
                section = facts.substring(a, b < 0 ? facts.length() : b).strip() + "\n\n";
            }
        }
        return section + "## A stub to start from\n\n`logast facts new-mapping <name>` writes it (with `--from <kind, id or id prefix>`"
                + " filled from those facts: their attributes, and lookups to the nodes a value names):\n\n```yaml\n"
                + dev.logast.kb.MappingStub.template("example") + "```\n";
    }

    /** A rule: its packs, and every line of the pages that names it, with its heading. */
    private String rule(String id) {
        StringBuilder sb = new StringBuilder("Rule " + id + " (packs: " + String.join(", ", new TreeSet<>(RuleCatalog.packsOf(id))) + ")\n");
        if (dir == null) {
            return sb.toString();
        }
        int lines = 0;
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".md")).sorted().toList()) {
                String heading = null;
                boolean said = false;
                for (String l : read(p).lines().toList()) {
                    if (l.startsWith("#")) {
                        heading = l;
                    }
                    if (l.contains(id) && lines < 60) {
                        if (!said) {
                            sb.append("\n").append(dir.relativize(p)).append(heading == null ? "" : " · " + heading.replaceFirst("^#+\\s*", "")).append(":\n");
                            said = true;
                        }
                        sb.append(l).append('\n');
                        lines++;
                    }
                }
            }
        } catch (IOException e) {
            return sb.toString();
        }
        return sb.toString();
    }

    private String setting(String name, JsonNode s) {
        StringBuilder sb = new StringBuilder("Setting " + name + " (logast.yaml)\n");
        if (s.has("description")) {
            sb.append(s.get("description").asText()).append('\n');
        }
        if (s.has("type")) {
            sb.append("type: ").append(s.get("type").isArray() ? s.get("type").toString() : s.get("type").asText()).append('\n');
        }
        if (s.has("enum")) {
            sb.append("values: ").append(s.get("enum")).append('\n');
        }
        if (s.path("items").has("enum")) {
            sb.append("items: ").append(s.path("items").get("enum")).append('\n');
        }
        if (s.has("default")) {
            sb.append("default: ").append(s.get("default")).append('\n');
        }
        if (s.has("examples")) {
            sb.append("examples: ").append(s.get("examples")).append('\n');
        }
        if (s.has("properties")) {
            sb.append("keys: ").append(String.join(", ", iterable(s.get("properties").fieldNames()))).append('\n');
        }
        return sb.toString();
    }

    private static List<String> iterable(java.util.Iterator<String> it) {
        List<String> out = new ArrayList<>();
        it.forEachRemaining(out::add);
        return out;
    }

    /** logast.yaml's settings by dotted key, from its schema. */
    private Map<String, JsonNode> settings() {
        if (settings != null) {
            return settings;
        }
        settings = new LinkedHashMap<>();
        try (InputStream in = LogastDocs.class.getResourceAsStream("/schemas/logast.schema.json")) {
            if (in != null) {
                walk("", new ObjectMapper().readTree(in).path("properties"));
            }
        } catch (IOException e) {
            // no schema: no settings
        }
        return settings;
    }

    private void walk(String prefix, JsonNode props) {
        props.fields().forEachRemaining(e -> {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            settings.put(key, e.getValue());
            if (e.getValue().has("properties")) {
                walk(key, e.getValue().get("properties"));
            }
        });
    }

    private static String read(Path p) {
        try {
            return Files.readString(p);
        } catch (IOException e) {
            return "";
        }
    }
}

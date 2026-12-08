package dev.logast.rules;

import org.openrewrite.Cursor;
import org.openrewrite.yaml.MergeYamlVisitor;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;
import org.w3c.dom.Document;

import java.nio.file.Files;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
/** Merging YAML snippets into a service's configuration: the keys a snippet adds, the comments it does not copy. */
public final class YamlMerge {
    private YamlMerge() {
    }


    /** Deep-merges {@code snippet} into the YAML document, keeping existing values (OpenRewrite MergeYamlVisitor). */
    static String mergeYaml(String existing, String snippet) {
        return mergeYaml(existing, snippet, false);
    }

    /** @param overwrite true: the snippet's values replace existing ones (a fix that must change a value) */
    public static String mergeYaml(String existing, String snippet, boolean overwrite) {
        existing = dropEmptyKeys(existing, keyPaths(snippet));
        Yaml.Documents docs = (Yaml.Documents) new YamlParser().parse(existing).findFirst().orElseThrow();
        int target = targetDocument(docs, ServiceYaml.flatYaml(snippet).keySet(), overwrite);
        Yaml.Document doc = docs.getDocuments().get(target);
        Yaml incoming = ((Yaml.Documents) new YamlParser().parse(snippet).findFirst().orElseThrow())
                .getDocuments().getFirst().getBlock();
        Yaml merged = new MergeYamlVisitor<Integer>(doc.getBlock(), incoming, !overwrite, null, null, null)
                .visitNonNull(doc.getBlock(), 0, new Cursor(new Cursor(new Cursor(null, Cursor.ROOT_VALUE), docs), doc));
        List<Yaml.Document> all = new ArrayList<>(docs.getDocuments());
        all.set(target, doc.withBlock((Yaml.Block) merged));
        String out = dropCopiedComments(existing, docs.withDocuments(all).printAll());
        return out.endsWith("\n") ? out : out + "\n";
    }

    /**
     * The document a merge goes into (#47). Spring applies the documents of a file top to bottom, a later one overriding
     * an earlier one, and a document with {@code spring.config.activate.*} only for its profile or platform. A changed
     * value ({@code overwrite}) goes into the last unconditional document that defines one of the keys, so it is the one
     * Spring uses; anything else into the first unconditional document. Source: Spring Boot reference, "Externalized
     * Configuration", Working With Multi-Document Files (docs.spring.io/spring-boot/reference/features/external-config.html).
     */
    private static int targetDocument(Yaml.Documents docs, Set<String> keys, boolean overwrite) {
        int first = -1;
        int defining = -1;
        for (int i = 0; i < docs.getDocuments().size(); i++) {
            Set<String> defined = keyPaths(docs.withDocuments(List.of(docs.getDocuments().get(i))).printAll());
            if (defined.stream().anyMatch(k -> k.startsWith("spring.config.activate."))) {
                continue;
            }
            first = first < 0 ? i : first;
            if (overwrite && keys.stream().anyMatch(defined::contains)) {
                defining = i;
            }
        }
        return defining >= 0 ? defining : Math.max(first, 0);
    }

    /**
     * A key with nothing under it ("spring:" left after its children were removed) is null to Spring, the same as no
     * key. The merge keeps it as a value, though, and adds nothing below it: so an empty key the snippet fills is
     * dropped first, and the snippet's block takes its place.
     */
    static String dropEmptyKeys(String yaml, Set<String> fill) {
        List<String> lines = yaml.lines().toList();
        List<String> out = new ArrayList<>();
        Deque<Map.Entry<Integer, String>> path = new ArrayDeque<>();
        for (int i = 0; i < lines.size(); i++) {
            String l = lines.get(i);
            java.util.regex.Matcher m = YAML_KEY.matcher(l);
            if (m.matches()) {
                int indent = m.group(1).length();
                while (!path.isEmpty() && path.peek().getKey() >= indent) {
                    path.pop();
                }
                String key = (path.isEmpty() ? "" : path.peek().getValue() + ".") + m.group(2);
                path.push(Map.entry(indent, key));
                if (m.group(3).isBlank() && fill.contains(key) && !hasChildren(lines, i, indent)) {
                    continue;
                }
            }
            out.add(l);
        }
        return String.join("\n", out) + (yaml.endsWith("\n") ? "\n" : "");
    }

    private static final java.util.regex.Pattern YAML_KEY = java.util.regex.Pattern.compile("^( *)([\\w.\\-]+):( *(?:#.*)?|\\s.*)$");

    private static boolean hasChildren(List<String> lines, int i, int indent) {
        for (int j = i + 1; j < lines.size(); j++) {
            String n = lines.get(j);
            if (n.isBlank() || n.stripLeading().startsWith("#")) {
                continue;
            }
            return n.length() - n.stripLeading().length() > indent || n.stripLeading().startsWith("- ");
        }
        return false;
    }

    /** Dotted paths of the keys a snippet sets ("spring", "spring.application", "spring.application.name"). */
    static Set<String> keyPaths(String yaml) {
        Set<String> out = new HashSet<>();
        Deque<Map.Entry<Integer, String>> path = new ArrayDeque<>();
        for (String l : yaml.lines().toList()) {
            java.util.regex.Matcher m = YAML_KEY.matcher(l);
            if (m.matches()) {
                int indent = m.group(1).length();
                while (!path.isEmpty() && path.peek().getKey() >= indent) {
                    path.pop();
                }
                String key = (path.isEmpty() ? "" : path.peek().getValue() + ".") + m.group(2);
                path.push(Map.entry(indent, key));
                out.add(key);
            }
        }
        return out;
    }

    /**
     * The merge carries the trailing comment of the document's last line onto blocks it appends ("root: INFO   # old
     * comment"). A comment on a line the merge added, copied from an existing line, is removed again.
     */
    static String dropCopiedComments(String before, String after) {
        Set<String> oldLines = new HashSet<>(before.lines().toList());
        Set<String> oldComments = new HashSet<>();
        for (String l : before.lines().toList()) {
            int i = l.indexOf(" #");
            if (i >= 0) {
                oldComments.add(l.substring(i).strip());
            }
        }
        StringBuilder out = new StringBuilder();
        for (String l : after.split("\n", -1)) {
            int i = l.indexOf(" #");
            if (i >= 0 && !oldLines.contains(l) && oldComments.contains(l.substring(i).strip())
                    && !before.contains(l.substring(0, i).stripTrailing() + l.substring(i, l.length()))) {
                l = l.substring(0, i).stripTrailing();
            }
            out.append(l).append('\n');
        }
        return out.substring(0, out.length() - 1);
    }
}

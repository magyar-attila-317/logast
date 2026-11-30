package dev.logast.kb;

import dev.logast.facts.Node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * #352: a mapping file to start from: the layout with what each part does, and, given facts to start from (a kind, an
 * id or its prefix), filled from them: the match, the attributes there are with an example value each, and lookups
 * towards the nodes a value names (left commented out, for a person to confirm). The same text answers
 * {@code logast_docs mappings} over MCP, so the CLI and an agent tell the same thing.
 */
public final class MappingStub {
    private MappingStub() {
    }

    /** The commented layout of a mapping file named {@code name}. */
    public static String template(String name) {
        return header(name) + """
                mappings:
                  - name: %s
                    # match: which facts to start from: a kind and/or an id prefix, and conditions (all must hold)
                    match: {kind: row, idPrefix: "row:schema.table:"}
                    #   where: {status: ACTIVE, type: {in: [A, B]}, name: {regex: "^nightly"}, deleted_at: {exists: false}}
                %s
                """.formatted(name, body("<attribute>"));
    }

    /**
     * A stub filled from the facts {@code from} names: a node id (its prefix is matched), an id prefix, or a kind. Null
     * when no fact matches.
     */
    public static String from(String name, KnowledgeBase kb, String from) {
        List<KnowledgeBase.Fact<Node>> nodes = kb.nodes().stream().filter(f -> f.fact().id().equals(from)).toList();
        String prefix;
        String kind;
        if (!nodes.isEmpty()) {
            String id = nodes.getFirst().fact().id();
            prefix = id.substring(0, id.lastIndexOf(':') + 1);
            kind = nodes.getFirst().fact().kind();
            nodes = kb.nodes().stream().filter(f -> f.fact().id().startsWith(prefix) && f.fact().kind().equals(kind)).toList();
        } else {
            nodes = kb.nodes().stream().filter(f -> f.fact().kind().equals(from)).toList();
            if (nodes.isEmpty()) {
                nodes = kb.nodes().stream().filter(f -> f.fact().id().startsWith(from)).toList();
                if (nodes.isEmpty()) {
                    return null;
                }
                kind = nodes.getFirst().fact().kind();
                prefix = from;
            } else {
                kind = from;
                String common = commonPrefix(nodes);
                prefix = common.equals(kind + ":") ? "" : common;
            }
        }
        Map<String, Object> attrs = new LinkedHashMap<>();   // every attribute there is, with a first example
        for (KnowledgeBase.Fact<Node> n : nodes.stream().limit(50).toList()) {
            n.fact().attrs().forEach(attrs::putIfAbsent);
        }
        StringBuilder sb = new StringBuilder(header(name));
        sb.append("# Made from ").append(nodes.size()).append(" fact(s) of kind ").append(kind)
                .append(prefix.isEmpty() ? "" : " with ids starting " + prefix).append(", e.g. ").append(nodes.getFirst().fact().id()).append('\n');
        sb.append("# Their attributes ({name} in a template; a list or map: each: walks it):\n");
        attrs.forEach((k, v) -> sb.append("#   ").append(k).append(": ").append(example(v)).append('\n'));
        sb.append("mappings:\n  - name: ").append(name).append('\n');
        sb.append("    match: {kind: ").append(kind).append(prefix.isEmpty() ? "" : ", idPrefix: \"" + prefix + "\"").append("}\n");
        sb.append("    #   where: {").append(attrs.keySet().stream().findFirst().orElse("attribute")).append(": value}\n");
        List<String> lookups = lookups(kb, kind, nodes.getFirst().fact().attrs());
        if (!lookups.isEmpty()) {
            sb.append("    # A value that names another fact (check, then uncomment):\n    # lookup:\n");
            lookups.forEach(l -> sb.append("    #   ").append(l).append('\n'));
        }
        sb.append(body(attrs.keySet().stream().filter(k -> !(attrs.get(k) instanceof Map) && !(attrs.get(k) instanceof List))
                .findFirst().orElse("attribute")));
        return sb.toString();
    }

    private static String header(String name) {
        return """
                # kb/mappings/%1$s.yaml: your team's facts, made from facts logast already has (docs/facts.md,
                # "Company-specific facts"; logast_docs mappings over MCP). Committed in your fleet repo, never in logast's.
                #   try it:  logast facts map --mapping kb/mappings/%1$s.yaml kb/ --out /tmp/try.jsonl
                #   ask why: logast facts map --mapping kb/mappings/%1$s.yaml kb/ --explain <node id>
                #   pin it:  logast facts map --test kb/mappings --update   (inputs: kb/mappings/tests/%1$s.input.jsonl)
                # needs: {rows: [schema.table]}   # tables whose rows the rules read: a fleet run exports them
                """.formatted(name);
    }

    private static String body(String attr) {
        return """
                    # each: once per item of a JSON list in an attribute: {item.field}, {item._index} of {item._count}, {prev.field}
                    # each: {attr: steps, path: jobs, as: item}   # where: {type: JOB}: only those items; prev = the previous one walked
                    # lookup: other facts by id, or by the end of an id (ignoreCase, where): {as.attribute}, {as._id}
                    # lookup:
                    #   - {as: job, kind: job, idSuffix: ".{%1$s}", ignoreCase: true}
                    # nodes / edges: what to write. Aim at ids logast writes (service:<name>, job:<svc>:<name>,
                    # table:<schema>.<name>) so they join the graph. Filters: {x | lower | trim | default:'y' | replace:'a':'b'
                    # | regex:'p' | before:'s' | after:'s'}. A template whose placeholder has no value is skipped, not half-written.
                    nodes:
                      - {id: "team-thing:{%1$s}", kind: team-thing, attrs: {name: "{%1$s}"}}
                    # edges:
                    #   - {from: "{job._id}", kind: runs, to: "team-thing:{%1$s}"}
                """.formatted(attr);
    }

    private static String commonPrefix(List<KnowledgeBase.Fact<Node>> nodes) {
        String p = nodes.getFirst().fact().id();
        for (KnowledgeBase.Fact<Node> n : nodes) {
            String id = n.fact().id();
            int i = 0;
            while (i < p.length() && i < id.length() && p.charAt(i) == id.charAt(i)) {
                i++;
            }
            p = p.substring(0, i);
        }
        int colon = p.lastIndexOf(':');
        return colon < 0 ? "" : p.substring(0, colon + 1);
    }

    private static String example(Object v) {
        if (v instanceof List<?> l) {
            return "a list of " + l.size() + (l.isEmpty() ? "" : ", e.g. " + clip(String.valueOf(l.getFirst())));
        }
        if (v instanceof Map<?, ?> m) {
            return "a map with " + m.keySet();
        }
        return clip(String.valueOf(v));
    }

    private static String clip(String s) {
        String one = s.replace('\n', ' ');
        return one.length() > 60 ? one.substring(0, 57) + "..." : one;
    }

    /** Attributes whose value is the end of another kind's node id: a lookup to that kind by idSuffix. */
    private static List<String> lookups(KnowledgeBase kb, String kind, Map<String, Object> attrs) {
        List<String> out = new ArrayList<>();
        for (var e : attrs.entrySet()) {
            if (!(e.getValue() instanceof String v) || v.length() < 3 || out.size() >= 5) {
                continue;
            }
            String lv = v.toLowerCase(Locale.ROOT);
            for (KnowledgeBase.Fact<Node> n : kb.nodes()) {
                String id = n.fact().id().toLowerCase(Locale.ROOT);
                if (n.fact().kind().equals(kind)) {
                    continue;
                }
                for (String sep : List.of(":", ".", "/")) {
                    if (id.endsWith(sep + lv)) {
                        out.add("- {as: " + e.getKey().replaceAll("[^A-Za-z0-9_]", "_") + ", kind: " + n.fact().kind() + ", idSuffix: \""
                                + sep + "{" + e.getKey() + "}\", ignoreCase: true}   # e.g. " + n.fact().id());
                        break;
                    }
                }
                if (out.size() > 0 && out.getLast().contains("{" + e.getKey() + "}")) {
                    break;
                }
            }
        }
        return out;
    }
}

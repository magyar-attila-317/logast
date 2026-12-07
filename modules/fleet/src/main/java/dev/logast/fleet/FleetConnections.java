package dev.logast.fleet;

import dev.logast.facts.Edge;
import dev.logast.facts.Node;
import dev.logast.fleet.FleetGraph;
import dev.logast.fleet.FleetReport;
import dev.logast.export.ServiceSurface;
import dev.logast.kb.Knowledge;
import dev.logast.kb.KnowledgeBase;
import dev.logast.kb.KnowledgeSeed;
import dev.logast.kb.Servers;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * #370: the servers a fleet's members connect to, per environment, for the Connections graph: from the fleet's
 * knowledge base ({@link Servers}), each line with what goes over it: a database's name and the tables the member reads
 * and writes, the topics it publishes and consumes in that environment (its scan's names, resolved with that
 * environment's deployments).
 */
public final class FleetConnections {
    private static final int MAX_NAMES = 12;

    private FleetConnections() {
    }

    public static FleetGraph.Connections of(Path fleetDir, List<FleetReport.Service> services) {
        Path kbDir = fleetDir.resolve("kb");
        if (!Files.isDirectory(kbDir)) {
            return FleetGraph.Connections.NONE;
        }
        KnowledgeBase kb;
        try {
            kb = KnowledgeBase.load(List.of(kbDir));
        } catch (RuntimeException e) {
            return FleetGraph.Connections.NONE;   // an unreadable knowledge base: the graph without servers
        }
        Map<String, FleetReport.Service> members = new LinkedHashMap<>();
        services.forEach(s -> members.put(s.name(), s));
        // #385: a service of a build in a subfolder is the member row <repo>/<folder>: by where its facts are
        Map<String, String> builds = new java.util.HashMap<>();
        for (KnowledgeBase.Fact<dev.logast.facts.Node> f : kb.nodes()) {
            if (f.fact().kind().equals("service") && f.header() != null && f.fact().evidence() != null) {
                String row = row(f.header().repo(), f.fact().evidence().file(), members);
                if (row != null) {
                    builds.put(f.fact().id().substring("service:".length()), row);
                }
            }
        }
        List<Servers.Use> all = kb.servers();
        List<Servers.Use> uses = all.stream().filter(u -> members.containsKey(node(u, members, builds))).toList();
        List<String> seeded = KnowledgeSeed.servers(kbDir.resolve("knowledge.yml"), all, kb.knowledge());   // #388
        if (!seeded.isEmpty()) {
            System.out.println("kb/knowledge.yml: " + seeded.size() + " server(s) added to name: " + String.join(", ", seeded));
        }
        Map<String, FleetGraph.Note> notes = new TreeMap<>();
        for (String member : members.keySet()) {
            String repo = member.contains("/") ? member.substring(0, member.indexOf('/')) : member;
            Knowledge.Note n = kb.knowledge().serviceNote(member);
            note(notes, "service:" + member, n != null ? n : kb.knowledge().serviceNote(repo));
        }
        all.forEach(u -> note(notes, u.id(), kb.knowledge().serverNote(u.server())));
        // #393: what logast could not discover about the members, for the report's Gaps view
        List<FleetGraph.Gap> gaps = new ArrayList<>();
        try {
            for (dev.logast.kb.Gaps.Gap g : dev.logast.kb.Gaps.of(kb)) {
                String member = members.containsKey(g.repo()) ? g.repo() : builds.getOrDefault(g.service(), g.service());
                if (members.containsKey(member)) {
                    gaps.add(new FleetGraph.Gap(g.id(), g.kind(), member, g.summary(), g.evidence()));
                }
            }
        } catch (RuntimeException e) {
            // facts the gap search cannot read: the report without gaps
        }
        if (uses.isEmpty()) {
            return new FleetGraph.Connections(Map.of(), Map.of(), notes, gaps);
        }
        Map<String, Set<String>> reads = new TreeMap<>();
        Map<String, Set<String>> writes = new TreeMap<>();
        for (KnowledgeBase.Fact<Edge> f : kb.allEdges()) {
            Edge e = f.fact();
            if (f.header() != null && e.to().startsWith("table:") && (e.kind().equals("reads") || e.kind().equals("writes"))) {
                String row = e.evidence() == null ? null : row(f.header().repo(), e.evidence().file(), members);
                (e.kind().equals("reads") ? reads : writes).computeIfAbsent(row != null ? row : f.header().repo(), k -> new TreeSet<>())
                        .add(e.to().substring("table:".length()));
            }
        }
        Map<String, Map<String, List<Map<String, String>>>> deployed = deployedEnv(kb);
        Map<String, List<FleetGraph.Connection>> byEnv = new LinkedHashMap<>();
        Map<String, Set<String>> serverInfo = new TreeMap<>();
        Servers.byEnvironment(uses).forEach((env, list) -> {
            List<FleetGraph.Connection> out = new ArrayList<>();
            for (Servers.Use u : list) {
                String member = node(u, members, builds);
                List<String> lines = new ArrayList<>();
                if (u.kind().equals("kafka")) {
                    List<Map<String, String>> envs = u.env() == null ? List.of(Map.of())
                            : deployed.getOrDefault(u.repo(), Map.of()).getOrDefault(u.env(), List.of(Map.of()));
                    ServiceSurface sf = members.get(member).surface();
                    Set<String> pub = new TreeSet<>();
                    Set<String> sub = new TreeSet<>();
                    if (sf != null) {
                        sf.calls().stream().filter(c -> c.kind().equals("kafka")).forEach(c -> envs.forEach(m -> pub.addAll(ServiceSurface.names(c.target(), m))));
                        sf.entries().stream().filter(c -> c.kind().equals("kafka")).forEach(c -> envs.forEach(m -> sub.addAll(ServiceSurface.names(c.target(), m))));
                    }
                    names(lines, "publishes", pub);
                    names(lines, "consumes", sub);
                } else if (!u.kind().equals(Servers.SFTP)) {
                    if (u.detail() != null) {
                        lines.add("database: " + u.detail());
                    }
                    names(lines, "reads", reads.getOrDefault(member, Set.of()));
                    names(lines, "writes", writes.getOrDefault(member, Set.of()));
                }
                lines.add("from " + u.key() + (u.via() != null ? " (" + u.via() + (u.env() == null ? "" : ", " + u.env()) + ")" : " (its configuration)"));
                out.add(new FleetGraph.Connection(member, u.id(), u.label(), u.kind(), lines));
                Set<String> info = serverInfo.computeIfAbsent(u.id(), k -> new LinkedHashSet<>(List.of(u.label(),
                        u.server().startsWith("unknown:") ? "the code connects to it, but no deployment value or configuration the facts hold gives its address"
                                : u.secret() ? "its deployment sets the address from a secret, or the value looked like a credential and the facts hid it"
                                : (u.kind().equals("kafka") ? "brokers: " : "address: ") + u.server())));
                info.add((u.env() == null ? "every environment" : u.env()) + ": " + member + (u.detail() != null ? " (" + u.detail() + ")" : ""));
            }
            byEnv.put(env, out);
        });
        Map<String, List<String>> servers = new TreeMap<>();
        serverInfo.forEach((k, v) -> servers.put(k, List.copyOf(v)));
        return new FleetGraph.Connections(byEnv, servers, notes, gaps);
    }

    private static void note(Map<String, FleetGraph.Note> notes, String id, Knowledge.Note n) {
        if (n != null) {
            notes.put(id, new FleetGraph.Note(n.name(), n.owner(), n.description(), n.external(), n.links()));
        }
    }

    /** The member a use belongs to: its repo's name, else (#385) its build's row, else its service's. */
    private static String node(Servers.Use u, Map<String, FleetReport.Service> members, Map<String, String> builds) {
        return members.containsKey(u.repo()) ? u.repo() : builds.getOrDefault(u.service(), u.service());
    }

    /** #385: the row {@code <repo>/<folder>} whose folder holds {@code file} (the deepest), when the repo has such rows. */
    public static String row(String repo, String file, Map<String, ?> members) {
        if (repo == null || file == null || members.containsKey(repo)) {
            return null;
        }
        String best = null;
        for (String k : members.keySet()) {
            if (k.startsWith(repo + "/") && file.startsWith(k.substring(repo.length() + 1) + "/")
                    && (best == null || k.length() > best.length())) {
                best = k;
            }
        }
        return best;
    }

    private static void names(List<String> lines, String what, Set<String> names) {
        if (names.isEmpty()) {
            return;
        }
        List<String> shown = names.stream().limit(MAX_NAMES).toList();
        lines.add(what + ": " + String.join(", ", shown) + (names.size() > MAX_NAMES ? " +" + (names.size() - MAX_NAMES) + " more" : ""));
    }

    /** The env vars of each repo's deployments by environment: repo → env → one map per workload. */
    private static Map<String, Map<String, List<Map<String, String>>>> deployedEnv(KnowledgeBase kb) {
        Map<String, Map<String, List<Map<String, String>>>> out = new TreeMap<>();
        for (KnowledgeBase.Fact<Node> f : kb.nodes()) {
            Node n = f.fact();
            if (f.header() != null && n.kind().equals("deployment") && n.env() != null && n.attrs().get("env") instanceof Map<?, ?> env) {
                Map<String, String> vars = new TreeMap<>();
                env.forEach((k, v) -> vars.put(String.valueOf(k), String.valueOf(v)));
                out.computeIfAbsent(f.header().repo(), k -> new TreeMap<>()).computeIfAbsent(n.env(), k -> new ArrayList<>()).add(vars);
            }
        }
        return out;
    }
}

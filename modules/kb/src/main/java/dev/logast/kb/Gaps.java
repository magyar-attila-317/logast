package dev.logast.kb;

import dev.logast.facts.Edge;
import dev.logast.facts.Node;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * #383: places where logast's own facts contradict each other, so a miss nobody pointed at becomes visible: a service
 * reads and writes tables but connects to no database; it publishes or consumes Kafka topics but no broker address is
 * known. Each is a gap {@code logast gap} can report, with the facts that show it.
 */
public final class Gaps {
    public static final String DATABASE = "database";
    public static final String KAFKA = "kafka";
    public static final List<String> KINDS = List.of(DATABASE, KAFKA);

    private Gaps() {
    }

    /**
     * @param id       {@code <kind>:<service>}, what {@code logast gap} takes
     * @param evidence what shows the service needs one: the tables it uses, the topics it uses
     */
    public record Gap(String id, String kind, String service, String repo, String summary, List<String> evidence) {
    }

    /** Every contradiction in the knowledge base, by id. */
    public static List<Gap> of(KnowledgeBase kb) {
        List<Servers.Use> uses = kb.servers();
        Map<String, String> services = services(kb);   // service → repo
        // a library or a test suite (no application entry point) runs in no deployment: no server to miss
        kb.nodes().stream().filter(f -> f.fact().kind().equals("service") && Boolean.TRUE.equals(f.fact().attrs().get("library")))
                .forEach(f -> services.remove(f.fact().id().substring("service:".length())));
        Map<String, Set<String>> tables = new TreeMap<>();
        Map<String, Set<String>> topics = new TreeMap<>();
        for (KnowledgeBase.Fact<Edge> f : kb.allEdges()) {
            Edge e = f.fact();
            if (f.header() == null) {
                continue;
            }
            String repo = f.header().repo();
            if (e.to().startsWith("table:") && (e.kind().equals("reads") || e.kind().equals("writes"))) {
                tables.computeIfAbsent(repo, k -> new TreeSet<>()).add(e.to().substring("table:".length()));
            } else if (e.to().startsWith("topic:") && (e.kind().equals("publishes") || e.kind().equals("consumes"))) {
                topics.computeIfAbsent(repo, k -> new TreeSet<>()).add(e.to().substring("topic:".length()));
            }
        }
        List<Gap> out = new ArrayList<>();
        services.forEach((service, repo) -> {
            Set<String> t = tables.getOrDefault(repo, Set.of());
            if (!t.isEmpty() && missing(uses, DATABASE, service)) {
                out.add(new Gap(DATABASE + ":" + service, DATABASE, service, repo,
                        "reads or writes " + t.size() + " table(s), but no database server is known for it",
                        List.of("tables: " + names(t))));
            }
            Set<String> k = topics.getOrDefault(repo, Set.of());
            if (!k.isEmpty() && missing(uses, KAFKA, service)) {
                out.add(new Gap(KAFKA + ":" + service, KAFKA, service, repo,
                        "publishes or consumes " + k.size() + " Kafka topic(s), but no broker address is known for it",
                        List.of("topics: " + names(k))));
            }
        });
        return out;
    }

    /**
     * True when no environment gives the service a server of this kind: none at all, or only one whose address no fact
     * gives ({@code unknown:}). A server named in a secret is known to exist: not missing.
     */
    public static boolean missing(List<Servers.Use> uses, String kind, String service) {
        return uses.stream().filter(u -> u.service().equals(service) && of(kind, u))
                .allMatch(u -> u.server().startsWith(Servers.UNKNOWN));
    }

    /**
     * The env vars of the workloads running the service, per environment, as {@link Servers} reads them: the workloads
     * identity links name, else those of the service's own repo. Several workloads in one environment: merged.
     */
    public static Map<String, Map<String, String>> deployedEnv(KnowledgeBase kb, String service) {
        String repo = services(kb).get(service);
        Set<String> linked = new TreeSet<>();
        kb.identityLinks().stream().filter(l -> l.service().equals("service:" + service)).forEach(l -> linked.add(l.workload()));
        Map<String, Map<String, String>> out = new TreeMap<>();
        for (KnowledgeBase.Fact<Node> f : kb.nodes()) {
            Node n = f.fact();
            if (!Identity.workload(n) || n.env() == null || f.header() == null || !(n.attrs().get("env") instanceof Map<?, ?> env)
                    || !(linked.isEmpty() ? f.header().repo().equals(repo) : linked.contains(n.id()))) {
                continue;
            }
            Map<String, String> vars = out.computeIfAbsent(n.env(), k -> new TreeMap<>());
            env.forEach((k, v) -> vars.putIfAbsent(String.valueOf(k), String.valueOf(v)));
        }
        return out;
    }

    /** Whether a use is a server of this kind: Kafka, or a database (any kind but Kafka and SFTP). */
    private static boolean of(String kind, Servers.Use u) {
        return kind.equals(KAFKA) ? u.kind().equals(KAFKA) : !u.kind().equals(KAFKA) && !u.kind().equals(Servers.SFTP);
    }

    /** What logast knows of the service's servers of this kind: each environment's, and the keys it read. */
    public static List<String> known(KnowledgeBase kb, String kind, String service) {
        List<String> out = new ArrayList<>();
        for (Servers.Use u : kb.servers()) {
            if (u.service().equals(service) && of(kind, u)) {
                out.add((u.env() == null ? "every environment" : u.env()) + ": " + u.label() + " (from " + u.key() + ")");
            }
        }
        for (KnowledgeBase.Fact<Node> f : kb.nodes()) {
            if (f.fact().id().equals("service:" + service) && f.fact().attrs().get("serverConfig") instanceof Map<?, ?> m) {
                m.keySet().stream().map(String::valueOf).filter(k -> kind.equals(KAFKA) ? Servers.KAFKA_KEYS.contains(k) || k.toLowerCase().contains("bootstrap")
                        : Servers.databaseKeys(f.fact()).contains(k)).forEach(k -> out.add("configuration key read: " + k));
            }
        }
        return out;
    }

    /**
     * The services no deployment is linked to (neither by an identity link nor in their own repo), so their deployment
     * env is unknown, and the workloads no service is linked to: the two sides of a {@code knowledge.yml}
     * {@code services:} alias a person can write.
     */
    /**
     * @param entries the {@code services:} entries of knowledge.yml that leave a service or a deployment unlinked: they
     *                name an unlinked service but no deployment, or an unlinked deployment but no service (an entry
     *                naming neither, such as a library's repo, is left out)
     */
    public record Unlinked(List<String> services, List<String> workloads, List<String> entries) {
    }

    public static Unlinked unlinked(KnowledgeBase kb) {
        Set<String> linkedServices = new TreeSet<>();
        Set<String> linkedWorkloads = new TreeSet<>();
        kb.identityLinks().forEach(l -> {
            linkedServices.add(l.service().substring("service:".length()));
            linkedWorkloads.add(l.workload());
        });
        Map<String, String> services = services(kb);
        Set<String> serviceRepos = new TreeSet<>(services.values());
        Set<String> reposWithDeployments = new TreeSet<>();
        Set<String> workloads = new TreeSet<>();
        Set<String> serviceNames = new TreeSet<>();
        Set<String> workloadNames = new TreeSet<>();
        for (KnowledgeBase.Fact<Node> f : kb.nodes()) {
            Node n = f.fact();
            if (n.kind().equals("service")) {
                serviceNames.add(n.id().substring("service:".length()));
                if (n.attrs().get("application") != null) {
                    serviceNames.add(String.valueOf(n.attrs().get("application")));
                }
                if (f.header() != null && f.header().repo() != null) {
                    serviceNames.add(f.header().repo());   // knowledge.yml may name a service by its repo
                }
            } else if (Identity.workload(n)) {
                workloadNames.addAll(Identity.names(n));
            }
            if (!Identity.workload(n) || f.header() == null) {
                continue;
            }
            reposWithDeployments.add(f.header().repo());
            if (!linkedWorkloads.contains(n.id()) && !serviceRepos.contains(f.header().repo())) {
                workloads.add(Identity.names(n).getLast());   // a subchart's jobs once, by the subchart
            }
        }
        List<String> unlinkedServices = services.entrySet().stream()
                .filter(e -> !linkedServices.contains(e.getKey()) && !reposWithDeployments.contains(e.getValue()))
                .map(Map.Entry::getKey).sorted().toList();
        List<String> entries = new java.util.ArrayList<>();
        kb.knowledge().serviceGroups().forEach((key, names) -> {
            List<String> service = names.stream().filter(unlinkedServices::contains).toList();
            List<String> workload = names.stream().filter(workloads::contains).toList();
            if (!service.isEmpty() && names.stream().noneMatch(workloadNames::contains)) {
                entries.add("\"" + key + "\" names the service " + String.join(", ", service) + ", but no deployment has any of its names");
            } else if (!workload.isEmpty() && names.stream().noneMatch(serviceNames::contains)) {
                entries.add("\"" + key + "\" names the deployment " + String.join(", ", workload) + ", but no service has any of its names");
            }
        });
        return new Unlinked(unlinkedServices, List.copyOf(workloads), entries);
    }

    /** The services of the knowledge base, each with its repo. */
    public static Map<String, String> services(KnowledgeBase kb) {
        Map<String, String> out = new LinkedHashMap<>();
        for (KnowledgeBase.Fact<Node> f : kb.nodes()) {
            if (f.fact().kind().equals("service") && f.header() != null) {
                out.putIfAbsent(f.fact().id().substring("service:".length()), f.header().repo());
            }
        }
        return out;
    }

    private static String names(Set<String> names) {
        List<String> shown = names.stream().limit(5).toList();
        return String.join(", ", shown) + (names.size() > 5 ? " +" + (names.size() - 5) + " more" : "");
    }
}

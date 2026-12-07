package dev.logast.kb;

import dev.logast.facts.Edge;
import dev.logast.facts.Header;
import dev.logast.facts.Node;
import dev.logast.facts.Provenance;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * #161: which deployments run which service's code. A service ({@code service:<name>}, with the {@code image} its build
 * pushes when the build says so) and a workload ({@code deployment:<name>} or a CronJob's {@code job:…}, which
 * {@code deploys} {@code image:<repository>}) are linked by the strongest rule that holds: the same image repository,
 * the folder a Compose service is built from holding the service's build (#392), the same name, the image's last path segment equal to the service's name, or the workload (or the umbrella subchart
 * it is rendered from) named like the repo of the service, when that repo holds no other service. A workload two services claim by the
 * same rule is left unlinked and reported as ambiguous.
 */
final class Identity {
    record Link(String service, String workload, String env, String via, double confidence, KnowledgeBase.Fact<Node> workloadFact) {
    }

    private Identity() {
    }

    /** Whether the node is something Kubernetes runs: a deployment (any pod workload) or a CronJob. */
    static boolean workload(Node n) {
        return n.kind().equals("deployment") || n.kind().equals("job") && "cronjob".equals(n.attrs().get("entrypoint"));
    }

    /** The names a workload goes by: its own, and the umbrella chart's subchart it is rendered from. */
    static List<String> names(Node n) {
        String name = n.id().substring(n.id().lastIndexOf(':') + 1);
        Object sub = n.attrs().get("subchart");
        return sub == null || sub.toString().equals(name) ? List.of(name) : List.of(name, sub.toString());
    }

    static final Header HEADER = Header.of("logast-identity", null, "derived", null);

    /** The links, and (as text) the workloads more than one service claims. */
    static Map.Entry<List<Link>, List<String>> links(List<KnowledgeBase.Fact<Node>> nodes, Map<String, List<KnowledgeBase.Fact<Edge>>> out,
                                                     Knowledge knowledge) {
        Map<String, Node> services = new LinkedHashMap<>();
        Map<String, String> repoOf = new HashMap<>();   // the service's repo, when the repo holds only that service
        Map<String, Integer> servicesIn = new HashMap<>();
        for (KnowledgeBase.Fact<Node> n : nodes) {
            if (n.fact().kind().equals("service") && n.header() != null && n.header().repo() != null
                    && !services.containsKey(n.fact().id())) {
                repoOf.put(n.fact().id(), n.header().repo());
                servicesIn.merge(n.header().repo(), 1, Integer::sum);
            }
            if (n.fact().kind().equals("service")) {
                services.putIfAbsent(n.fact().id(), n.fact());
            }
        }
        List<Link> links = new ArrayList<>();
        List<String> ambiguous = new ArrayList<>();
        for (KnowledgeBase.Fact<Node> w : nodes) {
            Node wn = w.fact();
            boolean workload = workload(wn);
            if (!workload) {
                continue;
            }
            List<String> images = out.getOrDefault(wn.id(), List.of()).stream()
                    .filter(e -> e.fact().kind().equals("deploys") && Objects.equals(e.fact().env(), wn.env()))
                    .map(e -> e.fact().to().substring("image:".length())).toList();
            List<String> names = names(wn);
            Map<String, List<String>> byRule = new LinkedHashMap<>();
            for (Node s : services.values()) {
                String svc = s.id().substring("service:".length());
                String built = s.attrs().get("image") == null ? null : dev.logast.facts.Images.split(String.valueOf(s.attrs().get("image")))[0];
                String rule = null;
                Object context = wn.attrs().get("buildContext");   // #392: a Compose service built from the service's folder
                String file = s.evidence() == null ? null : s.evidence().file();
                if (context != null && file != null && w.header() != null && w.header().repo() != null
                        && w.header().repo().equals(repoOf.get(s.id()))
                        && (context.toString().isEmpty() ? !file.contains("/") : file.startsWith(context + "/"))) {
                    rule = "build";
                } else if (built != null && images.contains(built)) {
                    rule = "image";
                } else if (names.stream().anyMatch(name -> knowledge.sameService(name, svc)
                        || s.attrs().get("application") != null && knowledge.sameService(name, String.valueOf(s.attrs().get("application")))
                        || repoOf.get(s.id()) != null && servicesIn.get(repoOf.get(s.id())) == 1 && knowledge.sameService(name, repoOf.get(s.id())))) {
                    // #163: knowledge.yml says the workload's name is another name of the service (by its name, its
                    // application's, or its repo's when the repo holds only it)
                    rule = "alias";
                } else if (names.contains(svc) || names.contains(String.valueOf(s.attrs().get("application")))) {
                    rule = "name";
                } else if (images.stream().anyMatch(i -> i.substring(i.lastIndexOf('/') + 1).equals(svc))) {
                    rule = "image-name";
                } else if (repoOf.get(s.id()) != null && servicesIn.get(repoOf.get(s.id())) == 1 && names.contains(repoOf.get(s.id()))) {
                    rule = "repo";   // the workload (or its subchart) is named like the service's repo, a repo of one service
                }
                if (rule != null) {
                    byRule.computeIfAbsent(rule, k -> new ArrayList<>()).add(s.id());
                }
            }
            for (String rule : List.of("build", "image", "alias", "name", "image-name", "repo")) {
                List<String> claim = byRule.get(rule);
                if (claim == null) {
                    continue;
                }
                if (claim.size() == 1) {
                    double confidence = switch (rule) {
                        case "build", "image" -> 0.95;
                        case "alias" -> 0.9;
                        case "name" -> 0.8;
                        case "image-name" -> 0.7;
                        default -> 0.65;
                    };
                    links.add(new Link(claim.getFirst(), wn.id(), wn.env(), rule, confidence, w));
                } else {
                    ambiguous.add(wn.id() + (wn.env() == null ? "" : " [" + wn.env() + "]") + ": " + String.join(", ", claim) + " (by " + rule + ")");
                }
                break;
            }
        }
        return Map.entry(links, ambiguous);
    }

    /**
     * #211: a workload that starts a service with a profile active ({@code SPRING_PROFILES_ACTIVE}) runs that service's job
     * for the profile ({@code job:<svc>:<profile>}, a startup entrypoint). The service is the one the workload is
     * linked to; when it is linked to none, the only service with a job for that profile.
     */
    static List<Map.Entry<Edge, KnowledgeBase.Fact<Node>>> profileRuns(List<KnowledgeBase.Fact<Node>> nodes, List<Link> links) {
        Map<String, List<String>> jobsByProfile = new HashMap<>();
        java.util.Set<String> jobIds = new java.util.HashSet<>();
        for (KnowledgeBase.Fact<Node> n : nodes) {
            Node j = n.fact();
            if (j.kind().equals("job") && "startup".equals(j.attrs().get("entrypoint")) && j.attrs().get("profile") != null) {
                jobsByProfile.computeIfAbsent(String.valueOf(j.attrs().get("profile")), k -> new ArrayList<>()).add(j.id());
                jobIds.add(j.id());
            }
        }
        List<Map.Entry<Edge, KnowledgeBase.Fact<Node>>> out = new ArrayList<>();
        if (jobIds.isEmpty()) {
            return out;
        }
        for (KnowledgeBase.Fact<Node> w : nodes) {
            Node wn = w.fact();
            boolean workload = workload(wn);
            if (!workload || !(wn.attrs().get("env") instanceof Map<?, ?> env) || env.get("SPRING_PROFILES_ACTIVE") == null) {
                continue;
            }
            List<String> services = links.stream().filter(l -> l.workload().equals(wn.id()) && Objects.equals(l.env(), wn.env()))
                    .map(Link::service).distinct().toList();
            java.util.Set<String> seen = new java.util.LinkedHashSet<>();
            for (String profile : String.valueOf(env.get("SPRING_PROFILES_ACTIVE")).split("\\s*,\\s*")) {
                String job = null;
                String via;
                double confidence;
                if (services.size() == 1) {
                    String candidate = "job:" + services.getFirst().substring("service:".length()) + ":" + profile.strip();
                    job = jobIds.contains(candidate) ? candidate : null;
                    via = "identity:profile";
                    confidence = 0.9;
                } else {
                    List<String> byName = jobsByProfile.getOrDefault(profile.strip(), List.of());
                    job = services.isEmpty() && byName.size() == 1 ? byName.getFirst() : null;
                    via = "identity:profile-name";
                    confidence = 0.7;
                }
                if (job != null && seen.add(job)) {
                    out.add(Map.entry(new Edge(wn.id(), "runs", job, wn.env(), Map.of("profile", profile.strip()), Provenance.INFERRED,
                            confidence, via, null, wn.evidence()), w));
                }
            }
        }
        return out;
    }

    /** The search fields that name the service a log line comes from, in the order they are tried. */
    private static final List<String> SERVICE_FIELDS = List.of("service", "service_name", "app", "application", "appname");

    /**
     * #348: an alert watches the service its search names: a field of its base search ({@code service="orders-service"})
     * equal to a service's name, its application name ({@code spring.application.name}) or the repo it is built from. Only
     * when exactly one service matches.
     */
    static List<Map.Entry<Edge, KnowledgeBase.Fact<Node>>> alertWatches(List<KnowledgeBase.Fact<Node>> nodes,
                                                                       Map<String, List<KnowledgeBase.Fact<Edge>>> out) {
        Map<String, java.util.Set<String>> byName = new HashMap<>();
        for (KnowledgeBase.Fact<Node> n : nodes) {
            Node s = n.fact();
            if (s.kind().equals("service")) {
                byName.computeIfAbsent(s.id().substring("service:".length()).toLowerCase(java.util.Locale.ROOT), k -> new java.util.TreeSet<>()).add(s.id());
                if (s.attrs().get("application") != null) {
                    byName.computeIfAbsent(String.valueOf(s.attrs().get("application")).toLowerCase(java.util.Locale.ROOT), k -> new java.util.TreeSet<>()).add(s.id());
                }
            } else if (s.kind().equals("repo")) {
                for (var e : out.getOrDefault(s.id(), List.of())) {
                    if (e.fact().kind().equals("has") && e.fact().to().startsWith("service:")) {
                        byName.computeIfAbsent(s.id().substring("repo:".length()).toLowerCase(java.util.Locale.ROOT), k -> new java.util.TreeSet<>()).add(e.fact().to());
                    }
                }
            }
        }
        List<Map.Entry<Edge, KnowledgeBase.Fact<Node>>> result = new ArrayList<>();
        for (KnowledgeBase.Fact<Node> n : nodes) {
            Node a = n.fact();
            if (!a.kind().equals("alert") || !(a.attrs().get("fields") instanceof Map<?, ?> fields)) {
                continue;
            }
            for (String f : SERVICE_FIELDS) {
                Object v = fields.get(f);
                java.util.Set<String> match = v == null ? null : byName.get(String.valueOf(v).toLowerCase(java.util.Locale.ROOT));
                if (match != null && match.size() == 1) {
                    result.add(Map.entry(new Edge(a.id(), "watches", match.iterator().next(), a.env(), Map.of("field", f + "=" + v),
                            Provenance.INFERRED, 0.85, "identity:alert-" + f, null, a.evidence()), n));
                    break;
                }
            }
        }
        return result;
    }

    static Edge edge(Link l) {
        return new Edge(l.service(), "deployed-as", l.workload(), l.env(), Map.of(), Provenance.INFERRED, l.confidence(),
                "identity:" + l.via(), null, l.workloadFact().fact().evidence());
    }

    static Map<String, Integer> counts(List<Link> links) {
        Map<String, Integer> out = new HashMap<>();
        links.forEach(l -> out.merge(l.via(), 1, Integer::sum));
        return out;
    }
}

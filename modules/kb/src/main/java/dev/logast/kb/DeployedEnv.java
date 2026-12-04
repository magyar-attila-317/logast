package dev.logast.kb;

import dev.logast.facts.Node;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/**
 * #365: a {@code @Scheduled} cron as each environment's deployment runs it. Spring reads the deployment's env vars before
 * any application*.yml, and the profiles {@code SPRING_PROFILES_ACTIVE} names (later wins) before the base config: a
 * key ({@code ${scheduler.summary.cron}}, or one its value reads such as {@code ${SCHEDULER_CRON:0 0 3 * * *}}) is
 * looked up in that order. An env var matches a key as written or in its relaxed form ({@code scheduler.summary-cron}
 * → {@code SCHEDULER_SUMMARYCRON}). Without {@code SPRING_PROFILES_ACTIVE}, the profile named like the environment.
 */
final class DeployedEnv {
    private static final int DEPTH = 5;

    /** #372: what a key resolves to when the deployment sets it from a secret (or the facts redacted its value). */
    static final String SECRET = "\u0000secret\u0000";

    private DeployedEnv() {
    }

    /**
     * The jobs whose cron a deployment resolves, with {@code cronByDeployment} (env → cron) added; the workloads of a
     * job's service are the linked ones, else the deployments from the job's repo. Workloads that disagree in an
     * environment leave it out.
     */
    static Map<String, Node> crons(List<KnowledgeBase.Fact<Node>> nodes, List<Identity.Link> links) {
        Map<String, Node> out = new TreeMap<>();
        for (KnowledgeBase.Fact<Node> f : nodes) {
            Node job = f.fact();
            if (!job.kind().equals("job") || !(job.attrs().get("cron") instanceof String cron) || !cron.contains("${")) {
                continue;
            }
            Map<?, ?> config = job.attrs().get("cronConfig") instanceof Map<?, ?> m ? m : Map.of();
            String[] parts = job.id().split(":", 3);
            String service = parts.length == 3 ? "service:" + parts[1] : null;
            Set<String> linked = new LinkedHashSet<>();
            links.stream().filter(l -> l.service().equals(service)).forEach(l -> linked.add(l.workload()));
            Map<String, Set<String>> byEnv = new TreeMap<>();
            for (KnowledgeBase.Fact<Node> w : nodes) {
                Node wn = w.fact();
                if (!wn.kind().equals("deployment") || wn.env() == null || !(wn.attrs().get("env") instanceof Map<?, ?> env)
                        || !(linked.isEmpty() ? Objects.equals(w.header().repo(), f.header().repo()) : linked.contains(wn.id()))) {
                    continue;
                }
                String resolved = resolve(cron, env, config, active(env, wn.env()));
                if (resolved != null && !resolved.contains(SECRET)) {
                    byEnv.computeIfAbsent(wn.env(), k -> new LinkedHashSet<>()).add(resolved);
                }
            }
            Map<String, String> byDeployment = new TreeMap<>();
            byEnv.forEach((env, values) -> {
                if (values.size() == 1) {
                    byDeployment.put(env, values.iterator().next());
                }
            });
            if (!byDeployment.isEmpty()) {
                Map<String, Object> attrs = new TreeMap<>(job.attrs());
                attrs.put("cronByDeployment", byDeployment);
                out.put(job.id() + "\u0000" + job.env(), new Node(job.id(), job.kind(), job.env(), attrs, job.evidence()));
            }
        }
        return out;
    }

    /** The profiles the deployment activates, in order; without SPRING_PROFILES_ACTIVE the environment's name. */
    static List<String> active(Map<?, ?> env, String envName) {
        Object p = env.get("SPRING_PROFILES_ACTIVE");
        if (p == null || String.valueOf(p).contains(":")) {   // unset, or a reference (configmap:…) not resolved
            return List.of(envName);
        }
        return java.util.Arrays.stream(String.valueOf(p).split(",")).map(String::strip).filter(x -> !x.isEmpty()).toList();
    }

    /** The text with every placeholder resolved (env var, active profiles, base, default); null when one stays open. */
    static String resolve(String text, Map<?, ?> env, Map<?, ?> config, List<String> profiles) {
        return resolve(text, env, config, profiles, 0);
    }

    private static String resolve(String text, Map<?, ?> env, Map<?, ?> config, List<String> profiles, int depth) {
        StringBuilder sb = new StringBuilder();
        int i = 0;
        while (i < text.length()) {
            int open = text.indexOf("${", i);
            if (open < 0) {
                sb.append(text, i, text.length());
                break;
            }
            sb.append(text, i, open);
            int close = -1;
            int colon = -1;
            int nesting = 0;
            for (int k = open + 2; k < text.length() && close < 0; k++) {   // ${key:default}, the default may hold ${…}
                char ch = text.charAt(k);
                if (ch == '$' && k + 1 < text.length() && text.charAt(k + 1) == '{') {
                    nesting++;
                    k++;
                } else if (ch == '}') {
                    if (nesting == 0) {
                        close = k;
                    } else {
                        nesting--;
                    }
                } else if (ch == ':' && nesting == 0 && colon < 0) {
                    colon = k;
                }
            }
            if (close < 0) {
                return null;
            }
            String key = text.substring(open + 2, colon > 0 ? colon : close).strip();
            String value = lookup(key, env, config, profiles);
            if (value == null && colon > 0) {
                value = text.substring(colon + 1, close);
            }
            if (value != null && value.contains("${")) {
                value = depth < DEPTH ? resolve(value, env, config, profiles, depth + 1) : null;
            }
            if (value == null) {
                return null;
            }
            sb.append(value);
            i = close + 1;
        }
        return sb.toString();
    }

    private static String lookup(String key, Map<?, ?> env, Map<?, ?> config, List<String> profiles) {
        Object v = env.get(key);
        if (v == null) {
            v = env.get(relaxed(key));
        }
        if (v == null) {
            v = env.get(legacy(key));   // #372: SPRING_KAFKA_BOOTSTRAP_SERVERS for spring.kafka.bootstrap-servers
        }
        if (v != null) {
            String s = String.valueOf(v);
            if (s.startsWith("secret:") || s.startsWith("k8s-secret:") || s.startsWith("<redacted")) {
                return SECRET;   // #372: set, from a secret: neither the configuration's value nor a known one
            }
            return s.startsWith("configmap:") || s.startsWith("field:") ? null : s;
        }
        if (config.get(key) instanceof Map<?, ?> values) {
            for (int i = profiles.size() - 1; i >= 0; i--) {
                if (values.get(profiles.get(i)) != null) {
                    return String.valueOf(values.get(profiles.get(i)));
                }
            }
            if (values.get("base") != null) {
                return String.valueOf(values.get("base"));
            }
        }
        return null;
    }

    /** Spring's other env var form of a property (SystemEnvironmentPropertyMapper): dots and dashes to underscores. */
    static String legacy(String key) {
        return key.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT);
    }

    /** Spring's env var form of a property: dots to underscores, dashes dropped, upper case. */
    static String relaxed(String key) {
        return key.replace('.', '_').replace("-", "").toUpperCase(Locale.ROOT);
    }
}

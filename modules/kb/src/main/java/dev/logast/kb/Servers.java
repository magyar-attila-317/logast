package dev.logast.kb;

import dev.logast.facts.Node;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #370: the servers each service connects to (a database, a Kafka cluster), per environment: the Spring Boot keys that
 * name them ({@code spring.datasource.url}, {@code spring.kafka.bootstrap-servers}, …) resolved as the deployment runs
 * the service ({@link DeployedEnv}: its env vars, then the profiles {@code SPRING_PROFILES_ACTIVE} names, then the
 * base config), then read as a server: a JDBC/R2DBC URL's host and port (its database as a detail), a Kafka bootstrap
 * list. A service no deployment runs is read from its configuration alone ({@code env} null).
 */
public final class Servers {
    /** The keys, as the Java facts' {@code serverConfig} carries them. */
    public static final String SFTP = "sftp";
    static final List<String> DATABASE_KEYS = List.of("spring.datasource.url", "spring.r2dbc.url");
    static final List<String> KAFKA_KEYS = List.of("spring.kafka.bootstrap-servers", "spring.kafka.producer.bootstrap-servers",
            "spring.kafka.consumer.bootstrap-servers");

    /** #375: a host on the machine itself. */
    private static final Pattern LOCAL = Pattern.compile("localhost|127(?:\\.\\d+){3}|0\\.0\\.0\\.0|\\[?::1]?|host\\.docker\\.internal");
    private static final Pattern JDBC = Pattern.compile(
            "^(?:jdbc|r2dbc)(?::pool)?:([a-z0-9]+)(?::[a-z]+)*:(?://|@//|@)?([^/:;?,@]+)(?::(\\d+))?([/;:][^?]*)?.*$");
    /** #386: a database URL as Node drivers and TypeORM take it: {@code postgres://user:pass@host:5432/db}. */
    private static final Pattern URL = Pattern.compile(
            "^(postgres|postgresql|mysql|mariadb|mssql|sqlserver|oracle)://(?:[^@/]*@)?([^/:;?,@]+)(?::(\\d+))?(/[^?]*)?.*$", Pattern.CASE_INSENSITIVE);
    private static final Map<String, String> DATABASE_KIND = Map.of("postgresql", "postgres", "postgres", "postgres", "mysql", "mysql",
            "mariadb", "mariadb", "sqlserver", "sqlserver", "mssql", "sqlserver", "oracle", "oracle", "db2", "db2");
    private static final Map<String, String> DEFAULT_PORT = Map.of("postgres", "5432", "mysql", "3306", "mariadb", "3306",
            "sqlserver", "1433", "oracle", "1521", "db2", "50000");

    /** #372: the server id of one named in a secret, followed by the service. */
    static final String SECRET = "secret:";
    /** #376: the server id of one the code connects to whose address no fact gives, followed by the service. */
    static final String UNKNOWN = "unknown:";

    private Servers() {
    }

    /**
     * A service's connection to a server in an environment.
     *
     * @param kind   postgres, mysql, … or kafka
     * @param server the server as one id: {@code host:port} of a database, the sorted bootstrap list of a Kafka cluster
     * @param detail the database (or schema) a JDBC URL names; null for Kafka and when it names none
     * @param key    the property that names it
     * @param via    the workload whose env decided it; null when read from the configuration alone
     */
    public record Use(String service, String repo, String env, String kind, String server, String detail, String key, String via) {
        /** #372: the deployment names the server in a secret: its address is not in the facts. */
        public boolean secret() {
            return server.startsWith(SECRET) || server.startsWith(UNKNOWN);
        }

        /** The server's id across the fleet: {@code kind:server}. */
        public String id() {
            return kind + ":" + server;
        }

        /** The server as a box reads it: a Kafka cluster's first broker and how many more. */
        public String label() {
            if (server.startsWith(UNKNOWN)) {
                return kind + " (address not known: " + service + ")";
            }
            if (secret()) {
                return kind + " (address hidden: " + service + ")";
            }
            if (!kind.equals("kafka")) {
                return kind + " " + server;
            }
            String[] brokers = server.split(",");
            return "kafka " + brokers[0] + (brokers.length > 1 ? " +" + (brokers.length - 1) : "");
        }
    }

    static List<Use> uses(List<KnowledgeBase.Fact<Node>> nodes, List<Identity.Link> links) {
        Set<Use> out = new LinkedHashSet<>();
        Set<String> claimed = new java.util.HashSet<>();   // #392: a workload linked to one service runs no other of its repo
        links.forEach(l -> claimed.add(l.workload()));
        for (KnowledgeBase.Fact<Node> f : nodes) {
            Node svc = f.fact();
            if (!svc.kind().equals("service") || Boolean.TRUE.equals(svc.attrs().get("library"))) {   // a library runs nowhere
                continue;
            }
            Map<?, ?> config = svc.attrs().get("serverConfig") instanceof Map<?, ?> m ? m : Map.of();
            String name = svc.id().substring("service:".length());
            Set<String> linked = new LinkedHashSet<>();
            links.stream().filter(l -> l.service().equals(svc.id())).forEach(l -> linked.add(l.workload()));
            boolean deployed = false;
            for (KnowledgeBase.Fact<Node> w : nodes) {
                Node wn = w.fact();
                if (!Identity.workload(wn) || wn.env() == null || !(wn.attrs().get("env") instanceof Map<?, ?> env)
                        || !(linked.isEmpty() ? Objects.equals(w.header().repo(), f.header().repo()) && !claimed.contains(wn.id())
                        : linked.contains(wn.id()))) {
                    continue;
                }
                deployed = true;
                boolean secretEnv = wn.attrs().get("envFrom") instanceof List<?> from && from.stream().anyMatch(x -> String.valueOf(x).startsWith("k8s-secret:"));
                read(name, f.header().repo(), wn.env(), env, config, bootstrap(svc), databaseKeys(svc), sftpHosts(svc), DeployedEnv.active(env, wn.env()), wn.id(), secretEnv, out);
            }
            if (!deployed && (!config.isEmpty() || !bootstrap(svc).isEmpty() || !sftpHosts(svc).isEmpty())) {
                read(name, f.header().repo(), null, Map.of(), config, bootstrap(svc), databaseKeys(svc), sftpHosts(svc), List.of(), null, false, out);
            }
        }
        return List.copyOf(out);
    }

    /** Spring Boot's datasource keys, then those of the datasources the service's code binds itself. */
    static List<String> databaseKeys(Node svc) {
        List<String> out = new ArrayList<>(DATABASE_KEYS);
        if (svc.attrs().get("datasourceKeys") instanceof List<?> l) {
            l.forEach(k -> out.add(String.valueOf(k)));
        }
        return out;
    }

    /** The SFTP servers the service's code opens sessions to, as templates. */
    private static List<String> sftpHosts(Node svc) {
        return svc.attrs().get("sftpHosts") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }

    /** #374: the brokers the service's code configures itself, as templates. */
    private static List<String> bootstrap(Node svc) {
        return svc.attrs().get("kafkaBootstrap") instanceof List<?> l ? l.stream().map(String::valueOf).toList() : List.of();
    }

    private static void read(String service, String repo, String env, Map<?, ?> vars, Map<?, ?> config, List<String> bootstrap,
                             List<String> databaseKeys, List<String> sftp, List<String> profiles, String via, boolean secretEnv, Set<Use> out) {
        Set<String> databases = new LinkedHashSet<>();   // a service may use several (each datasource it binds), each once
        for (String key : databaseKeys) {
            String url = DeployedEnv.resolve("${" + key + "}", vars, config, profiles);
            if (url != null && url.contains(DeployedEnv.SECRET)) {   // #372: a server no fact may show: one box per service
                if (databases.add(SECRET)) {
                    out.add(new Use(service, repo, env, "database", SECRET + service, null, key, via));
                }
                continue;
            }
            String[] db = url == null ? null : database(url);
            if (db != null && databases.add(db[0] + ":" + db[1] + "/" + db[2])) {
                out.add(new Use(service, repo, env, db[0], db[1], db[2], key, via));
            }
        }
        Set<String> clusters = new LinkedHashSet<>();
        List<String> texts = new ArrayList<>(KAFKA_KEYS.stream().map(k -> "${" + k + "}").toList());
        texts.addAll(bootstrap);
        for (String text : texts) {
            String key = text.startsWith("${") && text.indexOf('}') == text.length() - 1 && KAFKA_KEYS.contains(text.substring(2, text.length() - 1))
                    ? text.substring(2, text.length() - 1) : text.replaceAll("^\\$\\{([^}:]+).*$", "$1") + " (the code's bootstrap.servers)";
            String list = DeployedEnv.resolve(text, vars, config, profiles);
            String cluster = list == null ? null : list.contains(DeployedEnv.SECRET) ? SECRET + service : kafka(list);
            if (cluster != null && clusters.add(cluster)) {
                out.add(new Use(service, repo, env, "kafka", cluster, null, key, via));
            }
        }
        if (clusters.isEmpty() && !bootstrap.isEmpty()) {
            // #376: the code connects to Kafka, but no value of its brokers is known here: from the deployment's secret
            // (envFrom secretRef), or set where the facts do not reach; still an edge, to a box of its own
            String key = bootstrap.getFirst().replaceAll("^\\$\\{([^}:]+).*$", "$1") + " (the code's bootstrap.servers)";
            out.add(new Use(service, repo, env, "kafka", (secretEnv ? SECRET : UNKNOWN) + service, null, key, via));
        }
        Set<String> hosts = new LinkedHashSet<>();
        for (String text : sftp) {
            String key = text.replaceAll("^\\$\\{([^}:]+).*$", "$1");
            String value = DeployedEnv.resolve(text, vars, config, profiles);
            String host = value == null || value.isBlank() || value.contains("${") ? null
                    : value.contains(DeployedEnv.SECRET) ? SECRET + service : host(value);
            if (host != null && hosts.add(host)) {
                out.add(new Use(service, repo, env, SFTP, host, null, key, via));
            }
        }
        if (hosts.isEmpty() && !sftp.isEmpty()) {   // the code opens SFTP sessions, but no value of the host is known here
            String key = sftp.getFirst().replaceAll("^\\$\\{([^}:]+).*$", "$1");
            out.add(new Use(service, repo, env, SFTP, (secretEnv ? SECRET : UNKNOWN) + service, null, key, via));
        }
    }

    /** An SFTP host as a server id: without a scheme, user or path, lower case; null for a local one. */
    static String host(String value) {
        String h = value.strip().replaceFirst("^[A-Za-z][A-Za-z0-9+.-]*://", "").replaceFirst("^[^@/]*@", "")
                .replaceFirst("/.*$", "").toLowerCase(Locale.ROOT);
        return h.isEmpty() || LOCAL.matcher(h.replaceFirst(":\\d+$", "")).matches() ? null : h;
    }

    /** {kind, host:port, database} of a JDBC or R2DBC URL; null for an embedded or unknown one (h2, hsqldb, …). */
    static String[] database(String url) {
        Matcher m = JDBC.matcher(url.strip());
        if (!m.matches()) {
            m = URL.matcher(url.strip());
            if (!m.matches()) {
                return null;
            }
        }
        String kind = DATABASE_KIND.get(m.group(1).toLowerCase(Locale.ROOT));
        if (kind == null) {
            return null;
        }
        String host = m.group(2).toLowerCase(Locale.ROOT);
        if (LOCAL.matcher(host).matches()) {
            return null;   // #375: a local default (a developer's machine), no server of an environment
        }
        String port = m.group(3) != null ? m.group(3) : DEFAULT_PORT.get(kind);
        String rest = m.group(4);
        String db = null;
        Matcher name = Pattern.compile("(?i)databaseName=([^;]+)").matcher(url);
        if (name.find()) {
            db = name.group(1);
        } else if (rest != null && rest.length() > 1 && (rest.startsWith("/") || rest.startsWith(":"))) {
            db = rest.substring(1).split("[;?/]")[0];
        }
        return new String[]{kind, host + ":" + port, db == null || db.isBlank() ? null : db};
    }

    /** A Kafka bootstrap list as one cluster id: its brokers without a protocol, sorted; null when empty. */
    static String kafka(String list) {
        List<String> brokers = Arrays.stream(list.split(",")).map(String::strip).map(b -> b.replaceFirst("^[A-Za-z_]+://", ""))
                .filter(b -> !b.isEmpty()).map(b -> b.toLowerCase(Locale.ROOT))
                .filter(b -> !LOCAL.matcher(b.replaceFirst(":\\d+$", "")).matches()).distinct().sorted().toList();   // #375
        return brokers.isEmpty() ? null : String.join(",", brokers);
    }

    /** The environments the uses name, in order: prod first, then the rest by name; "every" for a use with none. */
    public static List<String> environments(List<Use> uses) {
        Set<String> envs = new java.util.TreeSet<>();
        uses.forEach(u -> envs.add(u.env() == null ? "" : u.env()));
        List<String> out = new ArrayList<>(envs);
        out.remove("");
        out.sort((a, b) -> a.equals("prod") ? -1 : b.equals("prod") ? 1 : a.compareTo(b));
        return out;
    }

    /** The uses by environment: a use without one counts in every environment. */
    public static Map<String, List<Use>> byEnvironment(List<Use> uses) {
        Map<String, List<Use>> out = new LinkedHashMap<>();
        List<String> envs = environments(uses);
        if (envs.isEmpty()) {
            out.put("", List.copyOf(uses));
            return out;
        }
        for (String env : envs) {
            out.put(env, uses.stream().filter(u -> u.env() == null || u.env().equals(env)).toList());
        }
        return out;
    }
}

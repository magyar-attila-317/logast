package dev.logast.export;

import dev.logast.Analysis;
import dev.logast.facts.Edge;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;
import dev.logast.fleet.NamedFleet;
import dev.logast.fleet.ServiceSurface;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.orders.ScanResult;
import dev.logast.parse.Pos;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.J;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #153: the facts logast's analysis already has about one service, for a knowledge base across repos (docs/facts.md):
 * the service, its entrypoints (endpoints, listeners, jobs), the calls it makes and which entrypoints reach them, the
 * topics and queues it publishes to and consumes, its {@code @Profile} beans, the config keys it reads, Quartz jobs and
 * the libraries on its classpath. Nothing here is new analysis: it is the scan's own model, written out.
 */
public final class JavaExtractor implements Extractor {
    public static final String ID = "java";

    private static final Pattern QUOTED = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"");
    /** Gradle's cache: .../files-2.1/group/artifact/version/hash/file.jar */
    private static final Pattern GRADLE_JAR = Pattern.compile(".*/files-2\\.1/([^/]+)/([^/]+)/([^/]+)/[^/]+/[^/]+\\.jar$");
    /** A Maven repository: .../repository/g/r/o/u/p/artifact/version/artifact-version*.jar */
    private static final Pattern MAVEN_JAR = Pattern.compile(".*/repository/(.+)/([^/]+)/([^/]+)/\\2-\\3[^/]*\\.jar$");

    private final Analysis a;
    private final ScanResult scan;
    private final List<Path> classpath;
    /** A job the call graph has no entrypoint for (#211: a profile's startup job; #220: a Quartz job), to the keys of the methods it reaches. */
    private final Map<String, Set<String>> profileJobs = new LinkedHashMap<>();

    /** #255: also the code's structure (classes, methods, resolved calls, what each entrypoint reaches). */
    private boolean codeLevel;
    /** #255: what protects each outgoing call. */
    private CallProtection protection;

    public JavaExtractor withCodeLevel(boolean on) {
        this.codeLevel = on;
        return this;
    }

    public JavaExtractor(Analysis a, ScanResult scan, List<Path> classpath) {
        this.a = a;
        this.scan = scan;
        this.classpath = classpath == null ? List.of() : classpath;
    }

    @Override
    public String id() {
        return ID;
    }

    /** The service's name: its {@code spring.application.name}, else the folder's. */
    public static String serviceName(Path root, ServiceSurface surface) {
        return surface.application() != null ? surface.application() : NamedFleet.serviceName(root);
    }

    @Override
    public void extract(Path root, FactSink out) {
        this.root = root;
        Sorted sink = new Sorted();
        ServiceSurface surface = ServiceSurface.of(a, scan);
        String svc = serviceName(root, surface);
        String service = "service:" + svc;
        String buildFile = buildFile(root);

        Map<String, Object> attrs = new TreeMap<>();
        if (surface.application() != null) {
            attrs.put("application", surface.application());
        }
        if (a.appPackage != null) {
            attrs.put("package", a.appPackage);
        }
        if (!runnable(a)) {
            attrs.put("library", true);   // no application entry point: shared code or a test suite, no running service
        }
        Map<String, String> libraries = libraries();
        String image = builtImage(root);
        if (image != null) {
            attrs.put("image", image);   // #161: what links the code to its deployments
        }
        String boot = libraries.get("org.springframework.boot:spring-boot");
        if (boot != null) {
            attrs.put("springBoot", boot);
        }
        // #370: what the service connects to (databases, Kafka): each key's value per config source, resolved per environment
        // #374: brokers the code configures itself (put(BOOTSTRAP_SERVERS_CONFIG, …)), as templates the deployment fills
        List<String> bootstrap = new ArrayList<>(ServiceSurface.kafkaBootstrap(a, scan));
        kafkaPropertiesKeys(a).stream().map(k -> "${" + k + "}").filter(t -> !bootstrap.contains(t)).forEach(bootstrap::add);
        if (!bootstrap.isEmpty()) {
            attrs.put("kafkaBootstrap", bootstrap);
        }
        List<String> datasources = new ArrayList<>(datasourceKeys(a));
        configDatasourceKeys(root).stream().filter(k -> !datasources.contains(k)).forEach(datasources::add);
        // #391: a URL the code hands to HikariConfig.setJdbcUrl or DataSourceBuilder.url: the key it comes from
        for (String t : ServiceSurface.datasourceUrls(a, scan)) {
            java.util.regex.Matcher key = java.util.regex.Pattern.compile("^\\$\\{([^}:]+)(?::[^}]*)?}$").matcher(t.strip());
            if (key.matches() && !datasources.contains(key.group(1)) && !SERVER_KEYS.contains(key.group(1))) {
                datasources.add(key.group(1));
            }
        }
        if (!datasources.isEmpty()) {
            attrs.put("datasourceKeys", datasources);
        }
        List<String> serverTexts = new ArrayList<>(SERVER_KEYS.stream().map(k -> "${" + k + "}").toList());
        datasources.forEach(k -> serverTexts.add("${" + k + "}"));
        serverTexts.addAll(bootstrap);
        // the SFTP servers the code opens sessions to, as templates the deployment fills
        List<String> sftp = ServiceSurface.sftpHosts(a, scan);
        if (!sftp.isEmpty()) {
            attrs.put("sftpHosts", sftp);
            serverTexts.addAll(sftp);
        }
        Map<String, Map<String, String>> servers = configChain(String.join(" ", serverTexts));
        if (!servers.isEmpty()) {
            attrs.put("serverConfig", servers);
        }
        sink.node(Node.of("service", svc, attrs, Evidence.at(buildFile, null)));

        Map<MethodInfo, List<String>> entryIds = entrypoints(svc, service, surface, sink);
        protection = new CallProtection(a, boot);
        calls(svc, service, surface, entryIds, sink);
        beans(svc, entryIds, sink);
        properties(svc, sink);
        constants(svc, sink);
        tables(svc, service, entryIds, sink);
        files(svc, service, entryIds, sink);
        if (codeLevel) {
            Map<String, Set<String>> reach = new TreeMap<>();
            entryIds.forEach((m, ids) -> {
                Set<String> keys = reach(List.of(m));
                ids.forEach(id -> reach.computeIfAbsent(id, k -> new java.util.TreeSet<>()).addAll(keys));
            });
            profileJobs.forEach((id, keys) -> reach.computeIfAbsent(id, k -> new java.util.TreeSet<>())
                    .addAll(reach(keys.stream().map(a.index::method).filter(java.util.Objects::nonNull).toList())));
            new CodeStructure(a, svc).extract(reach, sink);
        }
        libraries.forEach((ga, version) -> {
            sink.node(Node.of("library", ga, Map.of("version", version), Evidence.at(buildFile, null)));
            sink.edge(Edge.extracted(service, "depends-on", "library:" + ga, Map.of("version", version), Evidence.at(buildFile, null)));
        });
        sink.flush(out);
    }

    // ---- entrypoints --------------------------------------------------------------------------------------------------

    private Map<MethodInfo, List<String>> entrypoints(String svc, String service, ServiceSurface surface, Sorted sink) {
        Map<MethodInfo, List<String>> ids = new LinkedHashMap<>();
        Map<String, List<ServiceSurface.Entry>> messaging = new LinkedHashMap<>();
        for (ServiceSurface.Entry e : surface.entries()) {
            if (!e.kind().equals("http")) {
                // #366: a topic an env var sets is its default here (the fleet resolves it per environment), else left out
                for (String t : ServiceSurface.names(e.target(), Map.of())) {   // #368: a split's parts
                    messaging.computeIfAbsent(e.file() + ":" + e.line(), k -> new ArrayList<>())
                            .add(new ServiceSurface.Entry(e.kind(), e.verb(), t, e.label(), e.method(), e.file(), e.line(), e.breaks()));
                }
            }
        }
        for (Entrypoint ep : a.entrypoints) {
            MethodInfo m = ep.method();
            Evidence at = Evidence.at(m.file().relPath(), line(m.line()));
            String kind = ep.kind().name().toLowerCase(Locale.ROOT);
            List<String> mine = ids.computeIfAbsent(m, k -> new ArrayList<>());
            switch (ep.kind()) {
                case HTTP -> {
                    for (String label : ep.labels()) {
                        String[] vp = label.split(" ", 2);
                        Map<String, Object> at2 = base(kind, m, ep);
                        if (vp.length == 2) {
                            at2.put("method", vp[0]);
                            at2.put("path", vp[1]);
                        } else {
                            at2.put("path", label);
                        }
                        Node n = Node.of("endpoint", svc + ":" + label, at2, at);
                        sink.node(n);
                        sink.edge(Edge.extracted(service, "has", n.id(), null, at));
                        mine.add(n.id());
                    }
                }
                case KAFKA, RABBIT, JMS -> {
                    List<ServiceSurface.Entry> dests = messaging.getOrDefault(m.file().relPath() + ":" + m.line(), List.of());
                    for (ServiceSurface.Entry e : dests) {
                        Map<String, Object> at2 = base(kind, m, ep);
                        at2.put("destination", e.target());
                        Node n = Node.of("listener", svc + ":" + kind + " " + e.target(), at2, at);
                        sink.node(n);
                        sink.edge(Edge.extracted(service, "has", n.id(), null, at));
                        sink.edge(Edge.extracted(n.id(), "consumes", destination(kind, e.target()), null, at));
                        mine.add(n.id());
                    }
                    if (dests.isEmpty()) {   // a destination logast could not read: the listener still exists
                        Node n = Node.of("listener", svc + ":" + kind + " " + m.label(), base(kind, m, ep), at);
                        sink.node(n);
                        sink.edge(Edge.extracted(service, "has", n.id(), null, at));
                        mine.add(n.id());
                    }
                }
                case SCHEDULED, BATCH, STEP, ITEM, MAIN -> {
                    Map<String, Object> at2 = base(kind, m, ep);
                    schedule(m, at2);
                    Node n = Node.of("job", svc + ":" + m.label(), at2, at);
                    sink.node(n);
                    sink.edge(Edge.extracted(service, "has", n.id(), null, at));
                    mine.add(n.id());
                }
                default -> {
                    Node n = Node.of("listener", svc + ":" + kind + " " + ep.label(), base(kind, m, ep), at);
                    sink.node(n);
                    sink.edge(Edge.extracted(service, "has", n.id(), null, at));
                    mine.add(n.id());
                }
            }
        }
        quartz(svc, service, sink, ids);
        startupJobs(svc, service, sink);
        return ids;
    }

    /** Profiles that name an environment, not a job: beans chosen by them are not #211 jobs. */
    private static final Set<String> ENVIRONMENTS = Set.of("default", "local", "dev", "development", "test", "testing", "it",
            "integration", "qa", "uat", "stage", "staging", "preprod", "prod", "production", "docker", "k8s", "kubernetes", "cloud");
    private static final Set<String> STARTUP_EVENTS = Set.of("ApplicationReadyEvent", "ApplicationStartedEvent", "ContextRefreshedEvent");

    /** An entrypoint that runs once when the application starts: a runner, or a listener of a startup event. */
    private static boolean startup(Entrypoint ep) {
        return ep.kind() == Entrypoint.Kind.BATCH
                || ep.kind() == Entrypoint.Kind.EVENT && STARTUP_EVENTS.stream().anyMatch(e -> ep.label().contains(e));
    }

    /**
     * #211: a service whose startup code runs one of several {@code @Profile} beans of a common type (one job per
     * container start, the active profile choosing it): each profile is a job, with what its bean's own methods reach.
     */
    private void startupJobs(String svc, String service, Sorted sink) {
        for (Entrypoint ep : a.entrypoints) {
            if (!startup(ep)) {
                continue;
            }
            Set<String> reached = a.paths.reachableFrom(ep);
            Map<String, List<ClassInfo>> byType = new TreeMap<>();
            for (ClassInfo c : a.index.classes()) {
                if (c.isInterface() || profiles(c).isEmpty()
                        || a.index.methodsOf(c.fqn()).stream().noneMatch(m -> reached.contains(m.key()))) {
                    continue;
                }
                for (ClassInfo sup : a.index.sourceSupertypes(c)) {
                    byType.computeIfAbsent(sup.fqn(), k -> new ArrayList<>()).add(c);
                }
            }
            for (List<ClassInfo> impls : byType.values()) {
                if (impls.size() < 2) {
                    continue;
                }
                for (ClassInfo c : impls) {
                    // only one profile is active per run: what the base class's calls reach in a sibling is not this job's
                    Set<String> siblings = new java.util.HashSet<>();
                    Set<String> own = new java.util.HashSet<>();
                    a.index.sourceSupertypes(c).forEach(x -> own.add(x.fqn()));
                    impls.stream().filter(x -> x != c && !own.contains(x.fqn())).forEach(x -> siblings.add(x.fqn()));
                    Set<String> keys = reach(a.index.methodsOf(c.fqn()), siblings);
                    // a subclass that is itself a startup listener is its job's handler, not the listener that found the group
                    Entrypoint handler = a.entrypoints.stream().filter(e -> startup(e) && e.method().owner().fqn().equals(c.fqn()))
                            .findFirst().orElse(ep);
                    for (String p : profiles(c)) {
                        if (p.startsWith("!") || ENVIRONMENTS.contains(p.toLowerCase(Locale.ROOT))) {
                            continue;
                        }
                        String id = "job:" + svc + ":" + p;
                        if (profileJobs.containsKey(id)) {
                            profileJobs.get(id).addAll(keys);
                            continue;
                        }
                        Map<String, Object> attrs = base("startup", handler.method(), handler);
                        attrs.put("profile", p);
                        attrs.put("implementation", c.fqn());
                        Evidence at = Evidence.at(c.file().relPath(), line(Pos.line(c.decl().getName())));
                        sink.node(Node.of("job", svc + ":" + p, attrs, at));
                        sink.edge(Edge.extracted(service, "has", "job:" + svc + ":" + p, null, at));
                        sink.edge(Edge.extracted("job:" + svc + ":" + p, "active-with", "profile:" + svc + ":" + p, null, at));
                        profileJobs.put(id, new LinkedHashSet<>(keys));
                    }
                }
            }
        }
    }

    /** The keys of the methods reachable from {@code from} (themselves included) through the call graph. */
    private Set<String> reach(List<MethodInfo> from) {
        return reach(from, Set.of());
    }

    /** As {@link #reach(List)}, not into methods of {@code excludedOwners} (classes, by fqn). */
    private Set<String> reach(List<MethodInfo> from, Set<String> excludedOwners) {
        Set<String> seen = new LinkedHashSet<>();
        java.util.ArrayDeque<MethodInfo> todo = new java.util.ArrayDeque<>(from);
        while (!todo.isEmpty()) {
            MethodInfo m = todo.pop();
            if (!excludedOwners.contains(m.owner().fqn()) && seen.add(m.key())) {
                a.graph.out(m).forEach(e -> todo.push(e.to()));
            }
        }
        return seen;
    }

    /** The entrypoints (and #211 profile jobs) whose runs reach {@code m}. */
    private Set<String> reachers(MethodInfo m, Map<MethodInfo, List<String>> entryIds) {
        Set<String> from = new LinkedHashSet<>(entryIds.getOrDefault(m, List.of()));
        for (Entrypoint ep : a.paths.entrypointsReaching(m)) {
            from.addAll(entryIds.getOrDefault(ep.method(), List.of()));
        }
        profileJobs.forEach((id, keys) -> {
            if (keys.contains(m.key())) {
                from.add(id);
            }
        });
        return from;
    }

    /** A class's {@code @Profile} values: literals and constants (#211: {@code @Profile(Constants.NIGHTLY)}). */
    private List<String> profiles(ClassInfo c) {
        List<String> out = new ArrayList<>();
        for (J.Annotation an : c.decl().getLeadingAnnotations()) {
            if (Annotations.is(an, "org.springframework.context.annotation.Profile")) {
                out.addAll(profileValues(an));
            }
        }
        return out;
    }

    private List<String> profileValues(J.Annotation an) {
        List<String> out = new ArrayList<>();
        for (org.openrewrite.java.tree.Expression arg : an.getArguments() == null ? List.<org.openrewrite.java.tree.Expression>of() : an.getArguments()) {
            org.openrewrite.java.tree.Expression v = arg instanceof J.Assignment as ? as.getAssignment() : arg;
            List<org.openrewrite.java.tree.Expression> items = v instanceof J.NewArray na && na.getInitializer() != null
                    ? na.getInitializer() : List.of(v);
            for (org.openrewrite.java.tree.Expression e : items) {
                String str = dev.logast.graph.Constants.concatenated(a.index, e);
                if (str != null) {
                    out.add(str);
                }
            }
        }
        return out.isEmpty() ? strings(an) : out;
    }

    private static Map<String, Object> base(String kind, MethodInfo m, Entrypoint ep) {
        Map<String, Object> attrs = new TreeMap<>();
        attrs.put("entrypoint", kind);
        attrs.put("handler", m.owner().fqn() + "." + m.name());
        attrs.put("observed", ep.observedByFramework());
        return attrs;
    }

    /** {@code @Scheduled}'s trigger as written: the cron (placeholders kept: each environment resolves them), rate, delay, zone. */
    private void schedule(MethodInfo m, Map<String, Object> attrs) {
        for (J.Annotation an : m.decl().getLeadingAnnotations()) {
            if (Annotations.is(an, "org.springframework.scheduling.annotation.Scheduled")) {
                for (String name : List.of("cron", "fixedRate", "fixedDelay", "fixedRateString", "fixedDelayString", "initialDelay", "zone")) {
                    Annotations.rawAttribute(an, name).ifPresent(v -> attrs.put(name.replace("String", ""), unquote(v)));
                }
            }
        }
        for (J.Annotation an : m.decl().getLeadingAnnotations()) {   // #178: the unit fixedRate and fixedDelay are in
            if (Annotations.is(an, "org.springframework.scheduling.annotation.Scheduled")) {
                Annotations.rawAttribute(an, "timeUnit").ifPresent(v -> attrs.put("timeUnit", v.substring(v.lastIndexOf('.') + 1)));
            }
        }
        for (String key : List.of("fixedRate", "fixedDelay", "initialDelay")) {   // #178: placeholders resolved, as for cron
            if (attrs.get(key) instanceof String v && v.contains("${")) {
                String r = resolve(v);
                if (r != null) {
                    attrs.put(key + "Resolved", r);
                }
            }
        }
        // #159: a ${…} in the cron from the service's base config, else the placeholder's default; as written stays in cron
        Object cron = attrs.get("cron");
        if (cron instanceof String c && c.contains("${")) {
            String r = resolve(c);
            if (r != null) {
                attrs.put("cronResolved", r);
            }
            // #242: each profile's configuration (base, application-<profile>.*, documents activated for it) as for Quartz
            Map<String, String> byProfile = new TreeMap<>();
            for (String profile : root == null ? List.<String>of() : profiles(root)) {
                String p = dev.logast.Placeholders.strict(c, profileProperties.computeIfAbsent(profile,
                        x -> dev.logast.SpringProperties.forProfile(root, x))::get);
                if (p != null && !p.equals(r)) {
                    byProfile.put(profile, p);
                }
            }
            if (!byProfile.isEmpty()) {
                attrs.putIfAbsent("cronByProfile", byProfile);
            }
            Map<String, Map<String, String>> config = configChain(c);
            if (!config.isEmpty()) {
                attrs.put("cronConfig", config);
            }
        }
    }

    /**
     * #365: the configuration keys a cron reads (and the keys their values read, a few levels deep), each with its value
     * in the base config ({@code base}) and in every profile that sets another: the knowledge base resolves them per
     * environment with the deployment's env vars and active profiles.
     */
    /** #370: the Spring Boot keys that name a server the service connects to (the knowledge base's Servers reads them). */
    /**
     * Whether the code starts an application: a {@code static void main} or a {@code @SpringBootApplication} class (a WAR
     * without a main). A repo without one is a library or a test suite, which no deployment runs.
     */
    static boolean runnable(Analysis a) {
        for (MethodInfo m : a.index.methods()) {
            if (m.name().equals("main") && m.decl().hasModifier(org.openrewrite.java.tree.J.Modifier.Type.Static)
                    && m.decl().getParameters().stream().filter(p -> p instanceof org.openrewrite.java.tree.J.VariableDeclarations).count() == 1) {
                return true;
            }
        }
        return a.index.classes().stream().anyMatch(c -> c.decl().getLeadingAnnotations().stream()
                .anyMatch(an -> an.getSimpleName().equals("SpringBootApplication")));
    }

    static final List<String> SERVER_KEYS = List.of("spring.datasource.url", "spring.r2dbc.url", "spring.kafka.bootstrap-servers",
            "spring.kafka.producer.bootstrap-servers", "spring.kafka.consumer.bootstrap-servers");

    /**
     * The URL keys of the datasources the service binds itself: a {@code @Bean} method with
     * {@code @ConfigurationProperties("<prefix>")} that returns Spring Boot's {@code DataSourceProperties} binds
     * {@code <prefix>.url}; one that returns a {@code DataSource} (Hikari's binds {@code jdbcUrl}) binds
     * {@code <prefix>.jdbc-url} or {@code <prefix>.url}. Spring Boot documents both ways to configure a second datasource.
     */
    static List<String> datasourceKeys(dev.logast.Analysis a) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (MethodInfo m : a.index.methods()) {
            String prefix = m.decl().getLeadingAnnotations().stream()
                    .filter(an -> dev.logast.model.Annotations.is(an, "org.springframework.boot.context.properties.ConfigurationProperties"))
                    .map(an -> dev.logast.model.Annotations.stringAttribute(an, "prefix", "value").orElse(null))
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            if (prefix == null || prefix.isBlank() || m.decl().getReturnTypeExpression() == null) {
                continue;
            }
            String type = m.decl().getReturnTypeExpression().printTrimmed();
            type = type.substring(type.lastIndexOf('.') + 1);
            if (type.equals("DataSourceProperties")) {
                out.add(prefix + ".url");
            } else if (type.equals("DataSource") || type.equals("HikariDataSource")) {
                out.add(prefix + ".jdbc-url");
                out.add(prefix + ".url");
            }
        }
        out.removeAll(SERVER_KEYS);
        return List.copyOf(out);
    }

    /**
     * The broker keys of the Kafka properties the service binds itself: a class with
     * {@code @ConfigurationProperties("<prefix>")} that extends Spring Boot's {@code KafkaProperties}, or a {@code @Bean}
     * method so annotated that returns one, binds {@code <prefix>.bootstrap-servers} (and its producer's and consumer's).
     */
    static List<String> kafkaPropertiesKeys(dev.logast.Analysis a) {
        java.util.Set<String> prefixes = new java.util.LinkedHashSet<>();
        for (ClassInfo c : a.index.classes()) {
            String prefix = propertiesPrefix(c.decl().getLeadingAnnotations());
            if (prefix != null && c.decl().getExtends() != null && simpleName(c.decl().getExtends().printTrimmed()).equals("KafkaProperties")) {
                prefixes.add(prefix);
            }
        }
        for (MethodInfo m : a.index.methods()) {
            String prefix = propertiesPrefix(m.decl().getLeadingAnnotations());
            if (prefix != null && m.decl().getReturnTypeExpression() != null
                    && simpleName(m.decl().getReturnTypeExpression().printTrimmed()).equals("KafkaProperties")) {
                prefixes.add(prefix);
            }
        }
        List<String> out = new ArrayList<>();
        for (String p : prefixes) {
            for (String k : List.of(".bootstrap-servers", ".producer.bootstrap-servers", ".consumer.bootstrap-servers")) {
                if (!SERVER_KEYS.contains(p + k)) {
                    out.add(p + k);
                }
            }
        }
        return out;
    }

    private static String propertiesPrefix(List<J.Annotation> annotations) {
        String prefix = annotations.stream()
                .filter(an -> dev.logast.model.Annotations.is(an, "org.springframework.boot.context.properties.ConfigurationProperties"))
                .map(an -> dev.logast.model.Annotations.stringAttribute(an, "prefix", "value").orElse(null))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        return prefix == null || prefix.isBlank() ? null : prefix;
    }

    private static String simpleName(String type) {
        String t = type.replaceAll("<.*", "").strip();
        return t.substring(t.lastIndexOf('.') + 1);
    }

    /** Micronaut's datasources: {@code datasources.<name>.*} (JDBC) and {@code r2dbc.datasources.<name>.*}. */
    private static final Pattern MICRONAUT_DATASOURCE = Pattern.compile("^((?:r2dbc\\.)?datasources\\.[^.]+)\\..+");
    private static final Pattern SPRING_NAMED_DATASOURCE = Pattern.compile("^spring\\.(?:datasource|r2dbc)\\.(?!hikari\\.|tomcat\\.|dbcp2\\.|oracleucp\\.)[^.]+\\.(?:url|jdbc-url)$");

    /**
     * The URL keys of the datasources the configuration names in Micronaut's documented way: a key under
     * {@code datasources.<name>} (or {@code r2dbc.datasources.<name>}) in the base or a profile's file names that
     * datasource, whose server is {@code <...>.url}; the URL itself may come from the deployment's env alone
     * ({@code DATASOURCES_DEFAULT_URL}).
     */
    static List<String> configDatasourceKeys(Path root) {
        java.util.Set<String> out = new java.util.LinkedHashSet<>();
        Path resources = root == null ? null : dev.logast.SpringProperties.appResources(root);
        if (resources == null) {
            return List.of();
        }
        List<String> names = new ArrayList<>(dev.logast.SpringProperties.FILES);
        for (String profile : profiles(root)) {
            for (String ext : List.of("yml", "yaml", "properties")) {
                names.add("application-" + profile + "." + ext);
            }
        }
        for (Path dir : List.of(resources, resources.resolve("config"))) {
            for (String n : names) {
                Path f = dir.resolve(n);
                if (Files.isRegularFile(f)) {
                    for (String k : dev.logast.SpringProperties.allKeys(f)) {
                        Matcher m = MICRONAUT_DATASOURCE.matcher(k);
                        if (m.matches()) {
                            out.add(m.group(1) + ".url");
                        }
                    }
                }
            }
        }
        // a datasource under Spring Boot's own prefix that the configuration gives a JDBC or R2DBC URL: bound by code the
        // repo does not hold (a team's starter library), its URL key is still the server the deployment hands the service
        Map<String, List<String>> values = new java.util.TreeMap<>(dev.logast.SpringProperties.profileValues(root));
        dev.logast.SpringProperties.read(root).forEach((k, v) -> values.computeIfAbsent(k, x -> new ArrayList<>()).add(v));
        values.forEach((k, vs) -> {
            if (SPRING_NAMED_DATASOURCE.matcher(k).matches()
                    && vs.stream().anyMatch(v -> v != null && v.strip().matches("(?i)(jdbc|r2dbc):.+"))) {
                out.add(k);
            }
        });
        return List.copyOf(out);
    }

    private static final java.util.regex.Pattern PLACEHOLDER_KEY = java.util.regex.Pattern.compile("\\$\\{([^}:${]+)");

    private Map<String, Map<String, String>> configChain(String cron) {
        Map<String, Map<String, String>> out = new TreeMap<>();
        List<String> profiles = root == null ? List.of() : profiles(root);
        java.util.Deque<String> texts = new java.util.ArrayDeque<>(List.of(cron));
        for (int depth = 0; depth < 6 && !texts.isEmpty(); depth++) {
            java.util.Deque<String> next = new java.util.ArrayDeque<>();
            for (String text : texts) {
                java.util.regex.Matcher m = PLACEHOLDER_KEY.matcher(text);   // nested defaults too: ${A:${b.c}}
                while (m.find()) {
                    String key = m.group(1).strip();
                    if (out.containsKey(key)) {
                        continue;
                    }
                    Map<String, String> values = new TreeMap<>();
                    String base = a.springProperties.get(key);
                    if (base != null) {
                        values.put("base", base);
                    }
                    for (String profile : profiles) {
                        String v = profileProperties.computeIfAbsent(profile, x -> dev.logast.SpringProperties.forProfile(root, x)).get(key);
                        if (v != null && !v.equals(base)) {
                            values.put(profile, v);
                        }
                    }
                    out.put(key, values);
                    next.addAll(values.values());
                }
            }
            texts = next;
        }
        out.values().removeIf(Map::isEmpty);
        return out;
    }

    /** #242: the configuration as each profile sees it, read once. */
    private final Map<String, Map<String, String>> profileProperties = new java.util.HashMap<>();

    /** Placeholders from the base config, else their default; null when one has neither. */
    private String resolve(String text) {
        return dev.logast.Placeholders.strict(text, a.springProperties::get);
    }

    private static String destination(String kind, String target) {
        return (kind.equals("kafka") ? "topic:" : "queue:") + target;
    }

    // ---- calls --------------------------------------------------------------------------------------------------------

    private void calls(String svc, String service, ServiceSurface surface, Map<MethodInfo, List<String>> entryIds, Sorted sink) {
        Map<String, MethodInfo> byLabel = new LinkedHashMap<>();
        a.index.methods().forEach(m -> byLabel.putIfAbsent(m.file().relPath() + "#" + m.label(), m));
        for (ServiceSurface.Call c0 : surface.calls()) {
            String resolvedTarget = c0.kind().equals("http") ? c0.target() : ServiceSurface.resolve(c0.target(), Map.of());   // #366
            if (resolvedTarget == null) {
                continue;
            }
            ServiceSurface.Call c = new ServiceSurface.Call(c0.kind(), c0.verb(), resolvedTarget, c0.base(), c0.client(), c0.method(),
                    c0.file(), c0.line(), c0.breaks());
            Evidence at = Evidence.at(c.file(), line(c.line()));
            String target = (c.verb() == null ? "" : c.verb() + " ") + (c.base() == null ? "" : c.base()) + c.target();
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("transport", c.kind());
            attrs.put("target", c.target());
            attrs.put("client", c.client());
            if (c.verb() != null) {
                attrs.put("method", c.verb());
            }
            if (c.base() != null) {
                attrs.put("base", c.base());
            }
            MethodInfo maker = byLabel.get(c.file() + "#" + c.method());
            attrs.putAll(protection.attrs(maker, c.kind(), c.client()));   // #255
            Node call = Node.of("call", svc + ":" + c.kind() + " " + target, attrs, at);
            sink.node(call);
            if (!c.kind().equals("http")) {
                sink.edge(Edge.extracted(call.id(), "publishes", destination(c.kind(), c.target()), null, at));
            }
            Map<String, Object> edgeAttrs = new TreeMap<>();
            if (c.breaks() != null) {
                edgeAttrs.put("traceBreaks", c.breaks().what());
            }
            MethodInfo m = byLabel.get(c.file() + "#" + c.method());
            Set<String> from = m == null ? new LinkedHashSet<>() : reachers(m, entryIds);
            if (from.isEmpty()) {   // no entrypoint reaches it (startup code, an unresolved caller): the service makes it
                Map<String, Object> e2 = new TreeMap<>(edgeAttrs);
                e2.put("reached", false);
                sink.edge(Edge.extracted(service, "calls", call.id(), e2, at));
            }
            for (String f : from) {
                sink.edge(Edge.extracted(f, "calls", call.id(), edgeAttrs, at));
            }
        }
    }

    // ---- #217: the configuration's values ------------------------------------------------------------------------------

    /**
     * #217: every key the service's configuration sets, as {@code property:<svc>:<key>} with its {@code value} (the base
     * files') and {@code byProfile} (a profile's, where it differs): the raw material a team's mappings join on. A
     * value that looks like a secret is never written (#183).
     */
    private void properties(String svc, Sorted sink) {
        if (root == null) {
            return;
        }
        Path resources = dev.logast.SpringProperties.appResources(root);
        if (resources == null) {
            return;
        }
        Map<String, String> base = a.springProperties;
        Map<String, Map<String, String>> byProfile = new TreeMap<>();
        for (String profile : profiles(root)) {
            dev.logast.SpringProperties.forProfile(root, profile).forEach((k, v) -> {
                if (!v.equals(base.get(k))) {
                    byProfile.computeIfAbsent(k, x -> new TreeMap<>()).put(profile, dev.logast.facts.Secrets.clean(k, v));
                }
            });
        }
        java.util.Set<String> keys = new java.util.TreeSet<>(base.keySet());
        keys.addAll(byProfile.keySet());
        Map<String, String> fileOf = new java.util.HashMap<>();   // the file that sets each key (the last one wins)
        List<Path> files = new ArrayList<>();
        dev.logast.SpringProperties.FILES.forEach(n -> files.add(resources.resolve(n)));
        for (String profile : profiles(root)) {
            for (String ext : List.of("yml", "yaml", "properties")) {
                files.add(resources.resolve("application-" + profile + "." + ext));
                files.add(resources.resolve("config/application-" + profile + "." + ext));
            }
        }
        for (Path f : files) {
            if (Files.isRegularFile(f)) {
                String rel = root.relativize(f).toString().replace('\\', '/');
                boolean profileFile = f.getFileName().toString().startsWith("application-");
                for (String k : dev.logast.SpringProperties.allKeys(f)) {
                    if (profileFile) {
                        fileOf.putIfAbsent(k, rel);
                    } else {
                        fileOf.put(k, rel);
                    }
                }
            }
        }
        String folder = root.relativize(resources).toString().replace('\\', '/');
        for (String k : keys) {
            Evidence at = Evidence.at(fileOf.getOrDefault(k, folder), null);
            Map<String, Object> attrs = new TreeMap<>();
            if (base.get(k) != null) {
                attrs.put("value", dev.logast.facts.Secrets.clean(k, base.get(k)));
            }
            if (byProfile.containsKey(k)) {
                attrs.put("byProfile", byProfile.get(k));
            }
            sink.node(Node.of("property", svc + ":" + k, attrs, at));
        }
    }

    /**
     * #215: the code's own values: each enum constant ({@code enum-constant:<svc>:<Enum>.<NAME>}) with the values its
     * constructor gives its fields ({@code JobType.LOAD} → its job class, its key), and each {@code static final} String
     * or number of a class ({@code constant:<svc>:<Class>.<NAME>}): what a mapping follows a name to.
     */
    private void constants(String svc, Sorted sink) {
        dev.logast.trace.Tracer t = new dev.logast.trace.Tracer(new dev.logast.trace.Types(a.index), a.springProperties);
        for (ClassInfo c : a.index.classes()) {
            String file = c.file().relPath();
            if (c.decl().getKind() == J.ClassDeclaration.Kind.Type.Enum) {
                for (String name : dev.logast.trace.Tracer.constantsOf(c)) {
                    Map<String, Object> attrs = new TreeMap<>();
                    attrs.put("enum", c.fqn());
                    var o = t.enumObjectOf(new dev.logast.trace.Value.EnumConst(c.fqn(), name));
                    Map<String, Object> values = new TreeMap<>();
                    if (o != null) {
                        o.fields.forEach((k, v) -> {
                            String text = switch (v) {
                                case dev.logast.trace.Value.Lit l -> l.text();
                                case dev.logast.trace.Value.ClassRef r -> r.fqn();
                                case dev.logast.trace.Value.EnumConst e -> e.simple();
                                default -> null;
                            };
                            if (text != null && text.length() <= 200) {
                                values.put(k, dev.logast.facts.Secrets.clean(k, text));
                            }
                        });
                    }
                    if (!values.isEmpty()) {
                        attrs.put("values", values);
                    }
                    sink.node(Node.of("enum-constant", svc + ":" + c.simpleName() + "." + name, attrs,
                            Evidence.at(file, line(Pos.line(c.decl().getName())))));
                }
            }
            if (c.decl().getBody() == null) {
                continue;
            }
            for (var st : c.decl().getBody().getStatements()) {
                if (!(st instanceof J.VariableDeclarations vd) || !vd.hasModifier(J.Modifier.Type.Static) || !vd.hasModifier(J.Modifier.Type.Final)) {
                    continue;
                }
                for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                    if (v.getInitializer() == null || v.getSimpleName().equals("serialVersionUID")) {
                        continue;
                    }
                    String value = dev.logast.graph.Constants.concatenated(a.index, v.getInitializer());
                    if (value == null && v.getInitializer() instanceof J.Literal l && l.getValue() instanceof Number n) {
                        value = String.valueOf(n);
                    }
                    if (value == null || value.length() > 200) {
                        continue;
                    }
                    Map<String, Object> attrs = new TreeMap<>();
                    attrs.put("value", dev.logast.facts.Secrets.clean(v.getSimpleName(), value));
                    attrs.put("class", c.fqn());
                    sink.node(Node.of("constant", svc + ":" + c.simpleName() + "." + v.getSimpleName(), attrs,
                            Evidence.at(file, line(Pos.line(v)))));
                }
            }
        }
    }

    // ---- beans: @Profile, config keys ---------------------------------------------------------------------------------

    private void beans(String svc, Map<MethodInfo, List<String>> entryIds, Sorted sink) {
        for (ClassInfo c : a.index.classes()) {
            String bean = "bean:" + svc + ":" + c.fqn();
            String file = c.file().relPath();
            List<String> profiles = new ArrayList<>();
            int profileLine = -1;
            for (J.Annotation an : c.decl().getLeadingAnnotations()) {
                if (Annotations.is(an, "org.springframework.context.annotation.Profile")) {
                    profiles.addAll(profileValues(an));
                    profileLine = Pos.line(an);
                }
            }
            List<J.Annotation> values = new ArrayList<>();
            List<J.Annotation> configProps = new ArrayList<>();
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                    return cd == c.decl() ? super.visitClassDeclaration(cd, p) : cd;   // nested classes are their own beans
                }

                @Override
                public J.Annotation visitAnnotation(J.Annotation an, Integer p) {
                    if (Annotations.is(an, "org.springframework.beans.factory.annotation.Value")) {
                        values.add(an);
                    } else if (Annotations.is(an, "org.springframework.boot.context.properties.ConfigurationProperties")) {
                        configProps.add(an);
                    }
                    return an;
                }
            }.visit(c.decl(), 0);
            if (profiles.isEmpty() && values.isEmpty() && configProps.isEmpty()) {
                continue;
            }
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("class", c.fqn());
            if (!profiles.isEmpty()) {
                attrs.put("profiles", profiles);
            }
            Evidence classAt = Evidence.at(file, line(Pos.line(c.decl().getName())));
            sink.node(Node.of("bean", svc + ":" + c.fqn(), attrs, classAt));
            for (String p : profiles) {
                Map<String, Object> pa = new TreeMap<>();
                String name = p.strip();
                if (name.startsWith("!")) {   // active when that profile is not
                    pa.put("negated", true);
                    name = name.substring(1).strip();
                }
                sink.edge(Edge.extracted(bean, "active-with", "profile:" + svc + ":" + name, pa, Evidence.at(file, line(profileLine))));
            }
            if (!profiles.isEmpty()) {   // which entrypoints run this profile's bean: profile → bean → the code that runs
                Set<String> runs = new LinkedHashSet<>();
                for (MethodInfo m : a.index.methodsOf(c.fqn())) {
                    runs.addAll(reachers(m, entryIds));
                }
                runs.forEach(r -> sink.edge(Edge.extracted(r, "runs", bean, null, classAt)));
            }
            for (J.Annotation an : values) {
                String raw = Annotations.rawAttribute(an, "value").map(JavaExtractor::unquote).orElse("");
                Matcher m = dev.logast.Placeholders.PATTERN.matcher(raw);
                while (m.find()) {
                    Map<String, Object> pa = new TreeMap<>();
                    if (m.group(2) != null) {
                        pa.put("default", dev.logast.facts.Secrets.clean(m.group(1), m.group(2)));   // #183
                    }
                    sink.edge(Edge.extracted(bean, "uses-property", "property:" + svc + ":" + m.group(1).strip(), pa,
                            Evidence.at(file, line(Pos.line(an)))));
                }
            }
            for (J.Annotation an : configProps) {
                String prefix = Annotations.stringAttribute(an, "prefix", "value").orElse("");
                if (!prefix.isBlank()) {
                    sink.edge(Edge.extracted(bean, "uses-property", "property:" + svc + ":" + prefix + ".*",
                            Map.of("prefix", true), Evidence.at(file, line(Pos.line(an)))));
                }
            }
        }
    }

    // ---- tables (#154) ----------------------------------------------------------------------------------------------

    private void tables(String svc, String service, Map<MethodInfo, List<String>> entryIds, Sorted sink) {
        DataAccess data = new DataAccess(a.index);
        for (DataAccess.Entity e : data.entities()) {
            ClassInfo c = e.clazz();
            Evidence at = Evidence.at(c.file().relPath(), line(Pos.line(c.decl().getName())));
            Node n = Node.of("entity", svc + ":" + c.fqn(), Map.of("name", e.name(), "table", e.table()), at);
            sink.node(n);
            sink.edge(Edge.extracted(n.id(), "maps", "table:" + e.table(), null, at));
        }
        for (DataAccess.Access x : data.accesses()) {
            Evidence at = Evidence.at(x.file(), line(x.line()));
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("via", x.via());
            if (!x.parsed() && x.table() != null) {
                attrs.put("parsed", false);   // read from the statement's keywords: JSqlParser could not parse it
            }
            String kind;
            String to;
            if (x.table() != null) {
                kind = x.write() ? "writes" : "reads";
                to = "table:" + x.table();
            } else if (x.entityClass() != null) {   // an entity of a library: the knowledge base maps it to its table
                kind = x.write() ? "writes" : "reads";
                to = "entity-class:" + x.entityClass();
            } else {   // SQL built at runtime: where it runs is known, not which table
                kind = "uses-sql";
                Node sql = Node.of("sql", svc + ":" + x.file() + ":" + x.line(), Map.of("via", x.via(), "resolved", false), at);
                sink.node(sql);
                to = sql.id();
            }
            Set<String> from = reachers(x.method(), entryIds);
            if (from.isEmpty()) {
                attrs.put("reached", false);
                sink.edge(Edge.extracted(service, kind, to, attrs, at));
            }
            for (String f : from) {
                sink.edge(Edge.extracted(f, kind, to, attrs, at));
            }
        }
    }

    // ---- files (#172) -----------------------------------------------------------------------------------------------

    private void files(String svc, String service, Map<MethodInfo, List<String>> entryIds, Sorted sink) {
        for (FileAccess.Access x : new FileAccess(a.index, a.springProperties).accesses()) {
            Evidence at = Evidence.at(x.file(), line(x.line()));
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("via", x.via());
            String to = "file-location:" + x.location();
            String kind = x.write() ? "writes" : "reads";
            Set<String> from = reachers(x.method(), entryIds);
            if (from.isEmpty()) {
                attrs.put("reached", false);
                sink.edge(Edge.extracted(service, kind, to, attrs, at));
            }
            for (String f : from) {
                sink.edge(Edge.extracted(f, kind, to, attrs, at));
            }
        }
    }

    // ---- Quartz -------------------------------------------------------------------------------------------------------

    private Path root;   // the service's folder, while extracting

    private static final Pattern CLASS_LITERAL = Pattern.compile("\\b([A-Z][A-Za-z0-9_]*)\\.class\\b");
    private static final Pattern CRON_CALL = Pattern.compile("(?:cronSchedule|cronScheduleNonvalidatedExpression|setCronExpression|"
            + "withCronSchedule|cronExpression|new\\s+CronExpression)\\s*\\(\\s*(?:\"((?:[^\"\\\\]|\\\\.)*)\"|([A-Za-z_][A-Za-z0-9_.]*))\\s*\\)");

    /**
     * #187: Quartz jobs: classes that are a {@code org.quartz.Job} (or Spring's {@code QuartzJobBean}), by type when the
     * classpath has Quartz, else by what the source names (with an import of Quartz), and classes extending such a class
     * of the repo. Each is an entrypoint: its {@code execute} (or {@code executeInternal}; else the methods it overrides
     * of a base class) is where its calls, reads and writes start. Its schedule, when the code builds it next to the
     * job's class ({@code JobBuilder.newJob(X.class)} … {@code cronSchedule("…")}, a {@code CronTriggerFactoryBean}),
     * is its {@code cron}, in Quartz's dialect.
     */
    private void quartz(String svc, String service, Sorted sink, Map<MethodInfo, List<String>> ids) {
        Map<String, ClassInfo> jobs = quartzJobs();
        if (jobs.isEmpty()) {
            return;
        }
        Map<String, String> crons = quartzSchedules(jobs);
        enumJobs = enumJobs(jobs);   // #190: enum constants that carry a job's metadata
        Map<String, List<Map<String, String>>> traced = new LinkedHashMap<>(tracedSchedules(jobs, root == null ? Map.of()
                : dev.logast.SpringProperties.read(root)));   // #198: from setCronExpression back to the configuration
        // #217: what following the code finds (bound configuration → triggers → jobs, a listener's chain) wins
        List<QuartzTrace.Run> runs = QuartzTrace.runs(a.index, root == null ? Map.of() : dev.logast.SpringProperties.read(root));
        QuartzTrace.triggersByJob(runs).forEach(traced::put);
        unresolvedTriggers(svc, service, sink, runs);
        Map<String, Map<String, String>> fromConfig = configSchedules(jobs);   // #189: application.yml, per profile
        for (ClassInfo c : jobs.values()) {
            if (c.decl().hasModifier(J.Modifier.Type.Abstract)) {
                continue;   // a base class: its subclasses are the jobs
            }
            List<MethodInfo> own = a.index.methods().stream().filter(m -> m.owner().fqn().equals(c.fqn())).toList();
            List<MethodInfo> entry = own.stream().filter(m -> m.name().equals("execute") || m.name().equals("executeInternal")).toList();
            if (entry.isEmpty()) {
                entry = own.stream().filter(m -> m.decl().getLeadingAnnotations().stream()
                        .anyMatch(an -> an.getSimpleName().equals("Override"))).toList();
            }
            // #208: a class with several JobDetails runs as several jobs: one each, with its name, data and trigger
            // only JobDetails with names of their own, all different: a method that merely mentions the class is none
            List<Detail> details = details(c);
            boolean several = details.size() > 1 && details.stream().allMatch(x -> x.name() != null)
                    && details.stream().map(Detail::name).distinct().count() == details.size();
            for (Detail d : several ? details : java.util.Collections.<Detail>singletonList(null)) {
            Evidence at = d == null ? Evidence.at(c.file().relPath(), line(Pos.line(c.decl().getName())))
                    : Evidence.at(d.method().file().relPath(), line(Pos.line(d.method().decl().getName())));
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("entrypoint", "quartz");
            attrs.put("handler", c.fqn());
            if (d != null) {
                attrs.put("jobDetail", d.method().owner().simpleName() + "." + d.method().name());
                if (d.name() != null) {
                    attrs.put("jobName", d.name());
                }
                if (!d.data().isEmpty()) {
                    attrs.put("jobData", d.data());
                }
            }
            String cron = d == null ? crons.get(c.fqn()) : null;
            List<Map<String, String>> fromCode = traced.getOrDefault(c.fqn(), List.of()).stream()
                    .filter(t -> d == null || d.method().name().equals(t.get("@detail"))).map(t -> {
                        Map<String, String> copy = new TreeMap<>(t);
                        copy.remove("@detail");
                        return copy;
                    }).toList();
            List<Map<String, String>> ownTriggers = d == null ? null : new ArrayList<>(fromCode);
            if (!fromCode.isEmpty()) {   // #198: what the code schedules it with wins over names in the configuration
                if (d == null) {
                    configTriggers.put(c.fqn(), new ArrayList<>(fromCode));
                }
                cron = fromCode.getFirst().get("cron");
                if (cron == null && fromCode.getFirst().get("simple") != null) {   // #342: a simple trigger
                    attrs.put("simpleSchedule", fromCode.getFirst().get("simple"));
                    attrs.put("scheduleFrom", fromCode.getFirst().get("from"));
                } else {
                    attrs.put("cronFrom", fromCode.getFirst().get("from"));
                    if (d == null) {
                        crons.put(c.fqn(), cron);
                    }
                }
            }
            EnumJob ej = enumJobs.values().stream().filter(e -> e.job().equals(c.fqn())).findFirst().orElse(null);
            if (ej != null) {
                attrs.put("enumConstant", ej.constant());
                if (cron == null && ej.cron() != null) {
                    cron = ej.cron();
                    attrs.put("cronFrom", "enum " + ej.constant());
                }
            }
            Map<String, String> configured = fromConfig.getOrDefault(c.fqn(), Map.of());
            if (configured.containsKey("") && (cron == null || ej != null && cron.equals(ej.cron()))) {   // the configuration wins over the enum
                cron = configured.get("");
                attrs.put("cronFrom", configured.get("@from"));
            }
            Map<String, String> byProfile = new TreeMap<>();
            configured.forEach((p, v) -> {
                if (!p.isEmpty() && !p.startsWith("@")) {
                    byProfile.put(p, v);
                }
            });
            List<Map<String, String>> triggers = ownTriggers != null ? ownTriggers : configTriggers.getOrDefault(c.fqn(), List.of());
            if (triggers.size() > 1 || triggers.stream().anyMatch(t -> t.containsKey("chain"))) {
                // #197: a job with several triggers runs at each; #209: in a chain, where it runs in it
                attrs.put("triggers", triggers);
            }
            java.util.Set<String> zones = new java.util.LinkedHashSet<>();
            triggers.forEach(t -> zones.add(t.get("zone")));
            if (zones.size() == 1 && zones.iterator().next() != null) {   // #199: the zone its schedule is read in
                attrs.put("zone", zones.iterator().next());
            }
            if (!byProfile.isEmpty()) {
                attrs.put("cronByProfile", byProfile);
                attrs.putIfAbsent("cronFrom", configured.get("@from"));
            }
            if (cron != null) {
                attrs.put("cron", cron);
                if (!entry.isEmpty()) {
                    schedule(entry.getFirst(), attrs);   // resolves a ${…} in it, as for @Scheduled
                }
            }
            Node n = Node.of("job", svc + ":" + c.fqn() + (d == null ? "" : "#" + (d.name() != null ? d.name() : d.method().name())), attrs, at);
            sink.node(n);
            sink.edge(Edge.extracted(service, "has", n.id(), null, at));
            for (MethodInfo m : entry) {
                ids.computeIfAbsent(m, k -> new ArrayList<>()).add(n.id());
            }
            // #220: what the job reaches through the code it calls (a service, a repository), not only its own method:
            // Quartz jobs are no entrypoint of the call graph, so their reach is followed here, as #211's jobs'
            profileJobs.computeIfAbsent(n.id(), k -> new LinkedHashSet<>()).addAll(reach(entry));
            jobNodes.computeIfAbsent(c.fqn(), k -> new ArrayList<>()).add(n.id());
            }
        }
        // #341: what starts a job that has no trigger of its own (another job, through a call or an event its listener
        // reacts to; an endpoint): each entrypoint and job whose run reaches the starting method runs it
        QuartzTrace.starters(a.index, root == null ? Map.of() : dev.logast.SpringProperties.read(root)).forEach((key, started) -> {
            MethodInfo m = a.index.method(key);
            if (m == null) {
                return;
            }
            Evidence at = Evidence.at(m.file().relPath(), line(Pos.line(m.decl().getName())));
            Set<String> from0 = reachers(m, ids);
            boolean jobReaches = from0.stream().anyMatch(f -> f.startsWith("job:"));
            for (String from : from0) {
                if (jobReaches && from.startsWith("listener:" + svc + ":quartz ")) {
                    continue;   // a Quartz job's own entrypoint: its job node already runs it
                }
                for (String job : started) {
                    for (String to : jobNodes.getOrDefault(job, List.of())) {
                        if (!from.equals(to)) {
                            sink.edge(Edge.extracted(from, "runs", to, null, at));
                        }
                    }
                }
            }
        });
    }

    /**
     * #340: a trigger whose job logast could not resolve is a {@code trigger} node (its cron, where from, and why), not
     * dropped: the jobs it starts would otherwise read "schedule not known" with nothing to say where to look.
     */
    private void unresolvedTriggers(String svc, String service, Sorted sink, List<QuartzTrace.Run> runs) {
        // where the triggers are built: the class that makes them (the tracer keeps no positions)
        ClassInfo builder = a.index.classes().stream().filter(c -> c.file().text().contains("CronTriggerFactoryBean")
                || c.file().text().contains("TriggerBuilder")).findFirst().orElse(null);
        for (QuartzTrace.Run r : runs) {
            if (r.unresolved() == null) {
                continue;
            }
            String name = r.name() != null ? r.name() : r.cronFrom() != null ? r.cronFrom() : null;
            if (name == null) {
                continue;
            }
            Map<String, Object> attrs = new TreeMap<>();
            attrs.put("cron", r.cron());
            attrs.put("cronFrom", r.cronFrom() != null ? r.cronFrom() : "code");
            if (r.zone() != null) {
                attrs.put("zone", r.zone());
            }
            if (r.group() != null) {
                attrs.put("group", r.group());
            }
            attrs.put("job", "not known: " + r.unresolved());
            if (builder == null) {
                continue;
            }
            Evidence at = Evidence.at(builder.file().relPath(), line(Pos.line(builder.decl().getName())));
            String id = "trigger:" + svc + ":" + name;
            sink.node(Node.of("trigger", svc + ":" + name, attrs, at));
            sink.edge(Edge.extracted(service, "has", id, null, at));
        }
    }

    /** #341: Quartz job class → its job nodes. */
    private final Map<String, List<String>> jobNodes = new LinkedHashMap<>();

    /** fqn → class, for every Quartz job class of the repo (abstract ones too: their subclasses are found through them). */
    Map<String, ClassInfo> quartzJobs() {
        return dev.logast.graph.QuartzJobs.find(a.index);   // #232: shared with apply's entrypoints
    }

    /**
     * #187: job class → its cron, where the code builds the schedule next to the class: in one method (one job class
     * literal and a cron), else in one class (a configuration with one job and its trigger). A cron in a constant is
     * read from the constant; ambiguous places (two jobs, two crons) give none.
     */
    private Map<String, String> quartzSchedules(Map<String, ClassInfo> jobs) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, List<String[]>> perClass = new LinkedHashMap<>();   // class → [job, cron] found in its methods
        for (MethodInfo m : a.index.methods()) {
            String text = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!text.contains(".class")) {
                continue;
            }
            java.util.Set<String> js = new java.util.LinkedHashSet<>();
            Matcher cl = CLASS_LITERAL.matcher(text);
            while (cl.find()) {
                String n = cl.group(1);
                jobs.values().stream().filter(j -> j.simpleName().equals(n) && !j.decl().hasModifier(J.Modifier.Type.Abstract))
                        .findFirst().ifPresent(j -> js.add(j.fqn()));
            }
            java.util.Set<String> cs = new java.util.LinkedHashSet<>();
            Matcher cr = CRON_CALL.matcher(text);
            while (cr.find()) {
                String v = cr.group(1) != null ? cr.group(1) : constant(m.owner(), cr.group(2));
                if (v != null) {
                    cs.add(v);
                }
            }
            List<String[]> found = perClass.computeIfAbsent(m.owner().fqn(), k -> new ArrayList<>());
            js.forEach(j -> found.add(new String[]{j, null}));
            cs.forEach(c -> found.add(new String[]{null, c}));
            if (js.size() == 1 && cs.size() == 1) {
                out.putIfAbsent(js.iterator().next(), cs.iterator().next());
            }
        }
        perClass.forEach((cls, found) -> {
            List<String> js = found.stream().map(f -> f[0]).filter(java.util.Objects::nonNull).distinct().toList();
            List<String> cs = found.stream().map(f -> f[1]).filter(java.util.Objects::nonNull).distinct().toList();
            if (js.size() == 1 && cs.size() == 1) {
                out.putIfAbsent(js.getFirst(), cs.getFirst());
            }
        });
        return out;
    }

    private static final Pattern CRON_SHAPE = Pattern.compile("^[0-9*?/,A-Za-z#-]+(\\s+[0-9*?/,A-Za-z#-]+){4,6}$");

    /**
     * #189: schedules a service's configuration binds to its jobs ({@code @ConfigurationProperties} over
     * application.yml): an entry (a list item or a map entry) with a value naming the job (its class, simple name or
     * bean name, or the entry's own key) and a cron (a key containing "cron", or a value shaped like one). Job → profile
     * ("" for the base files) → cron, and "@from" → the key it came from; a profile's cron only where it differs.
     */
    private Map<String, Map<String, String>> configSchedules(Map<String, ClassInfo> jobs) {
        Map<String, Map<String, String>> out = new LinkedHashMap<>();
        if (root == null) {
            return out;
        }
        Map<String, String> base = dev.logast.SpringProperties.read(root);
        configSchedules(jobs, base, "", out, null);
        for (String profile : profiles(root)) {
            configSchedules(jobs, dev.logast.SpringProperties.forProfile(root, profile), profile, out, base);
        }
        return out;
    }

    private static List<String> profiles(Path root) {
        return dev.logast.SpringProperties.profiles(root);
    }

    private void configSchedules(Map<String, ClassInfo> jobs, Map<String, String> props, String profile,
                                        Map<String, Map<String, String>> out, Map<String, String> base) {
        Map<String, Map<String, String>> groups = new LinkedHashMap<>();   // entry → its keys
        props.forEach((k, v) -> {
            int dot = k.lastIndexOf('.');
            if (dot > 0) {
                groups.computeIfAbsent(k.substring(0, dot), x -> new LinkedHashMap<>()).put(k.substring(dot + 1), v);
            }
        });
        groups.forEach((entry, keys) -> {
            String cronKey = keys.keySet().stream().filter(k -> k.toLowerCase(Locale.ROOT).contains("cron")
                    && CRON_SHAPE.matcher(keys.get(k).strip()).matches()).findFirst()
                    .orElse(keys.keySet().stream().filter(k -> CRON_SHAPE.matcher(keys.get(k).strip()).matches()
                            && keys.get(k).matches(".*[0-9*?].*")).findFirst().orElse(null));
            if (cronKey == null) {
                return;
            }
            // the job: named in the entry itself, else in the entry it is part of (#197: jobs.<key>.triggers[i].cron
            // under jobs.<key>.name), at most three levels up
            ClassInfo job = null;
            String at = entry;
            for (int up = 0; up <= 3 && job == null && at != null; up++) {
                Map<String, String> own = groups.getOrDefault(at, Map.of());
                List<String> names = new ArrayList<>(own.values());
                names.add(at.substring(at.lastIndexOf('.') + 1).replaceAll("\\[\\d+]$", ""));
                for (String n : names) {
                    job = jobNamed(jobs, n);
                    if (job != null) {
                        break;
                    }
                }
                at = parentKey(at);
            }
            if (job != null) {   // #217: a chain under the entry is the code's to say (QuartzTrace), not the keys' shape
                configSchedule(job, Map.of(), entry, keys, cronKey, profile, out, base);
            }
        });
    }

    private void configSchedule(ClassInfo job, Map<String, String> extra, String entry, Map<String, String> keys, String cronKey,
                                String profile, Map<String, Map<String, String>> out, Map<String, String> base) {
        {
            String key = entry + "." + cronKey;
            String cron = keys.get(cronKey).strip();
            if (base == null) {   // #197: every trigger of the job, with what else its entry says (its name, a country)
                Map<String, String> trigger = new TreeMap<>();
                keys.forEach((k, v) -> {
                    if (v != null && v.length() <= 120) {
                        trigger.put(k.equals(cronKey) ? "cron" : k, v.strip());
                    }
                });
                extra.forEach(trigger::putIfAbsent);
                trigger.put("from", key);
                List<Map<String, String>> list = configTriggers.computeIfAbsent(job.fqn(), x -> new ArrayList<>());
                if (list.stream().noneMatch(t -> t.get("from").equals(key))) {
                    list.add(trigger);
                }
            }
            if (base != null && cron.equals(base.get(key))) {
                return;   // as in the base files
            }
            Map<String, String> m = out.computeIfAbsent(job.fqn(), x -> new TreeMap<>());
            m.putIfAbsent(profile, cron);
            m.putIfAbsent("@from", "application config: " + key);
        }
    }

    /** #190: an enum constant that carries a job's metadata: the job it stands for, and a cron among its arguments. */
    record EnumJob(String constant, String job, String cron) {
    }

    private Map<String, EnumJob> enumJobs = Map.of();   // normalized constant name → its job

    private static String norm(String s) {
        return s.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /**
     * #190: enum constants naming a job: a constant whose arguments name it ({@code CLEANUP(CleanupJob.class, …)} or the
     * job's name), or the one constant of an enum that a job's class refers to ({@code JobType.CLEANUP} in CleanupJob).
     * Keyed by the constant's name without case and separators (Spring binds {@code CLEANUP}, {@code cleanup} and
     * {@code clean-up} alike); a name two jobs claim is left out.
     */
    private Map<String, EnumJob> enumJobs(Map<String, ClassInfo> jobs) {
        Map<String, EnumJob> out = new LinkedHashMap<>();
        java.util.Set<String> clashes = new java.util.HashSet<>();
        java.util.function.Consumer<EnumJob> add = e -> {
            String k = norm(e.constant().substring(e.constant().lastIndexOf('.') + 1));
            EnumJob was = out.putIfAbsent(k, e);
            if (was != null && !was.job().equals(e.job())) {
                clashes.add(k);
            }
        };
        List<ClassInfo> enums = a.index.classes().stream().filter(c -> c.decl().getKind() == J.ClassDeclaration.Kind.Type.Enum).toList();
        for (ClassInfo en : enums) {
            if (en.decl().getBody() == null) {
                continue;
            }
            for (var st : en.decl().getBody().getStatements()) {
                if (!(st instanceof J.EnumValueSet set)) {
                    continue;
                }
                for (J.EnumValue v : set.getEnums()) {
                    String text = v.printTrimmed();
                    ClassInfo job = null;
                    Matcher cl = CLASS_LITERAL.matcher(text);
                    while (job == null && cl.find()) {
                        job = jobNamed(jobs, cl.group(1));
                    }
                    String cron = null;
                    Matcher lit = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(text);
                    while (lit.find()) {
                        String l = lit.group(1);
                        if (job == null) {
                            job = jobNamed(jobs, l);
                        }
                        if (cron == null && CRON_SHAPE.matcher(l.strip()).matches() && l.matches(".*[0-9*?].*")) {
                            cron = l.strip();
                        }
                    }
                    if (job != null) {
                        add.accept(new EnumJob(en.simpleName() + "." + v.getName().getSimpleName(), job.fqn(), cron));
                    }
                }
            }
        }
        for (ClassInfo job : jobs.values()) {   // a job's class that refers to one constant of an enum of the repo
            if (job.decl().hasModifier(J.Modifier.Type.Abstract)) {
                continue;
            }
            String text = job.decl().printTrimmed();
            for (ClassInfo en : enums) {
                Matcher m = Pattern.compile("\\b" + Pattern.quote(en.simpleName()) + "\\.([A-Z][A-Z0-9_]*)\\b").matcher(text);
                java.util.Set<String> refs = new java.util.LinkedHashSet<>();
                while (m.find()) {
                    refs.add(m.group(1));
                }
                if (refs.size() == 1) {
                    String constant = en.simpleName() + "." + refs.iterator().next();
                    if (out.values().stream().noneMatch(e -> e.constant().equals(constant))) {
                        add.accept(new EnumJob(constant, job.fqn(), null));
                    }
                }
            }
        }
        clashes.forEach(out::remove);
        return out;
    }

    // ---- #198: from what sets a job's cron back to where the cron comes from --------------------------------------

    private static final Pattern SET_CRON = Pattern.compile("(?:setCronExpression|cronSchedule|cronScheduleNonvalidatedExpression)"
            + "\\(\\s*((?:[^()]|\\([^()]*\\))+?)\\s*\\)");
    private static final Pattern JOB_CLASS = Pattern.compile("(?:setJobClass|newJob|ofType)\\(\\s*([A-Z]\\w*)\\.class\\s*\\)");
    private static final Pattern JOB_DETAIL = Pattern.compile("(?:setJobDetail|forJob)\\(\\s*([a-z]\\w*)(?:\\(\\)\\.getObject\\(\\))?\\s*\\)");
    private static final Pattern DETAIL_NAME = Pattern.compile("(?:setName|withIdentity)\\(\\s*\"([^\"]+)\"");

    /** #208: a JobDetail a method builds: the method (its bean), the job's name, the enum constants in its data. */
    record Detail(MethodInfo method, String name, List<String> data) {
    }

    private java.util.Set<String> jobHelpers;

    /** #208: methods that build a JobDetail of the class they are given ({@code setJobClass(type)} of a parameter). */
    private java.util.Set<String> jobHelpers() {
        if (jobHelpers == null) {
            jobHelpers = dev.logast.graph.QuartzJobs.helpers(a.index);
        }
        return jobHelpers;
    }

    /** #208: the job classes (simple names) a piece of code schedules: {@code setJobClass(X.class)}, or through a helper. */
    private List<String> namedJobClasses(String body) {
        List<String> out = new ArrayList<>();
        Matcher jc = JOB_CLASS.matcher(body);
        while (jc.find()) {
            out.add(jc.group(1));
        }
        for (String h : jobHelpers()) {
            Matcher hc = Pattern.compile("\\b" + Pattern.quote(h) + "\\(\\s*([A-Z]\\w*)\\.class").matcher(body);
            while (hc.find()) {
                out.add(hc.group(1));
            }
        }
        return out;
    }

    /** #208: the JobDetails built for a job class: each method naming it (directly or through a helper), not the helper. */
    private List<Detail> details(ClassInfo job) {
        java.util.Set<String> enums = new java.util.HashSet<>();
        a.index.classes().stream().filter(x -> x.decl().getKind() == J.ClassDeclaration.Kind.Type.Enum).forEach(x -> enums.add(x.simpleName()));
        List<Detail> out = new ArrayList<>();
        for (MethodInfo m : a.index.methods()) {
            String body = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!namedJobClasses(body).contains(job.simpleName())) {
                continue;
            }
            String name = null;
            Matcher dn = DETAIL_NAME.matcher(body);
            if (dn.find()) {
                name = dn.group(1);
            } else {
                Matcher hn = Pattern.compile("\\b" + Pattern.quote(job.simpleName()) + "\\.class\\s*,\\s*\"([^\"]+)\"").matcher(body);
                if (hn.find()) {
                    name = hn.group(1);
                }
            }
            List<String> data = new ArrayList<>();
            Matcher er = Pattern.compile("\\b([A-Z]\\w*)\\.([A-Z][A-Z0-9_]*)\\b").matcher(body);
            while (er.find()) {
                if (enums.contains(er.group(1)) && !data.contains(er.group())) {
                    data.add(er.group());
                }
            }
            out.add(new Detail(m, name, data));
        }
        return out;
    }
    private static final Pattern GETTER_CHAIN = Pattern.compile("^([a-z]\\w*)((?:\\.(?:get)?\\w+\\(\\))+)$");
    private static final Pattern CONFIG_PREFIX = Pattern.compile("@ConfigurationProperties\\(\\s*(?:(?:prefix|value)\\s*=\\s*)?\"([^\"]+)\"");

    /**
     * #198: job → its triggers, found from the code that schedules it: a {@code setCronExpression(x)} (or
     * {@code cronSchedule(x)}) whose job is set beside it ({@code setJobDetail(bean)} → that bean's
     * {@code setJobClass(X.class)}, or {@code newJob(X.class)}), with {@code x} followed back: a literal or constant, a
     * {@code @Value} key, or getters on a {@code @ConfigurationProperties} object, through a list filtered by a name
     * ({@code props.getTriggers().stream().filter(t -> t.getName().equals(NAME))}) to the configuration key and its value.
     */
    private Map<String, List<Map<String, String>>> tracedSchedules(Map<String, ClassInfo> jobs, Map<String, String> props) {
        Map<String, List<Map<String, String>>> out = new LinkedHashMap<>();
        Map<String, String> prefixes = new LinkedHashMap<>();   // a properties class's simple name → its prefix
        for (ClassInfo c : a.index.classes()) {
            String head = c.decl().getLeadingAnnotations().stream().map(an -> an.printTrimmed()).reduce("", (x, y) -> x + " " + y);
            Matcher pm = CONFIG_PREFIX.matcher(head);
            if (pm.find()) {
                prefixes.put(c.simpleName(), pm.group(1));
            }
        }
        Map<String, String> byNorm = new LinkedHashMap<>();
        props.keySet().forEach(k -> byNorm.putIfAbsent(normKey(k), k));
        for (MethodInfo m : a.index.methods()) {
            String body = m.decl().getBody() == null ? "" : m.decl().getBody().printTrimmed();
            if (!body.contains("setCronExpression") && !body.contains("cronSchedule")) {
                continue;
            }
            String[] detail = new String[1];
            ClassInfo job = triggerJob(body, jobs, m.name(), detail);
            if (job == null) {
                continue;
            }
            String zone = zoneOf(m.owner(), body);   // #199: the trigger's time zone, when the code sets one
            Matcher cm = SET_CRON.matcher(body);
            while (cm.find()) {
                for (Map<String, String> t0 : cronOrigin(m, body, cm.group(1).strip(), prefixes, props, byNorm)) {
                    Map<String, String> t = new TreeMap<>(t0);
                    if (zone != null) {
                        t.put("zone", zone);
                    }
                    if (detail[0] != null) {
                        t.put("@detail", detail[0]);   // #208: which JobDetail it triggers (taken out before it is written)
                    }
                    List<Map<String, String>> list = out.computeIfAbsent(job.fqn(), x -> new ArrayList<>());
                    if (list.stream().noneMatch(o -> java.util.Objects.equals(o.get("from"), t.get("from")) && java.util.Objects.equals(o.get("cron"), t.get("cron"))
                            && java.util.Objects.equals(o.get("@detail"), t.get("@detail")))) {
                        list.add(t);
                    }
                }
            }
        }
        return out;
    }

    private static final Pattern SET_ZONE = Pattern.compile("(?:setTimeZone|inTimeZone)\\(\\s*((?:[^()]|\\([^()]*\\))+?)\\s*\\)");
    private static final Pattern ZONE_LITERAL = Pattern.compile("\"((?:[A-Z][A-Za-z]+/[A-Za-z_+-]+(?:/[A-Za-z_]+)?)|UTC|GMT|Z)\"");

    /**
     * #199: the time zone a trigger method sets ({@code setTimeZone(X)}, {@code inTimeZone(X)}): a literal in it
     * ({@code TimeZone.getTimeZone("Europe/London")}, {@code ZoneId.of(…)}), or a constant defined so in the repo.
     */
    private String zoneOf(ClassInfo owner, String body) {
        Matcher z = SET_ZONE.matcher(body);
        if (!z.find()) {
            return null;
        }
        String arg = z.group(1).strip();
        Matcher lit = ZONE_LITERAL.matcher(arg);
        if (lit.find()) {
            return lit.group(1);
        }
        String name = arg.substring(arg.lastIndexOf('.') + 1);
        if (!name.matches("[A-Za-z_]\\w*")) {
            return null;
        }
        Pattern def = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*([^;]+);");
        List<String> texts = new ArrayList<>(List.of(owner.file().text()));
        a.index.classes().forEach(c -> texts.add(c.file().text()));
        for (String text : texts) {
            Matcher d = def.matcher(text);
            if (d.find()) {
                Matcher l = ZONE_LITERAL.matcher(d.group(1));
                if (l.find()) {
                    return l.group(1);
                }
            }
        }
        return null;
    }

    /** The job a trigger is for: a class literal in the method, or the bean its JobDetail parameter names. */
    /** The job a trigger's code schedules; {@code detail[0]} gets the method building its JobDetail (#208). */
    private ClassInfo triggerJob(String body, Map<String, ClassInfo> jobs, String own, String[] detail) {
        for (String n : namedJobClasses(body)) {
            ClassInfo j = jobBySimpleName(jobs, n);
            if (j != null) {
                detail[0] = own;
                return j;
            }
        }
        Matcher jd = JOB_DETAIL.matcher(body);
        while (jd.find()) {
            String bean = jd.group(1);
            for (MethodInfo other : a.index.methods()) {
                if (other.name().equals(bean) && other.decl().getBody() != null) {
                    for (String n : namedJobClasses(other.decl().getBody().printTrimmed())) {
                        ClassInfo j = jobBySimpleName(jobs, n);
                        if (j != null) {
                            detail[0] = bean;
                            return j;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static ClassInfo jobBySimpleName(Map<String, ClassInfo> jobs, String simple) {
        return jobs.values().stream().filter(j -> j.simpleName().equals(simple)).findFirst().orElse(null);
    }

    private static String normKey(String key) {
        return key.toLowerCase(Locale.ROOT).replaceAll("[-_]", "");
    }

    /** Where a cron expression in code comes from: each {cron, from, name?} it can be. */
    private List<Map<String, String>> cronOrigin(MethodInfo m, String body, String expr, Map<String, String> prefixes,
                                                 Map<String, String> props, Map<String, String> byNorm) {
        List<Map<String, String>> out = new ArrayList<>();
        if (expr.startsWith("\"") && expr.endsWith("\"")) {
            out.add(Map.of("cron", expr.substring(1, expr.length() - 1), "from", "code"));
            return out;
        }
        if (expr.matches("[A-Z][A-Z0-9_]*|\\w+\\.[A-Z][A-Z0-9_]*")) {
            String v = constant(m.owner(), expr);
            if (v != null) {
                out.add(Map.of("cron", v, "from", "constant " + expr));
            }
            return out;
        }
        Matcher g = GETTER_CHAIN.matcher(expr.replaceAll("\\s+", ""));
        String var;
        List<String> chain = new ArrayList<>();
        if (g.matches()) {
            var = g.group(1);
            for (String part : g.group(2).split("\\.")) {
                if (!part.isEmpty()) {
                    chain.add(segment(part));
                }
            }
        } else if (expr.matches("[a-z]\\w*")) {
            var = expr;
        } else {
            return out;
        }
        // a @Value field or parameter: its key
        Matcher val = Pattern.compile("@Value\\(\\s*\"\\$\\{([^}:]+)(?::[^}]*)?}\"\\s*\\)[^;,)]*\\b" + Pattern.quote(var) + "\\b")
                .matcher(m.decl().printTrimmed() + "\n" + m.owner().decl().printTrimmed());
        if (chain.isEmpty() && val.find()) {
            String v = props.get(val.group(1).strip());
            if (v != null) {
                out.add(Map.of("cron", v, "from", val.group(1).strip()));
            }
            return out;
        }
        for (String[] base : bases(m, body, var, prefixes, props, byNorm)) {   // {key prefix, name or null}
            String key = byNorm.get(normKey(base[0] + (chain.isEmpty() ? "" : "." + String.join(".", chain))));
            if (key != null && props.get(key) != null) {
                Map<String, String> t = new TreeMap<>();
                t.put("cron", props.get(key).strip());
                t.put("from", key);
                if (base[1] != null) {
                    t.put("name", base[1]);
                }
                out.add(t);
            }
        }
        return out;
    }

    /** The configuration entries a variable stands for: {key, its name when chosen by name}. */
    private List<String[]> bases(MethodInfo m, String body, String var, Map<String, String> prefixes, Map<String, String> props,
                                 Map<String, String> byNorm) {
        List<String[]> out = new ArrayList<>();
        Matcher decl = Pattern.compile("\\b[\\w.<>]+\\s+" + Pattern.quote(var) + "\\s*=\\s*([^;]+);", Pattern.DOTALL).matcher(body);
        if (decl.find()) {   // a local: from a list of the properties, perhaps filtered by a name
            String init = decl.group(1).replaceAll("\\s+", "");
            Matcher list = Pattern.compile("^([a-z]\\w*)((?:\\.(?:get)?\\w+\\(\\))+?)\\.stream\\(\\)").matcher(init);
            if (list.find()) {
                List<String> chain = new ArrayList<>();
                for (String part : list.group(2).split("\\.")) {
                    if (!part.isEmpty()) {
                        chain.add(segment(part));
                    }
                }
                for (String[] b : bases(m, body, list.group(1), prefixes, props, byNorm)) {
                    String listKey = b[0] + "." + String.join(".", chain);
                    Matcher f = Pattern.compile("\\.(?:get)?(\\w+)\\(\\)\\.equals\\(([^()]+)\\)").matcher(init);
                    String field = null;
                    String wanted = null;
                    if (f.find()) {
                        field = segment(f.group(1) + "()");
                        String arg = f.group(2);
                        wanted = arg.startsWith("\"") ? arg.substring(1, arg.length() - 1) : constant(m.owner(), arg);
                    }
                    for (int i = 0; i < 100; i++) {
                        String element = listKey + "[" + i + "]";
                        if (byNorm.keySet().stream().noneMatch(k -> k.startsWith(normKey(element) + "."))) {
                            break;
                        }
                        String nameKey = field == null ? null : byNorm.get(normKey(element + "." + field));
                        String name = nameKey == null ? null : props.get(nameKey);
                        if (wanted == null || wanted.equals(name)) {
                            out.add(new String[]{elementKey(byNorm, element), name});
                        }
                    }
                }
                return out;
            }
            Matcher chainInit = GETTER_CHAIN.matcher(init);
            if (chainInit.matches()) {
                List<String> chain = new ArrayList<>();
                for (String part : chainInit.group(2).split("\\.")) {
                    if (!part.isEmpty()) {
                        chain.add(segment(part));
                    }
                }
                for (String[] b : bases(m, body, chainInit.group(1), prefixes, props, byNorm)) {
                    out.add(new String[]{b[0] + "." + String.join(".", chain), b[1]});
                }
                return out;
            }
        }
        // a field or parameter of a @ConfigurationProperties type
        String declared = m.decl().printTrimmed() + "\n" + m.owner().decl().printTrimmed();
        Matcher typed = Pattern.compile("\\b([A-Z][\\w.]*)\\s+" + Pattern.quote(var) + "\\s*[;,)=]").matcher(declared);
        while (typed.find()) {
            String type = typed.group(1).substring(typed.group(1).lastIndexOf('.') + 1);
            String prefix = prefixes.get(type);
            if (prefix != null) {
                out.add(new String[]{prefix, null});
                return out;
            }
        }
        return out;
    }

    /** The configuration's own spelling of an element key ({@code a.b[0]}), for the evidence. */
    private static String elementKey(Map<String, String> byNorm, String element) {
        String norm = normKey(element);
        int parts = element.split("\\.").length;
        return byNorm.entrySet().stream().filter(e -> e.getKey().startsWith(norm + ".")).findFirst()
                .map(e -> String.join(".", java.util.Arrays.asList(e.getValue().split("\\.")).subList(0, parts))).orElse(element);
    }

    /** {@code getCron()} → {@code cron}, {@code retryPeriodInMs()} → {@code retryPeriodInMs}. */
    private static String segment(String getter) {
        String n = getter.replaceAll("\\(\\)$", "");
        if (n.startsWith("get") && n.length() > 3 && Character.isUpperCase(n.charAt(3))) {
            n = n.substring(3);
        }
        return Character.toLowerCase(n.charAt(0)) + n.substring(1);
    }

    /** #197: job → the triggers its configuration lists (base files). */
    private final Map<String, List<Map<String, String>>> configTriggers = new LinkedHashMap<>();

    /** The entry a key is part of: {@code a.b[2]} → {@code a.b}, {@code a.b.c} → {@code a.b}; null at the top. */
    private static String parentKey(String key) {
        if (key.endsWith("]")) {
            int i = key.lastIndexOf('[');
            return i > 0 ? parentKey2(key.substring(0, i)) : null;
        }
        return parentKey2(key);
    }

    private static String parentKey2(String key) {
        int dot = key.lastIndexOf('.');
        return dot > 0 ? key.substring(0, dot) : null;
    }

    /** The job a configuration value names: its class, simple name, bean name, a key like {@code cleanup-job}, or an enum constant. */
    private ClassInfo jobNamed(Map<String, ClassInfo> jobs, String value) {
        if (value == null || value.isBlank() || value.length() > 200) {
            return null;
        }
        String v = value.strip();
        String norm = norm(v);
        EnumJob ej = enumJobs.get(norm);
        if (ej != null && jobs.containsKey(ej.job())) {
            return jobs.get(ej.job());
        }
        for (ClassInfo c : jobs.values()) {
            if (c.decl().hasModifier(J.Modifier.Type.Abstract)) {
                continue;
            }
            String simple = c.simpleName().toLowerCase(Locale.ROOT);
            if (v.equals(c.fqn()) || norm.equals(simple) || (simple.endsWith("job") && simple.length() > 3
                    && norm.equals(simple.substring(0, simple.length() - 3)))) {
                return c;
            }
        }
        return null;
    }

    /** A string constant's value: {@code NAME = "…"} in the class's file (or {@code Other.NAME} in the repo). */
    private String constant(ClassInfo owner, String ref) {
        String name = ref.substring(ref.lastIndexOf('.') + 1);
        Pattern def = Pattern.compile("\\b" + Pattern.quote(name) + "\\s*=\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
        Matcher mm = def.matcher(owner.file().text());
        if (mm.find()) {
            return mm.group(1);
        }
        if (ref.contains(".")) {
            String cls = ref.substring(0, ref.lastIndexOf('.'));
            String simple = cls.substring(cls.lastIndexOf('.') + 1);
            for (ClassInfo c : a.index.classes()) {
                if (c.simpleName().equals(simple)) {
                    Matcher m2 = def.matcher(c.file().text());
                    if (m2.find()) {
                        return m2.group(1);
                    }
                }
            }
        }
        return null;
    }

    // ---- libraries ----------------------------------------------------------------------------------------------------

    /** group:artifact → version, from the jar paths of the classpath (Gradle's cache or a Maven repository). */
    Map<String, String> libraries() {
        Map<String, String> out = new TreeMap<>();
        for (Path p : classpath) {
            String s = p.toString().replace('\\', '/');
            Matcher g = GRADLE_JAR.matcher(s);
            if (g.matches()) {
                out.putIfAbsent(g.group(1) + ":" + g.group(2), g.group(3));
                continue;
            }
            Matcher mv = MAVEN_JAR.matcher(s);
            if (mv.matches()) {
                out.putIfAbsent(mv.group(1).replace('/', '.') + ":" + mv.group(2), mv.group(3));
            }
        }
        return out;
    }

    private static final Pattern JIB_IMAGE = Pattern.compile("(?s)\\bto\\s*\\{[^}]*?\\bimage\\s*(?:=|\\.set\\()\\s*[\"']([^\"']+)[\"']"
            + "|jib\\.to\\.image\\s*(?:=|\\.set\\()\\s*[\"']([^\"']+)[\"']");
    private static final Pattern BOOT_IMAGE = Pattern.compile("(?s)bootBuildImage\\s*(?:\\{|\\([^)]*\\)\\s*\\{)[^}]*?\\bimageName\\s*(?:=|\\.set\\()\\s*[\"']([^\"']+)[\"']");

    /** #161: the image the build pushes, when it says so (Jib's {@code to.image}, {@code bootBuildImage}'s imageName). */
    public static String builtImage(Path root) {
        for (String f : List.of("build.gradle.kts", "build.gradle")) {
            Path p = root.resolve(f);
            if (!Files.isRegularFile(p)) {
                continue;
            }
            String text;
            try {
                text = Files.readString(p);
            } catch (java.io.IOException e) {
                return null;
            }
            for (Pattern pt : List.of(JIB_IMAGE, BOOT_IMAGE)) {
                Matcher m = pt.matcher(text);
                if (m.find()) {
                    String image = m.group(1) != null ? m.group(1) : m.groupCount() >= 2 ? m.group(2) : null;
                    return image == null || image.contains("$") ? null : image;
                }
            }
        }
        return null;
    }

    private static String buildFile(Path root) {
        for (String f : List.of("build.gradle.kts", "build.gradle", "pom.xml")) {
            if (Files.isRegularFile(root.resolve(f))) {
                return f;
            }
        }
        return "build.gradle.kts";
    }

    // ---- helpers ------------------------------------------------------------------------------------------------------

    private static Integer line(int line) {
        return line > 0 ? line : null;
    }

    private static List<String> strings(J.Annotation an) {
        List<String> out = new ArrayList<>();
        Annotations.rawAttribute(an, "value").ifPresent(raw -> {
            Matcher m = QUOTED.matcher(raw);
            while (m.find()) {
                out.add(m.group(1));
            }
        });
        return out;
    }

    private static String unquote(String raw) {
        String s = raw.strip();
        return s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"") ? s.substring(1, s.length() - 1) : s;
    }

    /** Collects facts, drops repeats and writes them sorted: the same code always gives the same file. */
    private static final class Sorted implements FactSink {
        private final Map<String, Node> nodes = new TreeMap<>();
        private final Map<String, Edge> edges = new TreeMap<>();

        @Override
        public void node(Node n) {
            nodes.putIfAbsent(n.id() + "\u0000" + n.env(), n);
        }

        @Override
        public void edge(Edge e) {
            String key = e.from() + "\u0000" + e.kind() + "\u0000" + e.to() + "\u0000" + e.env() + "\u0000"
                    + (e.evidence() == null ? "" : e.evidence().file() + ":" + e.evidence().line());
            edges.putIfAbsent(key, e);
        }

        void flush(FactSink out) {
            nodes.values().forEach(out::node);
            edges.values().forEach(out::edge);
        }
    }
}

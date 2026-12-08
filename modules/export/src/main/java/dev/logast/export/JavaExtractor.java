package dev.logast.export;

import dev.logast.Analysis;
import dev.logast.facts.Edge;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;
import dev.logast.export.ServiceSurface;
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
        return surface.application() != null ? surface.application() : dev.logast.Repos.name(root);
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
        if (!ServerKeys.runnable(a)) {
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
        ServerKeys.kafkaPropertiesKeys(a).stream().map(k -> "${" + k + "}").filter(t -> !bootstrap.contains(t)).forEach(bootstrap::add);
        if (!bootstrap.isEmpty()) {
            attrs.put("kafkaBootstrap", bootstrap);
        }
        List<String> datasources = new ArrayList<>(ServerKeys.datasourceKeys(a));
        ServerKeys.configDatasourceKeys(root).stream().filter(k -> !datasources.contains(k)).forEach(datasources::add);
        // #391: a URL the code hands to HikariConfig.setJdbcUrl or DataSourceBuilder.url: the key it comes from
        for (String t : ServiceSurface.datasourceUrls(a, scan)) {
            java.util.regex.Matcher key = java.util.regex.Pattern.compile("^\\$\\{([^}:]+)(?::[^}]*)?}$").matcher(t.strip());
            if (key.matches() && !datasources.contains(key.group(1)) && !ServerKeys.SERVER_KEYS.contains(key.group(1))) {
                datasources.add(key.group(1));
            }
        }
        if (!datasources.isEmpty()) {
            attrs.put("datasourceKeys", datasources);
        }
        List<String> serverTexts = new ArrayList<>(ServerKeys.SERVER_KEYS.stream().map(k -> "${" + k + "}").toList());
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

    private static final java.util.regex.Pattern PLACEHOLDER_KEY = java.util.regex.Pattern.compile("\\$\\{([^}:${]+)");

    /**
     * #365: the configuration keys a cron reads (and the keys their values read, a few levels deep), each with its value
     * in the base config ({@code base}) and in every profile that sets another: the knowledge base resolves them per
     * environment with the deployment's env vars and active profiles.
     */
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
        QuartzSchedules q = new QuartzSchedules(a, root);
        Map<String, String> crons = q.quartzSchedules(jobs);
        Map<String, QuartzSchedules.EnumJob> enumJobs = q.readEnumJobs(jobs);   // #190: enum constants that carry a job's metadata
        Map<String, List<Map<String, String>>> traced = new LinkedHashMap<>(q.tracedSchedules(jobs, root == null ? Map.of()
                : dev.logast.SpringProperties.read(root)));   // #198: from setCronExpression back to the configuration
        // #217: what following the code finds (bound configuration → triggers → jobs, a listener's chain) wins
        List<QuartzTrace.Run> runs = QuartzTrace.runs(a.index, root == null ? Map.of() : dev.logast.SpringProperties.read(root));
        QuartzTrace.triggersByJob(runs).forEach(traced::put);
        unresolvedTriggers(svc, service, sink, runs);
        Map<String, Map<String, String>> fromConfig = q.configSchedules(jobs);   // #189: application.yml, per profile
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
            List<QuartzSchedules.Detail> details = q.details(c);
            boolean several = details.size() > 1 && details.stream().allMatch(x -> x.name() != null)
                    && details.stream().map(QuartzSchedules.Detail::name).distinct().count() == details.size();
            for (QuartzSchedules.Detail d : several ? details : java.util.Collections.<QuartzSchedules.Detail>singletonList(null)) {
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
                    q.configTriggers.put(c.fqn(), new ArrayList<>(fromCode));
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
            QuartzSchedules.EnumJob ej = enumJobs.values().stream().filter(e -> e.job().equals(c.fqn())).findFirst().orElse(null);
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
            List<Map<String, String>> triggers = ownTriggers != null ? ownTriggers : q.configTriggers.getOrDefault(c.fqn(), List.of());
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
    static List<String> profiles(Path root) {
        return dev.logast.SpringProperties.profiles(root);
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

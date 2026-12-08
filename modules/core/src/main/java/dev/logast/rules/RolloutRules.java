package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class RolloutRules extends ResilienceSupport {
    RolloutRules(RuleContext ctx) {
        super(ctx);
    }

    // ---- rollout and readiness (#29, #30) ------------------------------------------------------

    /** The service's @SpringBootApplication class (the first, sorted by path), or null for a library. */
    private ClassInfo bootApplication() {
        return ctx.a.index.classes().stream()
                .filter(c -> c.decl().getLeadingAnnotations().stream().anyMatch(a -> Annotations.is(a, SPRING_BOOT_APPLICATION)))
                .min(Comparator.comparing(c -> c.file().relPath())).orElse(null);
    }

    /** The comma-separated or list values of {@code key} ({@code key: a,b} or {@code key: [a, b]}), as written. */
    private List<String> values(String key) {
        String want = key.replace("-", "").toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        ctx.a.springProperties.forEach((k, v) -> {
            String norm = k.replace("-", "").toLowerCase(Locale.ROOT);
            if (norm.equals(want) || norm.matches(java.util.regex.Pattern.quote(want) + "\\[\\d+]")) {
                Arrays.stream(v.split(",")).map(String::strip).filter(x -> !x.isEmpty()).forEach(out::add);
            }
        });
        return out;
    }

    /** Where the Spring configuration sets {@code key}: the config file and line, else the service's YAML at line 1. */
    private String[] configLine(String key) {
        java.nio.file.Path dir = dev.logast.SpringProperties.appResources(ctx.a.project.root());
        String leaf = key.substring(key.lastIndexOf('.') + 1);
        if (dir != null) {
            for (String name : dev.logast.SpringProperties.FILES.reversed()) {   // the file that wins first
                java.nio.file.Path f = dir.resolve(name);
                if (!java.nio.file.Files.exists(f)) {
                    continue;
                }
                String[] lines = SetupSupport.read(f).split("\n", -1);
                for (int i = 0; i < lines.length; i++) {
                    String l = lines[i].strip();
                    if (name.endsWith(".properties") ? l.startsWith(key + "=") || l.startsWith(key + " ") || l.startsWith(key + ":")
                            : l.startsWith(leaf + ":") || l.startsWith(key + ":")) {
                        return new String[]{ctx.a.project.root().relativize(f).toString().replace('\\', '/'), String.valueOf(i + 1)};
                    }
                }
            }
        }
        return new String[]{ServiceYaml.path(ctx), "1"};
    }

    /**
     * SHUTDOWN_NOT_GRACEFUL (#29, #90 item 2). "Graceful shutdown is enabled by default with all three embedded web
     * servers (Jetty, Reactor Netty, and Tomcat) and with both reactive and servlet-based web applications"; it is
     * disabled with {@code server.shutdown: immediate}, and the grace period is
     * {@code spring.lifecycle.timeout-per-shutdown-phase} (Spring Boot reference, "Graceful Shutdown",
     * docs.spring.io/spring-boot/reference/web/graceful-shutdown.html; default 30s, application properties appendix,
     * 3.5 and 4.x). Reported: a web service that turns it off, and a shutdown phase shorter than a timeout the
     * configuration gives running work (HTTP read timeout, MVC async request timeout, transaction timeout), which then
     * is cut off at shutdown. The query timeout logast writes (resilience.dbQueryTimeout) is a stop for "forever", not
     * how long work takes, so it is not compared. Service-level: only with a @SpringBootApplication.
     */
    void shutdown() {
        if (bootApplication() == null) {
            return;
        }
        boolean web = ctx.a.entrypoints.stream().anyMatch(ep -> ep.kind() == Entrypoint.Kind.HTTP);
        if (web && "immediate".equalsIgnoreCase(value("server.shutdown"))) {
            String[] at = configLine("server.shutdown");
            ctx.order(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "shutdown-immediate").at(at[0], Integer.parseInt(at[1]))
                    .title("server.shutdown: immediate turns graceful shutdown off: every rollout, restart or scale-down cuts "
                            + "off the requests still running (Spring Boot shuts down gracefully by default)")
                    .suggestion("Remove server.shutdown: immediate (graceful is the default for Tomcat, Jetty and Reactor "
                            + "Netty): the web server then stops taking new requests and lets running ones finish within "
                            + "spring.lifecycle.timeout-per-shutdown-phase (30s by default).")
                    .basis("the service has HTTP endpoints and its Spring configuration sets server.shutdown: immediate")
                    .doneWhen("server.shutdown is not immediate in the Spring configuration");
        }
        String phaseValue = value("spring.lifecycle.timeout-per-shutdown-phase");
        Long phase = phaseValue == null ? Long.valueOf(30_000) : durationMillis(phaseValue, false);
        if (phase == null) {
            return;
        }
        String longest = null;
        long longestMs = 0;
        List<String[]> bounds = new ArrayList<>();   // key, value, seconds by default
        ctx.a.springProperties.forEach((k, v) -> {
            if (k.matches("spring\\.http\\.clients?\\.(?:[a-z-]+\\.)*read-timeout") || k.equals("spring.mvc.async.request-timeout")) {
                bounds.add(new String[]{k, v, "ms"});
            }
        });
        if (value("spring.transaction.default-timeout") != null) {
            bounds.add(new String[]{"spring.transaction.default-timeout", value("spring.transaction.default-timeout"), "s"});
        }
        for (String[] bound : bounds) {
            Long ms = durationMillis(bound[1], bound[2].equals("s"));
            if (ms != null && ms > longestMs) {
                longestMs = ms;
                longest = bound[0] + " = " + bound[1];
            }
        }
        if (longest == null || longestMs <= phase) {
            return;
        }
        String[] at = phaseValue == null ? new String[]{ServiceYaml.path(ctx), "1"} : configLine("spring.lifecycle.timeout-per-shutdown-phase");
        ctx.order(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "shutdown-phase").at(at[0], Integer.parseInt(at[1]))
                .title("Shutdown waits " + (phaseValue == null ? "30s (spring.lifecycle.timeout-per-shutdown-phase, the default)"
                        : phaseValue + " (spring.lifecycle.timeout-per-shutdown-phase)") + ", less than the service lets work "
                        + "run (" + longest + "): work still running when a rollout stops the instance is cut off")
                .suggestion("Raise spring.lifecycle.timeout-per-shutdown-phase above the longest request or transaction, and "
                        + "the platform's grace period with it (Kubernetes kills the pod after terminationGracePeriodSeconds, "
                        + "30s by default); or lower that timeout.")
                .basis("timeout-per-shutdown-phase " + (phaseValue == null ? "is not set (30s)" : "is " + phaseValue)
                        + "; the longest timeout the Spring configuration sets for requests and transactions is " + longest)
                .doneWhen("spring.lifecycle.timeout-per-shutdown-phase (30s when not set) is at least as long as every "
                        + "HTTP client read timeout, spring.mvc.async.request-timeout and spring.transaction.default-timeout "
                        + "in the Spring configuration");
    }

    /** Health indicators of systems outside the instance (Spring Boot's auto-configured indicator names). */
    private static final Set<String> EXTERNAL_INDICATORS = Set.of("db", "r2dbc", "redis", "mongo", "rabbit", "jms",
            "elasticsearch", "cassandra", "couchbase", "neo4j", "ldap", "mail", "hazelcast", "influxdb", "solr", "*");

    /**
     * HEALTH_PROBE_MISCONFIGURED and READINESS_WITHOUT_DATABASE (#30, #90 item 2), from Spring Boot reference,
     * "Kubernetes Probes" (docs.spring.io/spring-boot/reference/actuator/endpoints.html):
     * <ul>
     *   <li>the liveness/readiness groups are on by default in Boot 4 (management.endpoint.health.probes.enabled
     *       defaults to true) and on Kubernetes in Boot 3 ("automatically enabled only if the application runs in a
     *       Kubernetes environment"); an explicit false switches them off on Kubernetes too
     *       (AvailabilityProbesAutoConfiguration.ProbesCondition, 3.5): reported;</li>
     *   <li>"The liveness probe should not depend on health checks for external systems": a database, broker or cache
     *       in the liveness group restarts every instance when it is down: reported;</li>
     *   <li>"Spring Boot does not add other health indicators to these groups"; whether readiness includes a shared
     *       database is "a judgement call": a low-severity report asking for the decision, never written by logast.</li>
     * </ul>
     * Service-level: only with a @SpringBootApplication, and the readiness note only with Actuator (on the classpath or
     * configured under management.*).
     */
    void probes() {
        if (bootApplication() == null) {
            return;
        }
        String enabledKey = value("management.endpoint.health.probes.enabled") != null ? "management.endpoint.health.probes.enabled"
                : value("management.health.probes.enabled") != null ? "management.health.probes.enabled" : null;
        boolean disabled = enabledKey != null && "false".equalsIgnoreCase(value(enabledKey));
        if (ctx.enabled(RuleCatalog.HEALTH_PROBE_MISCONFIGURED) && disabled) {
            String[] at = configLine(enabledKey);
            ctx.order(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "probes-disabled").at(at[0], Integer.parseInt(at[1]))
                    .title(enabledKey + ": false switches the liveness and readiness groups off, on Kubernetes too: "
                            + "/actuator/health/liveness and /readiness disappear, and probes pointed at /actuator/health "
                            + "restart or unroute the instance whenever any dependency is down")
                    .suggestion("Remove the property (the probe groups are on by default in Spring Boot 4 and on Kubernetes in "
                            + "Spring Boot 3), and point the platform's liveness and readiness probes at "
                            + "/actuator/health/liveness and /actuator/health/readiness.")
                    .basis("the Spring configuration sets " + enabledKey + ": false")
                    .doneWhen(enabledKey + " is not false in the Spring configuration");
        }
        List<String> liveness = values("management.endpoint.health.group.liveness.include");
        List<String> external = liveness.stream().filter(i -> EXTERNAL_INDICATORS.contains(i.toLowerCase(Locale.ROOT))).toList();
        if (ctx.enabled(RuleCatalog.HEALTH_PROBE_MISCONFIGURED) && !external.isEmpty()) {
            String[] at = configLine("management.endpoint.health.group.liveness.include");
            ctx.order(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "liveness-external").at(at[0], Integer.parseInt(at[1]))
                    .title("The liveness group includes " + String.join(", ", external) + ": when that system is down, every "
                            + "instance fails liveness and is restarted, which does not bring it back (liveness should not "
                            + "depend on external systems)")
                    .suggestion("Keep liveness to the instance itself (management.endpoint.health.group.liveness.include: "
                            + "livenessState); if the dependency should take the instance out of traffic, put it in the "
                            + "readiness group instead.")
                    .basis("management.endpoint.health.group.liveness.include lists " + String.join(", ", external))
                    .doneWhen("management.endpoint.health.group.liveness.include names none of "
                            + String.join(", ", new TreeSet<>(EXTERNAL_INDICATORS)));
        }
        List<String> readiness = values("management.endpoint.health.group.readiness.include");
        if (ctx.enabled(RuleCatalog.READINESS_WITHOUT_DATABASE) && !disabled && actuator() && usesDatabase()
                && readiness.stream().noneMatch(i -> i.equalsIgnoreCase("db") || i.equals("*"))) {
            ctx.order(RuleCatalog.READINESS_WITHOUT_DATABASE, "readiness-db").at(ServiceYaml.path(ctx), 1)
                    .title("The readiness group does not include the database (db): an instance that lost its database keeps "
                            + "receiving traffic and fails it (Spring Boot adds no other checks to readiness by default)")
                    .suggestion("Decide, as the Spring Boot reference puts it a judgement call: include it "
                            + "(management.endpoint.health.group.readiness.include: readinessState,db), and with a database "
                            + "every instance shares, all go out of service together while it is down; or leave it out and "
                            + "handle the failures in the callers, then switch this rule off for the service "
                            + "(rules: {READINESS_WITHOUT_DATABASE: {enabled: false}} in logast.yaml).")
                    .basis("the service uses a database (JDBC / JPA) and Actuator, and "
                            + (readiness.isEmpty() ? "management.endpoint.health.group.readiness.include is not set"
                            : "management.endpoint.health.group.readiness.include is " + String.join(",", readiness)))
                    .doneWhen("management.endpoint.health.group.readiness.include names db, or the rule is switched off in "
                            + "logast.yaml");
        }
    }

    /** Spring Boot Actuator: on the classpath (Boot 4 or Boot 3 location of the health endpoint) or configured. */
    private boolean actuator() {
        var probe = ctx.a.project.probe();
        return probe.hasClass("org.springframework.boot.health.actuate.endpoint.HealthEndpoint")
                || probe.hasClass("org.springframework.boot.actuate.health.HealthEndpoint")
                || ctx.a.springProperties.keySet().stream().anyMatch(k -> k.startsWith("management.endpoint.")
                || k.startsWith("management.endpoints.") || k.startsWith("management.health."));
    }

    /**
     * A relational database: a JdbcTemplate / JdbcClient / DataSource field, JPA, or @Transactional methods (Spring
     * Boot's auto-configured transaction manager is the DataSource's or JPA's).
     */
    private boolean usesDatabase() {
        if (ctx.methods().stream().anyMatch(m -> TRANSACTIONAL.stream().anyMatch(m::hasAnnotation))) {
            return true;
        }
        return ctx.methodsOwners().stream().anyMatch(c -> usesJpa(c) || c.decl().getBody().getStatements().stream()
                .anyMatch(s -> s instanceof J.VariableDeclarations vd && (JDBC_TYPES.stream().anyMatch(t -> TypeUtils.isAssignableTo(t, vd.getType()))
                        || TypeUtils.isOfClassType(vd.getType(), "javax.sql.DataSource"))));
    }
}

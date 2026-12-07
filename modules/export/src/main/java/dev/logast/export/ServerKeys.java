package dev.logast.export;

import dev.logast.Analysis;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.J;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #370, #383, #391: which configuration keys name the servers a Java service connects to, by Spring Boot's and
 * Micronaut's documented conventions and the code's own datasources and Kafka properties; and whether the code is an
 * application at all (a library runs nowhere). The knowledge base resolves the keys per environment.
 */
final class ServerKeys {
    private ServerKeys() {
    }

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

    /** #370: the Spring Boot keys that name a server the service connects to (the knowledge base's Servers reads them). */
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
        for (String profile : JavaExtractor.profiles(root)) {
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
}

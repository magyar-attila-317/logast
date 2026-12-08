package dev.logast.rules;

import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.stream.Stream;

/** #398: what the {@code resilience} rules share: the rule context and a few readers of configuration and annotations. */
abstract class ResilienceSupport {

    final RuleContext ctx;

    ResilienceSupport(RuleContext ctx) {
        this.ctx = ctx;
    }

    static String simpleName(String fqn) {
        return fqn.substring(fqn.lastIndexOf('.') + 1);
    }

    /**
     * #271: a timeout changes what a request returns (an error instead of a late answer), so logast writes only one the
     * team chose in its policy (logast.yaml or a layer it extends). Otherwise the order stays a proposal: the value,
     * why, and the line that applies it.
     *
     * @return true when the team chose {@code setting}: write it
     */
    boolean proposedOnly(OrderBuilder b, String setting, String proposal) {
        if (java.util.Arrays.stream(setting.split(" / ")).allMatch(ctx.policy.resilience()::chose)) {
            return true;
        }
        b.suggestion("Proposed: " + proposal + ". It changes what a slow call or query returns (an error instead of waiting), "
                + "so logast does not set it on its own: to apply it, choose the value in logast.yaml (resilience: "
                + setting.replace(" / ", ", ") + ") and run apply again.");
        return false;
    }

    // ---- database --------------------------------------------------------------------------------

    static final List<String> JDBC_TYPES = List.of("org.springframework.jdbc.core.JdbcOperations",
            "org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations", "org.springframework.jdbc.core.simple.JdbcClient");

    /** An @Entity, a class holding an EntityManager, or a Spring Data JPA repository. */
    boolean usesJpa(ClassInfo c) {
        String text = c.file().text();
        boolean imported = text.contains("import jakarta.persistence.") || text.contains("import javax.persistence.");
        boolean entity = c.decl().getLeadingAnnotations().stream().anyMatch(a -> (Annotations.is(a, "jakarta.persistence.Entity")
                || Annotations.is(a, "javax.persistence.Entity"))
                && (imported || a.getType() != null && !(a.getType() instanceof JavaType.Unknown)));
        if (entity || c.type() != null && TypeUtils.isAssignableTo("org.springframework.data.jpa.repository.JpaRepository", c.type())) {
            return true;
        }
        return c.decl().getBody().getStatements().stream().anyMatch(s -> s instanceof J.VariableDeclarations vd
                && (TypeUtils.isOfClassType(vd.getType(), "jakarta.persistence.EntityManager")
                || imported && vd.getTypeExpression() != null && vd.getTypeExpression().printTrimmed().equals("EntityManager")));
    }

    /** A duration as Spring Boot writes it (5m, 30s, 500ms, PT5M; no unit = seconds) in milliseconds; null if unreadable. */
    static Long millis(String duration) {
        String d = duration.strip().toLowerCase(Locale.ROOT);
        try {
            if (d.startsWith("p")) {
                return java.time.Duration.parse(d.toUpperCase(Locale.ROOT)).toMillis();
            }
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("(\\d+)\\s*(ms|s|m|h|d)?").matcher(d);
            if (!m.matches()) {
                return null;
            }
            long n = Long.parseLong(m.group(1));
            return switch (m.group(2) == null ? "s" : m.group(2)) {
                case "ms" -> n;
                case "m" -> n * 60_000;
                case "h" -> n * 3_600_000;
                case "d" -> n * 86_400_000;
                default -> n * 1000;
            };
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---- remote calls inside a transaction -------------------------------------------------------

    static final List<String> TRANSACTIONAL = List.of("org.springframework.transaction.annotation.Transactional",
            "jakarta.transaction.Transactional");

    // ---- retry annotations that do nothing ------------------------------------------------------

    static final String RESILIENCE_PKG = ResilienceActivation.RESILIENCE_PKG;
    static final String SPRING_RETRY_PKG = ResilienceActivation.SPRING_RETRY_PKG;

    static final String SPRING_BOOT_APPLICATION = "org.springframework.boot.autoconfigure.SpringBootApplication";

    /**
     * The annotation's fully qualified name: its resolved type, else (the library is not on the classpath) the package
     * the file imports it from. Both libraries name their annotation {@code @Retryable}, so the simple name is not enough.
     */
    static String annotationFqn(J.Annotation a, SourceFileInfo f) {
        JavaType.FullyQualified t = TypeUtils.asFullyQualified(a.getType());
        if (t != null && !(a.getType() instanceof JavaType.Unknown)) {
            return t.getFullyQualifiedName();
        }
        String simple = a.getSimpleName();
        String written = a.getAnnotationType().printTrimmed();
        for (String pkg : List.of(RESILIENCE_PKG, SPRING_RETRY_PKG)) {
            if (written.equals(pkg + simple) || f.text().contains("import " + pkg + simple + ";")
                    || f.text().contains("import " + pkg + "*;")) {
                return pkg + simple;
            }
        }
        return null;
    }

    /** The Spring configuration sets {@code key} (relaxed binding: kebab-case, camelCase). */
    boolean property(String key) {
        String want = key.replace("-", "").toLowerCase(Locale.ROOT);
        // a map key may be written in brackets ("[jakarta.persistence.query.timeout]")
        return ctx.a.springProperties.keySet().stream()
                .anyMatch(k -> k.replaceAll("[-\\[\\]\"']", "").toLowerCase(Locale.ROOT).equals(want));
    }

    /** The value the Spring configuration sets for {@code key} (relaxed binding), or null. */
    String value(String key) {
        String want = key.replace("-", "").toLowerCase(Locale.ROOT);
        return ctx.a.springProperties.entrySet().stream()
                .filter(e -> e.getKey().replace("-", "").toLowerCase(Locale.ROOT).equals(want))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    static boolean bounded(String text) {
        return text.contains("maximumSize") || text.contains("maximumWeight");
    }

    /** The method's transaction annotation (its own, else its class's), or null. */
    static J.Annotation transactional(MethodInfo m) {
        return Stream.concat(m.decl().getLeadingAnnotations().stream(), m.owner().decl().getLeadingAnnotations().stream())
                .filter(a -> TRANSACTIONAL.stream().anyMatch(t -> Annotations.is(a, t))).findFirst().orElse(null);
    }


    /** A Spring Boot duration in milliseconds: {@code secondsByDefault} for properties declared with @DurationUnit(SECONDS). */
    static Long durationMillis(String value, boolean secondsByDefault) {
        if (value == null) {
            return null;
        }
        String v = value.strip();
        return v.matches("\\d+") && !secondsByDefault ? Long.valueOf(v) : millis(v);
    }
}

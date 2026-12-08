package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.MethodInfo;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
/** What the setup rules share: the rule context, the service root, the build file and resources folder, the starter's features. */
abstract class SetupSupport {
    static final String OTEL_BRIDGE = "micrometer-tracing-bridge-otel";

    final RuleContext ctx;
    final Path root;

    SetupSupport(RuleContext ctx) {
        this.ctx = ctx;
        this.root = ctx.a.project.root();
    }

    // ---- the starter's behaviours, switched on per pack (#93) ---------------------------------------

    /**
     * The starter's behaviours the selected packs use and the service does not configure yet, property → what it does.
     * Each is off until its property is true, so the starter added for one pack (errors needs only ProblemTraceId)
     * changes nothing another pack owns: the log format and MDC hygiene are logging's, context propagation logging's
     * and tracing's (ASYNC_CONTEXT_LOSS), the batch trace tracing's.
     */
    Map<String, String> supportFeatures() {
        Map<String, String> out = new LinkedHashMap<>();
        // #278: the starter's log defaults are JSON in every profile: not for a team that logs JSON in some only
        if (ctx.enabled(RuleCatalog.SETUP_STRUCTURED_LOGGING) && ctx.policy.logging().structuredProfiles().isEmpty()) {
            out.put(LOG_DEFAULTS, "ECS JSON console logs by default, service.name/version from SERVICE_NAME/APP_VERSION");
        }
        if (ctx.policy.packSelected("logging") && servlet()) {
            out.put(MDC_HYGIENE, "MdcHygieneFilter clears and reports MDC leaking across requests");
        }
        if (ctx.enabled(RuleCatalog.ASYNC_CONTEXT_LOSS)) {
            out.put(CONTEXT_PROPAGATION, "a TaskDecorator carries MDC and trace context into @Async and Spring executors");
        }
        if (ctx.policy.packSelected("tracing")) {
            out.put(BATCH_TRACE, "batch runs continue the trace from TRACEPARENT / TRACE_ID");
        }
        out.keySet().removeIf(ctx.a.springProperties::containsKey);   // a value the service set (true or false) stays
        return out;
    }

    static final String LOG_DEFAULTS = "logging-support.log-defaults.enabled";
    static final String MDC_HYGIENE = "logging-support.mdc-hygiene.enabled";
    static final String CONTEXT_PROPAGATION = "logging-support.context-propagation.enabled";
    static final String BATCH_TRACE = "logging-support.batch-trace.enabled";

    /** Writes the features' properties into the service's configuration, as part of {@code b}. */
    void switchOn(OrderBuilder b, Map<String, String> features) {
        if (features.isEmpty()) {
            return;
        }
        StringBuilder yaml = new StringBuilder("logging-support:\n");
        features.keySet().forEach(k -> yaml.append("  ").append(k.split("\\.")[1]).append(":\n    enabled: true\n"));
        ServiceYaml.merge(ctx, b, yaml.toString());
        b.suggestion(b.suggestion + " Switches on what the selected packs use: " + String.join("; ", features.values()) + ".");
    }

    boolean servlet() {
        return ctx.a.project.probe().hasClass("jakarta.servlet.Filter")
                && ctx.a.project.probe().hasClass("org.springframework.web.filter.OncePerRequestFilter");
    }

    void asyncLocations(OrderBuilder b) {
        if (!ctx.a.decoratorPresent && ctx.enabled(RuleCatalog.ASYNC_CONTEXT_LOSS)) {   // a switched-off rule is not listed (#75)
            for (MethodInfo m : ctx.a.index.methods()) {
                if (m.decl().getLeadingAnnotations().stream()
                        .anyMatch(an -> Annotations.is(an, "org.springframework.scheduling.annotation.Async"))
                        && !ctx.ignored(m.file(), m.line(), RuleCatalog.ASYNC_CONTEXT_LOSS)) {
                    b.location(m.file().relPath(), m.line(), RuleCatalog.ASYNC_CONTEXT_LOSS);
                }
            }
        }
    }

    // ---- helpers ------------------------------------------------------------------------------

    Path findBuildFile(Path from) {
        for (Path dir = from; dir != null && dir.startsWith(root); dir = dir.getParent()) {
            for (String n : List.of("build.gradle.kts", "build.gradle")) {
                if (Files.exists(dir.resolve(n))) {
                    return dir.resolve(n);
                }
            }
        }
        return null;
    }

    static Path resourcesDir(Path javaFile) {
        for (Path dir = javaFile.getParent(); dir != null; dir = dir.getParent()) {
            if (dir.endsWith(Path.of("src", "main", "java"))) {
                return dir.getParent().resolve("resources");
            }
        }
        return javaFile.getParent();
    }

    String rel(Path p) {
        return root.relativize(p.toAbsolutePath().normalize()).toString().replace('\\', '/');
    }

    static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    static String read(Path p) {
        return dev.logast.parse.SourceText.readUnchecked(p);
    }
}

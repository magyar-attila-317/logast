package dev.logast.rules;


import dev.logast.catalog.RuleCatalog;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
final class ServiceIdentityRules extends SetupSupport {
    ServiceIdentityRules(RuleContext ctx) {
        super(ctx);
    }


    // ---- service identity: name and version on every log line, meter and span -----------------

    /**
     * Every log line, meter and span says which service and version wrote it. Spring Boot fills ECS/GELF log fields and
     * the OTel resource from spring.application.name/version; Logstash JSON and meters need it spelled out.
     */
    void serviceIdentity() {
        if (!ctx.enabled(RuleCatalog.SETUP_SERVICE_IDENTITY)) {
            return;
        }
        Map<String, String> props = dev.logast.SpringProperties.read(root);
        StringBuilder yaml = new StringBuilder();
        List<String> what = new ArrayList<>();
        boolean name = !props.containsKey("spring.application.name");
        boolean version = !props.containsKey("spring.application.version");
        if (name || version) {
            yaml.append("spring:\n  application:\n");
            if (name) {
                String n = ctx.policy.logging().serviceName() != null ? ctx.policy.logging().serviceName() : projectName();
                yaml.append("    name: ").append(yamlValue(n)).append('\n');
                what.add("spring.application.name");
            }
            if (version) {
                yaml.append("    version: ").append(yamlValue(ctx.policy.logging().serviceVersion())).append('\n');
                what.add("spring.application.version");
            }
        }
        String policyFormat = ctx.policy.logging().structuredFormat();
        // a non-default logast.yaml format wins (the format rule switches the service to it); else what the service has
        String format = !policyFormat.equals("ecs") && !policyFormat.equals("none") ? policyFormat
                : props.getOrDefault("logging.structured.format.console", policyFormat);
        if (format.equals("ecs")) {
            String used = dev.logast.ServiceSetup.detectLogFormat(root);
            format = used != null ? used : format;
        }
        boolean logstashFields = format.equals("logstash") && props.keySet().stream().noneMatch(k -> k.startsWith("logging.structured.json.add"));
        boolean meters = ctx.a.project.probe().hasClass("io.micrometer.core.instrument.MeterRegistry")
                && props.keySet().stream().noneMatch(k -> k.startsWith("management.metrics.tags."));
        // #117: OpenTelemetry the build declares counts too: SETUP_OTEL_STARTER adds it in the same pass, and the classpath
        // logast reads only has it after apply refreshes it (else the next apply adds the resource attributes)
        Path buildFile = findBuildFile(root);
        String build = "";
        try {
            build = buildFile == null ? "" : Files.readString(buildFile);
        } catch (IOException | UncheckedIOException e) {
            // unreadable build file: the classpath decides
        }
        boolean otelDeclared = build.contains("spring-boot-starter-opentelemetry") || build.contains("opentelemetry-spring-boot-starter")
                || build.contains(OTEL_BRIDGE);
        boolean otel = (ctx.a.project.probe().hasClass("io.opentelemetry.api.OpenTelemetry") || otelDeclared)
                && props.keySet().stream().noneMatch(k -> k.startsWith("management.opentelemetry.resource-attributes"));
        if (logstashFields) {
            yaml.append("logging:\n  structured:\n    json:\n      add:\n")
                    .append("        service:\n          name: ${spring.application.name}\n          version: ${spring.application.version}\n");
            what.add("service.name/version in Logstash JSON");
        }
        if (meters || otel) {
            yaml.append("management:\n");
            if (meters) {
                yaml.append("  metrics:\n    tags:\n      application: ${spring.application.name}\n      version: ${spring.application.version}\n");
                what.add("application/version tags on every meter");
            }
            if (otel) {
                yaml.append("  opentelemetry:\n    resource-attributes:\n      service:\n        version: ${spring.application.version}\n");
                what.add("service.version on spans and OTLP data");
            }
        }
        if (what.isEmpty()) {
            return;
        }
        String where = ServiceYaml.path(ctx);
        OrderBuilder b = ctx.order(RuleCatalog.SETUP_SERVICE_IDENTITY, "identity|" + where + "|" + String.join(",", what)).at(where, 1)
                .title("Logs and metrics do not say which service and version wrote them: add " + String.join(", ", what))
                .suggestion("Env vars still win at runtime (SPRING_APPLICATION_NAME, SPRING_APPLICATION_VERSION). Set "
                        + "logging.serviceName / logging.serviceVersion in logast.yaml to the expressions your platform uses, "
                        + "e.g. serviceVersion: \"${BUILD_VERSION:unknown}\". ECS and GELF logs take both from spring.application.*.");
        ServiceYaml.merge(ctx, b, yaml.toString());
    }

    private String projectName() {
        for (String n : List.of("settings.gradle.kts", "settings.gradle")) {
            Path p = root.resolve(n);
            if (Files.exists(p)) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile("rootProject\\.name\\s*=\\s*[\"']([^\"']+)").matcher(read(p));
                if (m.find()) {
                    return m.group(1);
                }
            }
        }
        return root.getFileName().toString();
    }

    private static String yamlValue(String v) {
        return v.matches("[\\w.\\-]+|\\$\\{[^}]*}") ? v : "\"" + v.replace("\"", "\\\"") + "\"";
    }
}

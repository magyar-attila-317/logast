package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Edit;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
final class StructuredLoggingRules extends SetupSupport {
    StructuredLoggingRules(RuleContext ctx) {
        super(ctx);
    }

    private static final Set<String> JSON_FORMATS = Set.of("ecs", "logstash", "gelf");

    // ---- structured logging properties ------------------------------------------------------

    void structuredLogging(Path resources) {
        if (!ctx.enabled(RuleCatalog.SETUP_STRUCTURED_LOGGING)) {
            return;
        }
        explicitJsonFormat(resources);
        for (String name : List.of("application.yml", "application.yaml", "application.properties")) {
            Path p = resources.resolve(name);
            if (!Files.exists(p)) {
                continue;
            }
            String text = read(p);
            Matcher m = Pattern.compile("(?m)(console:\\s*|logging\\.structured\\.format\\.console\\s*[=:]\\s*)([\\w.\\-]+)\\s*$").matcher(text);
            while (m.find()) {
                if (!JSON_FORMATS.contains(m.group(2)) && (name.endsWith(".properties") || text.contains("structured"))) {
                    ctx.order(RuleCatalog.SETUP_STRUCTURED_LOGGING, rel(p) + "|" + m.start()).at(rel(p), lineOf(text, m.start()))
                            .title("Console log format '" + m.group(2) + "' is not a JSON format")
                            .suggestion("Use ecs (default from logging-support), logstash or gelf, or remove the property.");
                }
            }
        }
    }

    /**
     * No {@code logging.structured.format.console} in any application file: write it, so the JSON log format is visible
     * in the service's own configuration (the starter's runtime default stays as a fallback).
     */
    private void explicitJsonFormat(Path resources) {
        String format = ctx.policy.logging().structuredFormat();
        // the built-in default (ecs) gives way to the format the service already uses (e.g. logstash-logback-encoder)
        String used = format.equals("ecs") ? dev.logast.ServiceSetup.detectLogFormat(root) : null;
        String why = "";
        if (used != null && !used.equals(format)) {
            format = used;
            why = ", the format the service already uses";
        }
        if (format.equals("none")) {
            return;
        }
        String configured = dev.logast.SpringProperties.read(root).get("logging.structured.format.console");
        if (configured != null && JSON_FORMATS.contains(configured) && !configured.equals(format) && !format.equals("ecs")) {
            // logast.yaml asks for another JSON format than the service has (e.g. ecs written by an earlier run)
            String where = ServiceYaml.path(ctx);
            OrderBuilder b = ctx.order(RuleCatalog.SETUP_STRUCTURED_LOGGING, "structured-format-change|" + where).at(where, 1)
                    .title("Console log format is " + configured + ", logast.yaml says " + format + ": switch it")
                    .suggestion("logging.structuredFormat in logast.yaml decides; set it to " + configured + " to keep the current one.");
            ServiceYaml.merge(ctx, b, "logging:\n  structured:\n    format:\n      console: " + format + "\n", true);
            return;
        }
        if (ServiceYaml.mentioned(ctx, "structured.format.console") || ServiceYaml.mentioned(ctx, "format:\n      console")) {
            return;
        }
        for (String name : List.of("application.yml", "application.yaml", "application.properties")) {
            Path p = resources.resolve(name);
            if (Files.exists(p) && read(p).matches("(?s).*structured:\\s*\\n\\s*format:\\s*\\n\\s*console:.*")) {
                return;
            }
        }
        Path props = resources.resolve("application.properties");
        boolean yml = Files.exists(resources.resolve("application.yml")) || Files.exists(resources.resolve("application.yaml"))
                || !Files.exists(props);
        String where = yml ? ServiceYaml.path(ctx) : rel(props);
        OrderBuilder b = ctx.order(RuleCatalog.SETUP_STRUCTURED_LOGGING, "structured-format|" + where).at(where, 1)
                .title("No structured log format in the service's config: logs are JSON only while the logging-support "
                        + "starter's default applies; make it explicit (" + format + why + ")")
                .suggestion("Sets logging.structured.format.console=" + format + ". Service name and version come from "
                        + "spring.application.name / spring.application.version.");
        List<String> profiles = ctx.policy.logging().structuredProfiles();
        if (yml && !profiles.isEmpty()) {
            // #278: JSON where the service is deployed; dev, test and local keep the plain console format
            for (String profile : profiles) {
                Path yaml = resources.resolve("application-" + profile + ".yaml");
                Path file = Files.exists(yaml) ? yaml : resources.resolve("application-" + profile + ".yml");
                b.edit(Edit.yamlMerge(rel(file), "logging:\n  structured:\n    format:\n      console: " + format + "\n", false));
            }
            b.suggestion("Sets logging.structured.format.console=" + format + " for the profiles " + profiles
                    + " (logging.structuredProfiles); the others keep plain console logs.");
        } else if (yml) {
            ServiceYaml.merge(ctx, b, "logging:\n  structured:\n    format:\n      console: " + format + "\n");
        } else {
            String text = read(props);
            b.edit(Edit.insert(where, text.length(), (text.isEmpty() || text.endsWith("\n") ? "" : "\n")
                    + "logging.structured.format.console=" + format + "\n"));
        }
    }
}

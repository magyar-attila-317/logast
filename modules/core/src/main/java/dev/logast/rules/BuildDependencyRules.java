package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Edit;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
final class BuildDependencyRules extends SetupSupport {
    BuildDependencyRules(RuleContext ctx) {
        super(ctx);
    }

    private static final String BOOT4_OTEL_STARTER = "spring-boot-starter-opentelemetry";
    private static final String PROPAGATION = "management.tracing.propagation";
    private static final String OTLP_METRICS = "management.otlp.metrics.export";
    private static final String ACTUATOR_STARTER = "spring-boot-starter-actuator";
    private static final String BRAVE_BRIDGE = "micrometer-tracing-bridge-brave";
    private static final String OTEL_EXPORTER = "opentelemetry-exporter-otlp";
    private static final String OTEL_SPRING_STARTER = "opentelemetry-spring-boot-starter";
    private static final String OTEL_JAVA_AGENT = "opentelemetry-javaagent";
    private static final Pattern OTEL_AGENT_ARG = Pattern.compile("(?i)-javaagent:[^\\s\"')]*opentelemetry");

    // ---- dependencies ------------------------------------------------------------------------

    void dependencies(Path buildFile) {
        // the dependencies may live in a script the build file applies (apply from: 'gradle/dependencies.gradle', #80)
        BuildScripts scripts = BuildScripts.of(root, buildFile);
        String text = scripts.text();
        String rel = rel(buildFile);
        supportStarter(buildFile, scripts, text, rel);
        if (ctx.enabled(RuleCatalog.SETUP_OTEL_STARTER)) {
            otelStarter(buildFile, scripts, text, rel);
        }
    }

    /** SETUP_SUPPORT_STARTER: the starter as a dependency, or its classes copied in (vendor mode), and its features. */
    private void supportStarter(Path buildFile, BuildScripts scripts, String text, String rel) {
        String support = ctx.policy.support().coordinates();
        // only rules that need a single class selected (errors alone): vendor mode leaves the copy to them, the
        // starter dependency comes only when such a fix applies
        boolean core = Rules.coreSupportSelected(ctx.policy);
        if (ctx.policy.support().vendor()) {
            if (!ctx.a.supportStarterPresent && ctx.enabled(RuleCatalog.SETUP_SUPPORT_STARTER) && core) {
                new VendorRules(ctx).vendor(scripts);
            } else if (ctx.a.supportStarterPresent && ctx.enabled(RuleCatalog.SETUP_SUPPORT_STARTER)) {
                new VendorRules(ctx).updateVendored();
                featuresOfPresentStarter();
            }
        } else if (!ctx.a.supportStarterPresent && !text.contains(ctx.policy.support().groupAndArtifact())
                && ctx.enabled(RuleCatalog.SETUP_SUPPORT_STARTER) && (core || ErrorRules.untracedFixable(ctx))) {
            OrderBuilder b = ctx.order(RuleCatalog.SETUP_SUPPORT_STARTER, "support|" + rel).at(rel, 1)
                    .title("Add the logging-support starter (" + support + ")")
                    .suggestion("Provides ObservedContext, MdcScope, ContextExecutors and the support classes generated code uses.");
            BuildScripts.Insert e = scripts.insert(support);
            if (e == null) {
                b.suggestion(b.suggestion + " No top-level dependencies {} block found: add it manually." + scripts.unresolvedNote());
            } else {
                b.edit(e.edit()).at(e.file(), e.line());
            }
            repository(b, buildFile, text);
            switchOn(b, supportFeatures());
            asyncLocations(b);
            ctx.supportOrderId = b.id();
        } else if (!ctx.policy.support().vendor() && ctx.enabled(RuleCatalog.SETUP_SUPPORT_STARTER)
                && (ctx.a.supportStarterPresent || text.contains(ctx.policy.support().groupAndArtifact()))) {
            featuresOfPresentStarter();   // on the classpath, or on the build file and not yet on the classpath logast reads
        }
    }

    /** SETUP_OTEL_STARTER: the tracing dependencies for the service's Spring Boot version, unless a setup is there. */
    private void otelStarter(Path buildFile, BuildScripts scripts, String text, String rel) {
        int bootMajor = new BootVersions(ctx).springBootMajor(buildFile);
        List<String> compatibility = otelCompatibilityWarnings(text, bootMajor);
        if (!compatibility.isEmpty()) {
            ctx.order(RuleCatalog.SETUP_OTEL_STARTER, "otel-compat|" + rel).at(rel, 1)
                    .title("Review the existing Micrometer and OpenTelemetry setup")
                    .suggestion(String.join(" ", compatibility) + " No dependency changes were made.");
            return;
        }
        List<String> coordinates = bootMajor == 3
                ? List.of("org.springframework.boot:" + ACTUATOR_STARTER, "io.micrometer:" + OTEL_BRIDGE,
                        "io.opentelemetry:" + OTEL_EXPORTER)
                : bootMajor >= 4 ? List.of("org.springframework.boot:" + BOOT4_OTEL_STARTER) : List.of();
        List<String> missing = coordinates.stream().filter(coordinate ->
                !dependencyPresent(text, coordinate, bootMajor)).toList();
        if (!coordinates.isEmpty() && !missing.isEmpty()) {
            String title = bootMajor == 3
                    ? "Add Spring Boot 3 Micrometer OpenTelemetry tracing dependencies"
                    : "Add " + BOOT4_OTEL_STARTER + " (tracing + trace/span ids in logs)";
            OrderBuilder b = ctx.order(RuleCatalog.SETUP_OTEL_STARTER, "otel|" + rel).at(rel, 1).title(title);
            BuildScripts.Insert e = scripts.insert(missing);
            if (e == null) {
                b.suggestion("No top-level dependencies {} block found: add them manually." + scripts.unresolvedNote());
            } else {
                b.edit(e.edit()).at(e.file(), e.line());
                otelProperties(b, missing);
            }
        } else if (coordinates.isEmpty()) {
            ctx.order(RuleCatalog.SETUP_OTEL_STARTER, "otel|" + rel).at(rel, 1)
                    .title("Check the OpenTelemetry tracing dependencies")
                    .suggestion("Could not identify a supported Spring Boot version; choose the tracing dependencies manually.");
        }
    }

    /** The management properties the added tracing dependencies need: OTLP metrics off, inbound trace not trusted. */
    private void otelProperties(OrderBuilder b, List<String> missing) {
        Set<String> props = dev.logast.SpringProperties.read(root).keySet();
        StringBuilder management = new StringBuilder();
        List<String> notes = new ArrayList<>();
        // #230: the Boot 4 starter brings micrometer-registry-otlp, whose export is on by default and pushes
        // to localhost:4318: without a collector every push logs a stack trace. Traces and logs go out only
        // when an endpoint is set, so metrics wait for one too.
        if (missing.contains("org.springframework.boot:" + BOOT4_OTEL_STARTER) && props.stream().noneMatch(k -> k.startsWith(OTLP_METRICS))) {
            management.append("  otlp:\n    metrics:\n      export:\n        enabled: false\n");
            notes.add("OTLP metrics export stays off until a collector is configured: set " + OTLP_METRICS
                    + ".enabled=true and " + OTLP_METRICS + ".url (or MANAGEMENT_OTLP_METRICS_EXPORT_ENABLED=true).");
        }
        // #270: with the starter Boot continues a caller's trace (traceparent, baggage), which is what
        // services behind one gateway want. A public-facing service sets entrypoints.trustInboundTrace: false:
        // consume nothing, produce W3C, no baggage (Spring Boot reference, "Tracing > Propagating Traces":
        // management.tracing.propagation.consume / produce, management.tracing.baggage.enabled).
        if (!ctx.policy.entrypoints().trustInboundTrace() && props.stream().noneMatch(k -> k.startsWith(PROPAGATION)
                || k.startsWith("management.tracing.baggage"))) {
            management.append("  tracing:\n    propagation:\n      consume: []\n      produce: [w3c]\n    baggage:\n      enabled: false\n");
            notes.add("Inbound trace context is not trusted (entrypoints.trustInboundTrace: false): callers' traceparent "
                    + "and baggage are ignored, outgoing calls carry W3C traceparent.");
        }
        if (!management.isEmpty()) {
            ServiceYaml.merge(ctx, b, "management:\n" + management);
            b.suggestion(String.join(" ", notes));
        }
    }

    /**
     * The starter (or its copy) is already there: its behaviours the selected packs use are switched on by their
     * properties. A service that took the starter before #93 got them by default; this keeps them after its upgrade.
     */
    private void featuresOfPresentStarter() {
        Map<String, String> features = supportFeatures();
        if (features.isEmpty()) {
            return;
        }
        String where = ServiceYaml.path(ctx);
        OrderBuilder b = ctx.order(RuleCatalog.SETUP_SUPPORT_STARTER, "support-features|" + where).at(where, 1)
                .title("Switch on the logging-support behaviours the selected packs use: " + String.join(", ", features.keySet()))
                .suggestion("The starter switches nothing on by itself.");
        switchOn(b, features);
        if (features.containsKey(CONTEXT_PROPAGATION)) {
            asyncLocations(b);
        }
    }

    private static final Pattern REPOSITORIES = Pattern.compile("(?m)^repositories\\s*\\{[^\\n]*$");
    private static final Pattern DEPENDENCIES_BLOCK = Pattern.compile("(?m)^dependencies\\s*\\{");

    /**
     * #24: support.repository: the Maven repository the starter comes from, added to the build next to the starter
     * when no build script names it yet. Repositories managed in settings.gradle (dependencyResolutionManagement) may
     * forbid project repositories: there it is said, not written.
     */
    private void repository(OrderBuilder b, Path buildFile, String scriptsText) {
        String repo = ctx.policy.support().repository();
        if (repo.isEmpty()) {
            // #295: nothing says where the starter is published: the build resolves it only if a repository it already
            // has serves dev.logast
            b.suggestion(b.suggestion + " No support.repository in logast.yaml: the build must already resolve "
                    + ctx.policy.support().coordinates() + " (else `logast support publish --repo …` in this service publishes it "
                    + "and records the repository, and the next apply adds it).");
            return;
        }
        if (scriptsText.contains(repo)) {
            return;
        }
        Path dir = buildFile.getParent();
        String settings = java.util.stream.Stream.of("settings.gradle.kts", "settings.gradle").map(dir::resolve).filter(Files::exists)
                .map(SetupRules::read).findFirst().orElse("");
        if (settings.contains("dependencyResolutionManagement")) {
            b.suggestion(b.suggestion + " Repositories are managed in settings.gradle: add maven { url = uri(\"" + repo
                    + "\") } to dependencyResolutionManagement.repositories there.");
            return;
        }
        String text = read(buildFile);
        boolean kts = buildFile.getFileName().toString().endsWith(".kts");
        String entry = kts ? "maven { url = uri(\"" + repo + "\") }" : "maven { url '" + repo + "' }";
        if (repo.matches("https://maven\\.pkg\\.github\\.com/.*")) {
            // #254: GitHub Packages wants a token even for public packages: GitHub's convention, gpr.user / gpr.key in
            // ~/.gradle/gradle.properties on a machine, GITHUB_ACTOR / GITHUB_TOKEN in a workflow. #257: first a pair of
            // this repository's own (githubOwnerRepoUsername / ...Password), so one machine reads several owners'
            String name = SetupRules.githubRepositoryName(repo);
            entry = kts ? "maven {\n        name = \"" + name + "\"\n        url = uri(\"" + repo + "\")\n        credentials {\n"
                    + "            username = providers.gradleProperty(\"" + name + "Username\").orElse(providers.gradleProperty(\"gpr.user\"))"
                    + ".orElse(providers.environmentVariable(\"GITHUB_ACTOR\")).orNull\n"
                    + "            password = providers.gradleProperty(\"" + name + "Password\").orElse(providers.gradleProperty(\"gpr.key\"))"
                    + ".orElse(providers.environmentVariable(\"GITHUB_TOKEN\")).orNull\n"
                    + "        }\n    }"
                    : "maven {\n        name = '" + name + "'\n        url '" + repo + "'\n        credentials {\n"
                    + "            username = project.findProperty('" + name + "Username') ?: project.findProperty('gpr.user') ?: System.getenv('GITHUB_ACTOR')\n"
                    + "            password = project.findProperty('" + name + "Password') ?: project.findProperty('gpr.key') ?: System.getenv('GITHUB_TOKEN')\n"
                    + "        }\n    }";
        }
        Matcher m = REPOSITORIES.matcher(text);
        if (m.find()) {
            b.edit(Edit.insert(rel(buildFile), m.end(), "\n    " + entry));
        } else {
            Matcher d = DEPENDENCIES_BLOCK.matcher(text);
            int at = d.find() ? d.start() : text.length();
            b.edit(Edit.insert(rel(buildFile), at, (at == text.length() && !text.endsWith("\n") ? "\n" : "")
                    + "repositories {\n    " + entry + "\n}\n\n"));
        }
        b.suggestion(b.suggestion + " Adds the repository it comes from (support.repository).");
        if (repo.matches("https://maven\\.pkg\\.github\\.com/.*")) {
            // #277: GitHub Packages answers "not found" to an unauthenticated read, public package or not
            String name = SetupRules.githubRepositoryName(repo);
            b.suggestion(b.suggestion + " GitHub Packages needs a token even to read: on a machine put " + name + "Username / "
                    + name + "Password (a token with read:packages) in ~/.gradle/gradle.properties (or gpr.user / gpr.key);"
                    + " a workflow needs permissions: packages: read and GITHUB_TOKEN in its env." + workflowsWithoutPackagesRead());
        }
    }

    /** #277: the GitHub workflows that run Gradle without packages: read, named so the build's CI can be fixed with it. */
    private String workflowsWithoutPackagesRead() {
        Path workflows = root.resolve(".github/workflows");
        if (!Files.isDirectory(workflows)) {
            return "";
        }
        List<String> missing = new ArrayList<>();
        try (var files = Files.list(workflows)) {
            for (Path f : files.sorted().toList()) {
                String name = f.getFileName().toString();
                if (!name.endsWith(".yml") && !name.endsWith(".yaml")) {
                    continue;
                }
                String text = read(f);
                if (text.matches("(?s).*\\b(gradlew|gradle)\\b.*") && !text.matches("(?s).*packages:\\s*(read|write).*")) {
                    missing.add(rel(f));
                }
            }
        } catch (java.io.IOException e) {
            return "";
        }
        return missing.isEmpty() ? "" : " Workflows running Gradle without it: " + String.join(", ", missing) + ".";
    }

    private boolean dependencyPresent(String text, String coordinate, int bootMajor) {
        String artifact = coordinate.substring(coordinate.indexOf(':') + 1);
        return artifactPresent(text, artifact, bootMajor);
    }

    private List<String> otelCompatibilityWarnings(String text, int bootMajor) {
        List<String> warnings = new ArrayList<>();
        boolean boot4Starter = artifactPresent(text, BOOT4_OTEL_STARTER, bootMajor);
        boolean otelBridge = artifactPresent(text, OTEL_BRIDGE, bootMajor);
        boolean braveBridge = artifactPresent(text, BRAVE_BRIDGE, bootMajor);
        boolean communityStarter = artifactPresent(text, OTEL_SPRING_STARTER, bootMajor);
        // the agent jar itself must name OpenTelemetry: other agents (Mockito, JaCoCo) next to an OTel dependency are not it
        boolean javaAgent = text.contains(OTEL_JAVA_AGENT) || OTEL_AGENT_ARG.matcher(text).find()
                || artifactPresent(text, OTEL_JAVA_AGENT, bootMajor);

        if (bootMajor > 0 && bootMajor < 4 && boot4Starter) {
            warnings.add("spring-boot-starter-opentelemetry is the Spring Boot 4 starter and does not match this Spring Boot "
                    + bootMajor + " project. Remove it and use the Boot 3 Actuator, Micrometer OTel bridge, and OTLP exporter path.");
        }
        if (otelBridge && braveBridge) {
            warnings.add("Both Micrometer OTel and Brave tracer bridges are present; Micrometer supports only one tracer bridge. Choose one.");
        } else if (braveBridge) {
            warnings.add("A Micrometer Brave bridge is already present. Choose whether to keep Brave or switch to OpenTelemetry before adding another tracer.");
        }
        if (communityStarter) {
            warnings.add("The OpenTelemetry Spring Boot starter is already present. It is an alternative integration; review its compatibility before adding Spring Boot OpenTelemetry dependencies.");
        }
        if (javaAgent) {
            warnings.add("An OpenTelemetry Java agent is configured: it already instruments the application. Spring Boot or "
                    + "Micrometer OpenTelemetry dependencies next to it are a second instrumentation path; choose one.");
        }
        if (bootMajor >= 4 && !boot4Starter && otelBridge) {
            warnings.add("A Micrometer OpenTelemetry bridge is already present. Check its exporter configuration instead of adding a second starter.");
        }
        return warnings;
    }

    private boolean artifactPresent(String text, String artifact, int bootMajor) {
        if (text.contains(artifact)) {
            return true;
        }
        if (bootMajor <= 0 || bootMajor != new BootVersions(ctx).classpathBootMajor()) {
            return false;
        }
        return ctx.a.project.classpath().stream().anyMatch(path -> path.getFileName().toString().startsWith(artifact + "-"));
    }
}

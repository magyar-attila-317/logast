package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Edit;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;
final class VendorRules extends SetupSupport {
    VendorRules(RuleContext ctx) {
        super(ctx);
    }


    // ---- vendor mode: copy the support classes into the service --------------------------------

    static final List<String> VENDORED = List.of("BatchTraceListener", "ContextExecutors", "ContextPropagation",
            "LoggingDefaultsEnvironmentPostProcessor", "LoggingSupportAutoConfiguration", "MdcHygiene", "MdcScope",
            "ObservationRegistryHolder", "ObservedContext", "TraceContextEnv");
    /** Only copied when the service is a servlet application (they need jakarta.servlet and spring-web). */
    static final List<String> VENDORED_SERVLET = List.of("MdcHygieneFilter", "MdcHygieneConfiguration");
    /** Only copied when Micrometer Tracing is on the classpath. */
    static final List<String> VENDORED_TRACING = List.of("TraceContextEnvConfiguration");
    /** Only copied when spring-tx is on the classpath (JdbcTemplate brings it). */
    static final List<String> VENDORED_TX = List.of("AfterCommit");
    /** Only copied when Micrometer metrics are on the classpath. */
    static final List<String> VENDORED_METRICS = List.of("Outcomes");
    /** Only copied for Spring MVC with Micrometer Tracing, when the errors pack's ERROR_RESPONSE_UNTRACED is on. */
    static final List<String> VENDORED_ERRORS = List.of("ProblemTraceId");   // component scan finds it; no configuration
    /** Its WebFlux counterpart, copied instead on a WebFlux-only service (#103). */
    static final List<String> VENDORED_ERRORS_REACTIVE = List.of("ReactiveProblemTraceId");
    /**
     * Only copied when the service's own code uses BusinessBaggage (#16): logast never generates that call, so the
     * helper arrives the moment someone writes it; its Tracer wiring only with Micrometer Tracing on the classpath.
     */
    static final List<String> VENDORED_BAGGAGE = List.of("BusinessBaggage", "BusinessBaggageConfiguration");
    private static final Pattern BUSINESS_BAGGAGE = Pattern.compile("\\bBusinessBaggage\\b");

    private boolean usesBusinessBaggage() {
        return ctx.a.index.classes().stream().filter(c -> !c.fqn().startsWith(ctx.a.supportPackage + "."))
                .map(c -> c.file()).distinct().anyMatch(f -> BUSINESS_BAGGAGE.matcher(f.text()).find());
    }

    private boolean hasMetrics() {
        return ctx.a.project.probe().hasClass("io.micrometer.core.instrument.Metrics");
    }

    private List<String> optionalVendored() {
        List<String> out = new ArrayList<>();
        if (hasTx()) {
            out.addAll(VENDORED_TX);
        }
        if (hasMetrics()) {
            out.addAll(VENDORED_METRICS);
        }
        if (ctx.enabled(RuleCatalog.ERROR_RESPONSE_UNTRACED) && ErrorRules.traceableErrors(ctx)) {
            out.addAll(ErrorRules.webfluxOnly(ctx) ? VENDORED_ERRORS_REACTIVE : VENDORED_ERRORS);
        }
        if (usesBusinessBaggage()) {
            out.add(VENDORED_BAGGAGE.get(0));
            if (ctx.a.project.probe().hasClass("io.micrometer.tracing.Tracer")) {
                out.add(VENDORED_BAGGAGE.get(1));
            }
        }
        return out;
    }

    private boolean hasTx() {
        return ctx.a.project.probe().hasClass("org.springframework.transaction.support.TransactionSynchronizationManager");
    }
    private static final Pattern AUTO_CONFIGURATION = Pattern.compile("@AutoConfiguration(\\([^)]*\\))?", Pattern.DOTALL);

    /** Spring Boot 4's EnvironmentPostProcessor; Boot 3 has it in org.springframework.boot.env. */
    static final String BOOT4_EPP = "org.springframework.boot.EnvironmentPostProcessor";
    static final String BOOT3_EPP = "org.springframework.boot.env.EnvironmentPostProcessor";

    /** Boot 3's interface only when the classpath has it and not Boot 4's; else (Boot 4, or unknown) Boot 4's. */
    static String environmentPostProcessor(boolean boot4OnClasspath, boolean boot3OnClasspath) {
        return !boot4OnClasspath && boot3OnClasspath ? BOOT3_EPP : BOOT4_EPP;
    }

    /** #116: the EnvironmentPostProcessor (and spring.factories key) of the service's Spring Boot line. */
    private String epp() {
        return environmentPostProcessor(ctx.a.project.probe().hasClass(BOOT4_EPP), ctx.a.project.probe().hasClass(BOOT3_EPP));
    }

    /**
     * A support class as copied into this service: {@link #vendoredSource} for the service's Spring Boot line. Every
     * copy goes through here (the first copy, the refresh of an older copy, a class a newer logast added), or a refresh
     * writes the other line back (#116).
     */
    private String vendoredFor(String cls, String pkg) {
        String src = vendoredSource(cls, pkg);
        String epp = epp();
        if (cls.equals("LoggingDefaultsEnvironmentPostProcessor") && !epp.equals(BOOT4_EPP)) {
            src = src.replace("import " + BOOT4_EPP + ";", "import " + epp + ";");
        }
        return src;
    }

    /**
     * #123: a service without a build file in vendor mode: the support classes are copied when the first fix that
     * imports them is planned, so the fix compiles; without such a fix nothing is copied.
     */
    static void vendorWithoutBuildFile(RuleContext ctx) {
        new VendorRules(ctx).vendor(null);
    }

    /** @param scripts null when the service has no build file (#123): the classes are copied, dependencies only named */
    void vendor(BuildScripts scripts) {
        String pkg = ctx.a.supportPackage;
        String epp = epp();
        Path javaRoot = ctx.a.index.classes().stream().map(c -> sourceRoot(c.file().absPath())).filter(Objects::nonNull)
                .findFirst().orElse(root.resolve("src/main/java"));
        Path dir = javaRoot.resolve(pkg.replace('.', '/'));
        OrderBuilder b = ctx.order(RuleCatalog.SETUP_SUPPORT_STARTER, "vendor|" + pkg).at(rel(dir.resolve("ObservedContext.java")), 1)
                .title("Copy the logging support classes into " + pkg + " (vendor mode, no library dependency)")
                .suggestion("Generated code imports " + pkg + ".{ObservedContext, MdcScope, ContextExecutors}; the TaskDecorator, "
                        + "batch trace listener and ECS defaults are registered by component scan and spring.factories, each "
                        + "behind its logging-support.*.enabled property. "
                        + "Vendor is the default while logast.yaml names no support.repository (#277): to depend on the library "
                        + "instead, publish it into your registry (logast support publish --repo <url>), set support.repository "
                        + "in logast.yaml and delete this package.");
        List<String> classes = new ArrayList<>(VENDORED);
        if (servlet()) {
            classes.addAll(VENDORED_SERVLET);
        }
        if (ctx.a.project.probe().hasClass("io.micrometer.tracing.Tracer")) {
            classes.addAll(VENDORED_TRACING);
        }
        classes.addAll(optionalVendored());
        for (String cls : classes) {
            Path target = dir.resolve(cls + ".java");
            if (Files.exists(target)) {
                b.suggestion(b.suggestion + " " + rel(target) + " already exists and was left as is.");
                continue;
            }
            b.edit(Edit.create(rel(target), vendoredFor(cls, pkg)));
        }
        Path factories = resourcesDir(javaRoot.resolve("x.java")).resolve("META-INF/spring.factories");
        String entry = epp + "=\\\n  " + pkg + ".LoggingDefaultsEnvironmentPostProcessor\n";
        if (!Files.exists(factories)) {
            b.edit(Edit.create(rel(factories), entry));
        } else {
            String existing = read(factories);
            if (existing.contains(epp + "=")) {
                b.suggestion(b.suggestion + " Add " + pkg + ".LoggingDefaultsEnvironmentPostProcessor to the existing "
                        + "EnvironmentPostProcessor entry in " + rel(factories) + ".");
            } else {
                b.edit(Edit.insert(rel(factories), existing.length(), (existing.endsWith("\n") || existing.isEmpty() ? "" : "\n") + entry));
            }
        }
        // the copied code needs these; Spring Boot's BOM manages the versions
        for (var dep : Map.of("io.micrometer.observation.Observation", "io.micrometer:micrometer-observation",
                "io.micrometer.context.ContextSnapshotFactory", "io.micrometer:context-propagation").entrySet()) {
            if (!ctx.a.project.probe().hasClass(dep.getKey()) && (scripts == null || !scripts.text().contains(dep.getValue()))) {
                if (scripts == null) {
                    b.suggestion(b.suggestion + " No build file found: add " + dep.getValue() + " to the build by hand.");
                    continue;
                }
                BuildScripts.Insert e = scripts.insert(dep.getValue());
                b.edit(e == null ? null : e.edit());
            }
        }
        switchOn(b, supportFeatures());
        asyncLocations(b);
        ctx.supportOrderId = b.id();
    }

    /**
     * Copied support classes that differ from the current version are replaced (they are logast's code, and newer
     * generated code needs the newer API). The dry run shows the diff; edits made to the copies show up there too.
     */
    /** The code without comments and whitespace: what a formatter cannot change. */
    static String codeOnly(String java) {
        return java.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "").replaceAll("\\s+", "");
    }

    void updateVendored() {
        var oc = ctx.a.index.clazz(ctx.a.supportPackage + ".ObservedContext");
        if (oc == null) {
            return;
        }
        Path dir = oc.file().absPath().getParent();
        List<String> classes = new ArrayList<>(VENDORED);
        classes.addAll(VENDORED_SERVLET);
        classes.addAll(VENDORED_TRACING);
        classes.addAll(VENDORED_TX);
        classes.addAll(VENDORED_METRICS);
        classes.addAll(VENDORED_ERRORS);
        classes.addAll(VENDORED_ERRORS_REACTIVE);
        classes.addAll(VENDORED_BAGGAGE);
        OrderBuilder b = null;
        List<String> changed = new ArrayList<>();
        for (String cls : classes) {
            Path target = dir.resolve(cls + ".java");
            if (!Files.exists(target)) {
                continue;
            }
            String current = vendoredFor(cls, ctx.a.supportPackage);
            String existing = read(target);
            // #237: the build's formatter (spring-javaformat, Spotless) reformats the copies after an apply, javadoc
            // re-wrapped included: the same code in another layout is up to date, or every apply would copy them again
            // and the formatter undo it (a change in a comment alone then waits for the next code change)
            if (codeOnly(existing).equals(codeOnly(current))) {
                continue;
            }
            if (b == null) {
                b = ctx.order(RuleCatalog.SETUP_SUPPORT_STARTER, "vendor-update|" + ctx.a.supportPackage).at(rel(target), 1);
            }
            b.edit(Edit.replace(rel(target), 0, existing.length(), current));
            changed.add(cls);
        }
        // classes newer logast versions added (AfterCommit, …)
        for (String cls : optionalVendored()) {
            Path target = dir.resolve(cls + ".java");
            if (Files.exists(target)) {
                continue;
            }
            if (b == null) {
                b = ctx.order(RuleCatalog.SETUP_SUPPORT_STARTER, "vendor-update|" + ctx.a.supportPackage).at(rel(target), 1);
            }
            b.edit(Edit.create(rel(target), vendoredFor(cls, ctx.a.supportPackage)));
            changed.add(cls + " (new)");
        }
        if (b != null) {
            b.title("Update the copied logging support classes to this logast version: " + String.join(", ", changed))
                    .suggestion("They are logast's own code, copied in vendor mode; newer generated code (e.g. ObservedContext.run) "
                            + "needs the newer version. Check the diff if you edited them.");
            ctx.supportUpdateOrderId = b.id();
        }
    }

    /** Starter source with its package rewritten; the auto-configuration becomes a component-scanned @Configuration. */
    static String vendoredSource(String cls, String pkg) {
        String src;
        try (var in = VendorRules.class.getResourceAsStream("/logast-vendor/" + cls + ".java")) {
            src = new String(Objects.requireNonNull(in, "missing vendored source " + cls).readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        src = src.replace("package dev.logast.support;", "package " + pkg + ";");
        if (cls.equals("LoggingSupportAutoConfiguration") || cls.equals("MdcHygieneConfiguration")
                || cls.equals("TraceContextEnvConfiguration") || cls.equals("BusinessBaggageConfiguration")) {
            src = AUTO_CONFIGURATION.matcher(src).replaceFirst("@Configuration(proxyBeanMethods = false)")
                    .replace("import org.springframework.boot.autoconfigure.AutoConfiguration;",
                            "import org.springframework.context.annotation.Configuration;");
        }
        return "// Copied by logast (support.mode: vendor) from logging-support. Keep in sync or switch to the starter.\n"
                + "// Source: logast, https://github.com/magyar-attila-317/logast (Apache License 2.0)\n" + src;
    }

    /**
     * One support class copied on its own (vendor mode), for a pack that needs only it without the logging set-up (the
     * errors pack's ProblemTraceId): the edit, or null when the file is there already.
     */
    static Edit vendorOne(RuleContext ctx, String cls) {
        Path root = ctx.a.project.root();
        Path javaRoot = ctx.a.index.classes().stream().map(c -> sourceRoot(c.file().absPath())).filter(Objects::nonNull)
                .findFirst().orElse(root.resolve("src/main/java"));
        Path target = javaRoot.resolve(ctx.a.supportPackage.replace('.', '/')).resolve(cls + ".java");
        if (Files.exists(target)) {
            return null;
        }
        return Edit.create(root.relativize(target).toString().replace('\\', '/'), vendoredSource(cls, ctx.a.supportPackage));   // single classes (ProblemTraceId): no Boot-line variant
    }

    private static Path sourceRoot(Path javaFile) {
        for (Path dir = javaFile.getParent(); dir != null; dir = dir.getParent()) {
            if (dir.endsWith(Path.of("src", "main", "java"))) {
                return dir;
            }
        }
        return null;
    }
}

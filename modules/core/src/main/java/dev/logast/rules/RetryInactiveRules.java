package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.java.tree.J;

import java.util.*;

final class RetryInactiveRules extends ResilienceSupport {
    RetryInactiveRules(RuleContext ctx) {
        super(ctx);
    }

    private static final String ENABLE_RESILIENT = ResilienceActivation.ENABLE_RESILIENT;
    private static final String ENABLE_RETRY = ResilienceActivation.ENABLE_RETRY;

    /** A method (or class) carrying a retry annotation: where it is reported. */
    private record RetrySite(SourceFileInfo file, int line, String label) {
    }

    /**
     * RETRY_INACTIVE (#90): Spring Framework 7's {@code @Retryable} / {@code @ConcurrencyLimit} are "metadata" until
     * {@code @EnableResilientMethods} (or a RetryAnnotationBeanPostProcessor / ConcurrencyLimitBeanPostProcessor bean)
     * turns their processing on (Framework reference, "Resilience Features",
     * docs.spring.io/spring-framework/reference/core/resilience.html); Spring Boot does not enable them. Spring Retry's
     * {@code @Retryable} / {@code @CircuitBreaker} need {@code @EnableRetry} on a configuration class (spring-retry
     * README, "Java Configuration for Retry Proxies"). Without it the method runs once and the first failure is final.
     * AUTO: the enabling annotation goes onto the @SpringBootApplication class (a configuration class); Spring Retry's
     * only when AOP is on the classpath (its declarative retry needs it, README "Additional Dependencies"). Else report.
     */
    void retryInactive() {
        List<RetrySite> retry = new ArrayList<>();
        List<RetrySite> limit = new ArrayList<>();
        List<RetrySite> springRetry = new ArrayList<>();
        for (ClassInfo c : ctx.methodsOwners()) {
            collectRetry(c.file(), c.decl().getLeadingAnnotations(), Pos.line(c.decl().getName()), c.simpleName(),
                    retry, limit, springRetry);
        }
        for (MethodInfo m : ctx.methods()) {
            collectRetry(m.file(), m.decl().getLeadingAnnotations(), m.line(), m.label(), retry, limit, springRetry);
        }
        Set<String> missing = new TreeSet<>();
        List<RetrySite> sites = new ArrayList<>();
        List<String> what = new ArrayList<>();
        if (!retry.isEmpty() && !ResilienceActivation.springRetryableOn(ctx.a.index)) {
            missing.add(ENABLE_RESILIENT);
            sites.addAll(retry);
            what.add("@Retryable");
        }
        if (!limit.isEmpty() && !ResilienceActivation.concurrencyLimitOn(ctx.a.index)) {
            missing.add(ENABLE_RESILIENT);
            sites.addAll(limit);
            what.add("@ConcurrencyLimit");
        }
        if (!springRetry.isEmpty() && !ResilienceActivation.springRetryOn(ctx.a.index)) {
            missing.add(ENABLE_RETRY);
            sites.addAll(springRetry);
            what.add("Spring Retry's @Retryable");
        }
        sites.removeIf(s -> ctx.ignored(s.file(), s.line(), RuleCatalog.RETRY_INACTIVE));
        if (sites.isEmpty()) {
            return;
        }
        sites.sort(Comparator.comparing((RetrySite s) -> s.file().relPath()).thenComparingInt(RetrySite::line));
        String enablers = String.join(" and ", missing.stream().map(f -> "@" + simpleName(f)).toList());
        RetrySite first = sites.getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.RETRY_INACTIVE, "retry-inactive").at(first.file().relPath(), first.line())
                .title(String.join(" / ", what) + " without " + enablers + ": the annotation is metadata only, so "
                        + String.join(", ", sites.stream().map(RetrySite::label).distinct().toList())
                        + " run once and the first failure is final")
                .basis("no class is annotated with " + enablers + (missing.contains(ENABLE_RESILIENT)
                        ? " and no source declares a RetryAnnotationBeanPostProcessor / ConcurrencyLimitBeanPostProcessor bean" : ""))
                .doneWhen("a class is annotated with " + enablers + (missing.contains(ENABLE_RESILIENT)
                        ? " (or the post-processor beans are declared)" : ""));
        sites.stream().skip(1).forEach(s -> b.location(s.file().relPath(), s.line(), RuleCatalog.RETRY_INACTIVE));
        ClassInfo app = ctx.a.index.classes().stream()
                .filter(c -> c.decl().getLeadingAnnotations().stream().anyMatch(a -> Annotations.is(a, SPRING_BOOT_APPLICATION)))
                .min(Comparator.comparing(c -> c.file().relPath())).orElse(null);
        boolean aop = !missing.contains(ENABLE_RETRY) || ctx.a.project.probe().hasClass("org.aspectj.weaver.tools.PointcutParser");
        if (app == null || !aop) {
            b.suggestion("Add " + enablers + " to a @Configuration class"
                    + (aop ? "" : "; Spring Retry's annotations also need AOP at runtime (spring-boot-starter-aop on "
                    + "Spring Boot 3, spring-boot-starter-aspectj on 4), or move to Spring Framework 7's own @Retryable")
                    + ". Not applied automatically: " + (app == null ? "no @SpringBootApplication class found." : "AspectJ is not on the classpath."));
            return;
        }
        J.Annotation boot = app.decl().getLeadingAnnotations().stream().filter(a -> Annotations.is(a, SPRING_BOOT_APPLICATION))
                .findFirst().orElseThrow();
        SourceFileInfo f = app.file();
        int at = Pos.start(boot);
        String indent = Text.indentAt(f.text(), at);
        StringBuilder added = new StringBuilder();
        missing.forEach(fqn -> added.append('@').append(simpleName(fqn)).append('\n').append(indent));
        b.suggestion("Adds " + enablers + " to " + app.simpleName() + " (the @SpringBootApplication class): exactly what the "
                + "annotations ask for. Check the retry settings (maxRetries, delay, includes) now that they take effect.");
        b.edits(JavaEdits.imports(f, missing.toArray(String[]::new)));
        b.edit(dev.logast.orders.Edit.insert(f.relPath(), at, added.toString()));
    }

    private static void collectRetry(SourceFileInfo f, List<J.Annotation> annotations, int line, String label,
                                     List<RetrySite> retry, List<RetrySite> limit, List<RetrySite> springRetry) {
        for (J.Annotation a : annotations) {
            String fqn = annotationFqn(a, f);
            if (fqn == null) {
                continue;
            }
            RetrySite site = new RetrySite(f, line, label);
            switch (fqn) {
                case RESILIENCE_PKG + "Retryable" -> retry.add(site);
                case RESILIENCE_PKG + "ConcurrencyLimit" -> limit.add(site);
                case SPRING_RETRY_PKG + "Retryable", SPRING_RETRY_PKG + "CircuitBreaker" -> springRetry.add(site);
                default -> {
                }
            }
        }
    }
}

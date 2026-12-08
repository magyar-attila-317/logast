package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class BootExecutorRules extends ResilienceSupport {
    BootExecutorRules(RuleContext ctx) {
        super(ctx);
    }

    private boolean annotatedAnywhere(String fqn) {
        return ResilienceActivation.annotatedAnywhere(ctx.a.index, fqn);
    }

    // ---- Spring Boot's own executor and scheduler -----------------------------------------------

    private static final String ASYNC = "org.springframework.scheduling.annotation.Async";

    private boolean virtualThreads() {
        return ctx.a.springProperties.entrySet().stream().anyMatch(e -> e.getKey().replace("-", "").equalsIgnoreCase("spring.threads.virtual.enabled")
                && e.getValue().equalsIgnoreCase("true"));
    }

    /** A @Bean method of the service returns one of {@code types}. */
    private boolean declaresBean(String... types) {
        return ctx.methods().stream().filter(m -> m.decl().getLeadingAnnotations().stream()
                        .anyMatch(a -> Annotations.is(a, "org.springframework.context.annotation.Bean")))
                .map(m -> m.decl().getReturnTypeExpression() == null ? null : m.decl().getReturnTypeExpression().getType())
                .filter(Objects::nonNull)
                .anyMatch(t -> Arrays.stream(types).anyMatch(x -> TypeUtils.isAssignableTo(x, t)));
    }

    private boolean implemented(String type) {
        return ctx.methodsOwners().stream().anyMatch(c -> c.type() != null && TypeUtils.isAssignableTo(type, c.type()));
    }

    /**
     * UNBOUNDED_EXECUTOR, Boot's own executor (#90): with {@code @EnableAsync} and no Executor bean of the service's own,
     * {@code @Async} methods run on the auto-configured ThreadPoolTaskExecutor: "8 core threads" (Spring Boot reference,
     * "Task Execution and Scheduling", docs.spring.io/spring-boot/reference/features/task-execution-and-scheduling.html,
     * same in 3.5 and 4.x) and spring.task.execution.pool.queue-capacity defaulting to Integer.MAX_VALUE ("An unbounded
     * capacity does not increase the pool and therefore ignores the 'max-size' property", application properties
     * appendix). The auto-configuration backs off for an Executor bean unless spring.task.execution.mode=force; with
     * spring.threads.virtual.enabled it is a SimpleAsyncTaskExecutor without a pool. Report: the bound is a decision.
     */
    void bootTaskExecutor() {
        boolean forced = ctx.a.springProperties.entrySet().stream().anyMatch(e -> e.getKey().equals("spring.task.execution.mode")
                && e.getValue().equalsIgnoreCase("force"));
        if (property("spring.task.execution.pool.queue-capacity") || virtualThreads()
                || !annotatedAnywhere("org.springframework.scheduling.annotation.EnableAsync")
                || !forced && declaresBean("java.util.concurrent.Executor")
                || implemented("org.springframework.scheduling.annotation.AsyncConfigurer")) {
            return;
        }
        List<MethodInfo> async = ctx.methods().stream().filter(this::onBootExecutor)
                .filter(m -> !ctx.ignored(m.file(), m.line(), RuleCatalog.UNBOUNDED_EXECUTOR))
                .sorted(Comparator.comparing((MethodInfo m) -> m.file().relPath()).thenComparingInt(MethodInfo::line)).toList();
        if (async.isEmpty()) {
            return;
        }
        MethodInfo first = async.getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.UNBOUNDED_EXECUTOR, "boot-task-executor").at(first.file().relPath(), first.line())
                .title("@Async methods run on Spring Boot's auto-configured executor, whose queue is unbounded "
                        + "(spring.task.execution.pool.queue-capacity defaults to Integer.MAX_VALUE): under load tasks pile up "
                        + "behind 8 threads until memory runs out, and max-size never takes effect ("
                        + String.join(", ", async.stream().map(MethodInfo::label).toList()) + ")")
                .suggestion("Bound it: spring.task.execution.pool.queue-capacity (with max-size above the 8 core threads), "
                        + "and decide what a full queue means for the callers (a TaskRejectedException, or a rejection "
                        + "policy on your own executor); or run @Async on virtual threads (spring.threads.virtual.enabled: true).")
                .basis("@EnableAsync is present, no Executor bean or AsyncConfigurer of the service's own replaces Spring "
                        + "Boot's executor, and the Spring configuration sets neither spring.task.execution.pool.queue-capacity "
                        + "nor spring.threads.virtual.enabled: true")
                .doneWhen("spring.task.execution.pool.queue-capacity or spring.threads.virtual.enabled: true is set in the "
                        + "Spring configuration, or the service declares its own Executor bean / AsyncConfigurer");
        async.stream().skip(1).forEach(m -> b.location(m.file().relPath(), m.line(), RuleCatalog.UNBOUNDED_EXECUTOR));
    }

    /** {@code @Async} (on the method or its class) without a qualifier, or naming Boot's executor bean. */
    private boolean onBootExecutor(MethodInfo m) {
        J.Annotation a = m.decl().getLeadingAnnotations().stream().filter(x -> Annotations.is(x, ASYNC)).findFirst()
                .orElse(m.owner().decl().getLeadingAnnotations().stream().filter(x -> Annotations.is(x, ASYNC)).findFirst().orElse(null));
        if (a == null || m.decl().getBody() == null) {
            return false;
        }
        String name = Annotations.stringAttribute(a, "value").orElse("");
        return name.isEmpty() || name.equals("applicationTaskExecutor") || name.equals("taskExecutor");
    }

    /**
     * SCHEDULER_SINGLE_THREAD (#90): "The ThreadPoolTaskScheduler uses one thread by default" (Spring Boot reference,
     * "Task Execution and Scheduling", 3.5 and 4.x; spring.task.scheduling.pool.size defaults to 1), so with two or more
     * @Scheduled jobs one slow run delays every other job. Boot's scheduler backs off for a TaskScheduler or
     * ScheduledExecutorService bean (TaskSchedulingConfigurations, 3.5 and 4.0), and with virtual threads it is a
     * SimpleAsyncTaskScheduler without a pool. Report: more threads let jobs run concurrently, a decision.
     */
    void singleThreadScheduler() {
        if (property("spring.task.scheduling.pool.size") || virtualThreads()
                || !annotatedAnywhere("org.springframework.scheduling.annotation.EnableScheduling")
                || declaresBean("org.springframework.scheduling.TaskScheduler", "java.util.concurrent.ScheduledExecutorService")
                || implemented("org.springframework.scheduling.annotation.SchedulingConfigurer")) {
            return;
        }
        List<MethodInfo> jobs = ctx.a.entrypoints.stream().filter(ep -> ep.kind() == Entrypoint.Kind.SCHEDULED)
                .map(Entrypoint::method).distinct()
                .sorted(Comparator.comparing((MethodInfo m) -> m.file().relPath()).thenComparingInt(MethodInfo::line)).toList();
        if (jobs.size() < 2 || jobs.stream().allMatch(m -> ctx.ignored(m.file(), m.line(), RuleCatalog.SCHEDULER_SINGLE_THREAD))) {
            return;
        }
        jobs = jobs.stream().filter(m -> !ctx.ignored(m.file(), m.line(), RuleCatalog.SCHEDULER_SINGLE_THREAD)).toList();
        MethodInfo first = jobs.getFirst();
        OrderBuilder b = ctx.order(RuleCatalog.SCHEDULER_SINGLE_THREAD, "scheduler-pool").at(first.file().relPath(), first.line())
                .title(jobs.size() + " @Scheduled jobs share Spring Boot's scheduler, which has one thread by default: one slow "
                        + "or stuck run delays every other job (" + String.join(", ", jobs.stream().map(MethodInfo::label).toList()) + ")")
                .suggestion("Set spring.task.scheduling.pool.size to the number of jobs that may run at the same time (they "
                        + "then run concurrently: check that they do not share state), or run them on virtual threads "
                        + "(spring.threads.virtual.enabled: true).")
                .basis("@EnableScheduling is present, no TaskScheduler / ScheduledExecutorService bean or SchedulingConfigurer "
                        + "of the service's own replaces Spring Boot's scheduler, and the Spring configuration sets neither "
                        + "spring.task.scheduling.pool.size nor spring.threads.virtual.enabled: true")
                .doneWhen("spring.task.scheduling.pool.size or spring.threads.virtual.enabled: true is set in the Spring "
                        + "configuration, or the service declares its own TaskScheduler bean / SchedulingConfigurer");
        jobs.stream().skip(1).forEach(m -> b.location(m.file().relPath(), m.line(), RuleCatalog.SCHEDULER_SINGLE_THREAD));
    }
}

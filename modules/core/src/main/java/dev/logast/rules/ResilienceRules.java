package dev.logast.rules;
import dev.logast.catalog.RuleCatalog;


/**
 * {@code resilience} pack: what turns a slow or failing dependency into an outage.
 * <ul>
 *   <li>HTTP_CLIENT_NO_TIMEOUT: Spring HTTP clients without connect/read timeouts (Boot sets none), JDK HttpClient
 *       without a connect timeout;</li>
 *   <li>KAFKA_NO_ERROR_HANDLER: listeners on Boot's default error handling: 9 immediate retries, then the record is
 *       logged and skipped;</li>
 *   <li>RABBIT_NO_ERROR_HANDLER: RabbitMQ listeners on Boot's defaults: a failing message is requeued without end;</li>
 *   <li>RETRY_IN_TRANSACTION: a @Retryable @Transactional method joining a caller's transaction;</li>
 *   <li>UNBOUNDED_EXECUTOR: thread pools with unbounded threads or queues (memory, latency under load);</li>
 *   <li>BLOCKING_WAIT_UNBOUNDED: {@code future.get()}, {@code join()}, {@code latch.await()} without a timeout on a
 *       request/message path: one stuck dependency holds the request thread forever;</li>
 *   <li>SHUTDOWN_NOT_GRACEFUL, HEALTH_PROBE_MISCONFIGURED, READINESS_WITHOUT_DATABASE: rollouts that cut work off and
 *       traffic that reaches instances that cannot serve it (service-level: only with a @SpringBootApplication);</li>
 *   <li>CACHE_UNBOUNDED: Spring caches without a size bound;</li>
 *   <li>RETRY_SETTINGS_HARDCODED: retry attempts and delays written into @Retryable ({@link RetrySettingsRules});</li>
 *   <li>RETRY_RECOMMENDED, NESTED_RETRY: idempotent calls nothing retries, retries inside retries ({@link RetryCoverageRules}).</li>
 * </ul>
 * Method bodies and field initializers are both scanned (executors and clients usually live in fields).
 */
final class ResilienceRules {
    private final RuleContext ctx;

    ResilienceRules(RuleContext ctx) {
        this.ctx = ctx;
    }

    /** #398: each part is a class of its own; they run in this order (the findings' order). */
    void run() {
        if (ctx.enabled(RuleCatalog.DB_NO_TIMEOUT)) {
            new DbTimeoutRules(ctx).dbTimeouts();
        }
        if (ctx.enabled(RuleCatalog.REMOTE_CALL_IN_TRANSACTION)) {
            new RemoteInTransactionRules(ctx).remoteInTransaction();
        }
        if (ctx.enabled(RuleCatalog.SCHEDULED_WITHOUT_LOCK) && !ctx.policy.resilience().singleInstance()) {
            new ScheduledLockRules(ctx).scheduledWithoutLock();
        }
        if (ctx.enabled(RuleCatalog.RETRY_INACTIVE)) {
            new RetryInactiveRules(ctx).retryInactive();
        }
        BootExecutorRules boot = new BootExecutorRules(ctx);
        if (ctx.enabled(RuleCatalog.UNBOUNDED_EXECUTOR)) {
            boot.bootTaskExecutor();
        }
        if (ctx.enabled(RuleCatalog.SCHEDULER_SINGLE_THREAD)) {
            boot.singleThreadScheduler();
        }
        RolloutRules rollout = new RolloutRules(ctx);
        if (ctx.enabled(RuleCatalog.SHUTDOWN_NOT_GRACEFUL)) {
            rollout.shutdown();
        }
        if (ctx.enabled(RuleCatalog.HEALTH_PROBE_MISCONFIGURED) || ctx.enabled(RuleCatalog.READINESS_WITHOUT_DATABASE)) {
            rollout.probes();
        }
        if (ctx.enabled(RuleCatalog.CACHE_UNBOUNDED)) {
            new CacheRules(ctx).caches();
        }
        if (ctx.enabled(RuleCatalog.RABBIT_NO_ERROR_HANDLER)) {
            new RabbitRules(ctx).rabbit();
        }
        if (ctx.enabled(RuleCatalog.RETRY_IN_TRANSACTION)) {
            new RetryInTransactionRules(ctx).retryInTransaction();
        }
        if (ctx.enabled(RuleCatalog.RETRY_SETTINGS_HARDCODED)) {
            new RetrySettingsRules(ctx).run();
        }
        if (ctx.enabled(RuleCatalog.RETRY_RECOMMENDED) || ctx.enabled(RuleCatalog.NESTED_RETRY) || ctx.enabled(RuleCatalog.RETRY_BYPASSED)) {
            new RetryCoverageRules(ctx).run();
        }
        new TimeoutScanRules(ctx).run();
        if (ctx.enabled(RuleCatalog.KAFKA_NO_ERROR_HANDLER)) {
            new KafkaRules(ctx).kafka();
        }
    }
}

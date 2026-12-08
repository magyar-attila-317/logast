package dev.logast.catalog;

import java.util.*;

/**
 * Every rule logast has: its id, the packs it belongs to, the pipeline step its fixes run in, and its default
 * severity. What the policy validates against and what the rules run under; it depends on neither.
 */
public final class RuleCatalog {
    private RuleCatalog() {
    }

    public static final String SWALLOWED_EXCEPTION = "SWALLOWED_EXCEPTION";
    public static final String LOST_THROWABLE = "LOST_THROWABLE";
    public static final String LOG_AND_RETHROW = "LOG_AND_RETHROW";
    public static final String STRING_CONCAT_LOG = "STRING_CONCAT_LOG";
    public static final String LOG_FORMAT = "LOG_FORMAT";
    public static final String GLOSSARY_VIOLATION = "GLOSSARY_VIOLATION";
    public static final String PII_IN_LOG = "PII_IN_LOG";
    public static final String MDC_NOT_CLOSEABLE = "MDC_NOT_CLOSEABLE";
    public static final String MANUAL_TRACE_MDC = "MANUAL_TRACE_MDC";
    public static final String TRACE_KEY_HOLDS_APP_ID = "TRACE_KEY_HOLDS_APP_ID";
    public static final String MISSING_DOMAIN_MDC = "MISSING_DOMAIN_MDC";
    public static final String ENTRYPOINT_NOT_OBSERVED = "ENTRYPOINT_NOT_OBSERVED";
    public static final String ENTRYPOINT_SILENT = "ENTRYPOINT_SILENT";
    public static final String ASYNC_CONTEXT_LOSS = "ASYNC_CONTEXT_LOSS";
    public static final String REACTIVE_CONTEXT_LOSS = "REACTIVE_CONTEXT_LOSS";
    public static final String SETUP_OTEL_STARTER = "SETUP_OTEL_STARTER";
    public static final String SETUP_SUPPORT_STARTER = "SETUP_SUPPORT_STARTER";
    public static final String SETUP_LOGBACK_XML = "SETUP_LOGBACK_XML";
    public static final String SETUP_STRUCTURED_LOGGING = "SETUP_STRUCTURED_LOGGING";
    public static final String MESSAGE_PHRASING = "MESSAGE_PHRASING";
    public static final String MDC_KEY_ALIAS = "MDC_KEY_ALIAS";
    public static final String LOG_KEY_NESTING_CONFLICT = "LOG_KEY_NESTING_CONFLICT";
    public static final String LOG_ID_MISSING = "LOG_ID_MISSING";
    public static final String MDC_KEY_NOT_IN_LOG_OUTPUT = "MDC_KEY_NOT_IN_LOG_OUTPUT";
    public static final String MDC_VALUE_UNVALIDATED = "MDC_VALUE_UNVALIDATED";
    public static final String LOG_KEY_STYLE = "LOG_KEY_STYLE";
    public static final String REPEATED_LOG_VALUE = "REPEATED_LOG_VALUE";
    public static final String MDC_CLEAR = "MDC_CLEAR";
    public static final String MDC_NESTED_KEY = "MDC_NESTED_KEY";
    public static final String MDC_NOT_OWNER = "MDC_NOT_OWNER";
    public static final String JOB_OUTCOME_MISSING = "JOB_OUTCOME_MISSING";
    public static final String SKIP_UNLOGGED = "SKIP_UNLOGGED";
    public static final String STATE_CHANGE_UNLOGGED = "STATE_CHANGE_UNLOGGED";
    public static final String BATCH_SUMMARY_MISSING = "BATCH_SUMMARY_MISSING";
    public static final String DB_OUTCOME_UNLOGGED = "DB_OUTCOME_UNLOGGED";
    public static final String SETUP_SERVICE_IDENTITY = "SETUP_SERVICE_IDENTITY";
    public static final String LIFECYCLE_UNEVEN = "LIFECYCLE_UNEVEN";
    public static final String ROW_BY_ROW_WRITE = "ROW_BY_ROW_WRITE";
    public static final String METRIC_OUTCOME_UNMEASURED = "METRIC_OUTCOME_UNMEASURED";
    public static final String METRIC_CATALOG = "METRIC_CATALOG";
    public static final String MESSAGE_SUGGESTED = "MESSAGE_SUGGESTED";
    public static final String LOG_OBJECT_ARGUMENT = "LOG_OBJECT_ARGUMENT";
    public static final String LOG_COLLECTION_ARGUMENT = "LOG_COLLECTION_ARGUMENT";
    public static final String LOG_HELPER = "LOG_HELPER";
    public static final String MESSAGE_VAGUE = "MESSAGE_VAGUE";
    public static final String BUSINESS_EVENT_TIMESTAMP = "BUSINESS_EVENT_TIMESTAMP";
    public static final String LOG_KEY_VALUE_IN_MDC = "LOG_KEY_VALUE_IN_MDC";
    public static final String AREA_MDC_MISSING = "AREA_MDC_MISSING";
    public static final String LOG_LEVEL = "LOG_LEVEL";
    public static final String EXCEPTION_LOGGED_TWICE = "EXCEPTION_LOGGED_TWICE";
    public static final String HTTP_CLIENT_UNTRACED = "HTTP_CLIENT_UNTRACED";
    public static final String TRACING_SAMPLING = "TRACING_SAMPLING";
    public static final String SCHEDULED_TASK_UNTRACED = "SCHEDULED_TASK_UNTRACED";
    public static final String KAFKA_OBSERVATION_DISABLED = "KAFKA_OBSERVATION_DISABLED";
    public static final String RABBIT_OBSERVATION_DISABLED = "RABBIT_OBSERVATION_DISABLED";
    public static final String JOB_LAUNCH_UNTRACED = "JOB_LAUNCH_UNTRACED";
    public static final String OBSERVED_ANNOTATION_INACTIVE = "OBSERVED_ANNOTATION_INACTIVE";
    public static final String SPAN_NOT_CLOSED = "SPAN_NOT_CLOSED";
    public static final String TRACING_EXPORT_UNCONFIGURED = "TRACING_EXPORT_UNCONFIGURED";
    public static final String SPAN_NAME_DYNAMIC = "SPAN_NAME_DYNAMIC";
    public static final String TRACE_ID_NOT_LOGGED = "TRACE_ID_NOT_LOGGED";
    public static final String SSE_BROADCAST_CONTEXT = "SSE_BROADCAST_CONTEXT";
    public static final String RUNTIME_TRACE_LOST = "RUNTIME_TRACE_LOST";
    public static final String RUNTIME_MDC_LOST = "RUNTIME_MDC_LOST";
    public static final String RUNTIME_NULL_VALUE = "RUNTIME_NULL_VALUE";
    public static final String LOG_IN_LOOP = "LOG_IN_LOOP";
    public static final String LOG_VOLUME = "LOG_VOLUME";
    public static final String METRIC_NAMING = "METRIC_NAMING";
    public static final String METRIC_HIGH_CARDINALITY_TAG = "METRIC_HIGH_CARDINALITY_TAG";
    public static final String METRIC_DIRECT_REGISTRY = "METRIC_DIRECT_REGISTRY";
    public static final String METRIC_TAG_KEY = "METRIC_TAG_KEY";
    public static final String METRIC_TAG_VALUE = "METRIC_TAG_VALUE";
    public static final String METRIC_REGISTERED_PER_CALL = "METRIC_REGISTERED_PER_CALL";
    public static final String METRIC_GAUGE_WEAK_REF = "METRIC_GAUGE_WEAK_REF";
    public static final String BUSINESS_EVENT_UNMEASURED = "BUSINESS_EVENT_UNMEASURED";
    public static final String METRIC_TAG_KEYS_MISMATCH = "METRIC_TAG_KEYS_MISMATCH";
    // resilience
    public static final String HTTP_CLIENT_NO_TIMEOUT = "HTTP_CLIENT_NO_TIMEOUT";
    public static final String KAFKA_NO_ERROR_HANDLER = "KAFKA_NO_ERROR_HANDLER";
    public static final String UNBOUNDED_EXECUTOR = "UNBOUNDED_EXECUTOR";
    public static final String BLOCKING_WAIT_UNBOUNDED = "BLOCKING_WAIT_UNBOUNDED";
    public static final String DB_NO_TIMEOUT = "DB_NO_TIMEOUT";
    public static final String REMOTE_CALL_IN_TRANSACTION = "REMOTE_CALL_IN_TRANSACTION";
    public static final String SCHEDULED_WITHOUT_LOCK = "SCHEDULED_WITHOUT_LOCK";
    public static final String RETRY_INACTIVE = "RETRY_INACTIVE";
    public static final String SCHEDULER_SINGLE_THREAD = "SCHEDULER_SINGLE_THREAD";
    public static final String SHUTDOWN_NOT_GRACEFUL = "SHUTDOWN_NOT_GRACEFUL";
    public static final String HEALTH_PROBE_MISCONFIGURED = "HEALTH_PROBE_MISCONFIGURED";
    public static final String READINESS_WITHOUT_DATABASE = "READINESS_WITHOUT_DATABASE";
    public static final String CACHE_UNBOUNDED = "CACHE_UNBOUNDED";
    public static final String RABBIT_NO_ERROR_HANDLER = "RABBIT_NO_ERROR_HANDLER";
    public static final String RETRY_IN_TRANSACTION = "RETRY_IN_TRANSACTION";
    public static final String RETRY_SETTINGS_HARDCODED = "RETRY_SETTINGS_HARDCODED";
    public static final String RETRY_RECOMMENDED = "RETRY_RECOMMENDED";
    public static final String NESTED_RETRY = "NESTED_RETRY";
    public static final String RETRY_BYPASSED = "RETRY_BYPASSED";
    // errors
    public static final String ERROR_DETAILS_EXPOSED = "ERROR_DETAILS_EXPOSED";
    public static final String ERROR_RESPONSE_UNTRACED = "ERROR_RESPONSE_UNTRACED";
    public static final String ASYNC_ERROR_LOST = "ASYNC_ERROR_LOST";
    public static final String CAUSE_DROPPED = "CAUSE_DROPPED";
    public static final String CATCH_ALL_DEFAULT = "CATCH_ALL_DEFAULT";
    public static final String AUDIT_FAILURES_UNRECORDED = "AUDIT_FAILURES_UNRECORDED";
    public static final String AUDIT_RECORD_INCOMPLETE = "AUDIT_RECORD_INCOMPLETE";
    public static final String AUDIT_LOG_MIXED = "AUDIT_LOG_MIXED";
    public static final String DATA_CHANGES_UNAUDITED = "DATA_CHANGES_UNAUDITED";
    public static final String UNMAPPED_EXCEPTION = "UNMAPPED_EXCEPTION";
    public static final String CLIENT_ERROR_AS_SERVER_ERROR = "CLIENT_ERROR_AS_SERVER_ERROR";
    public static final String PROBLEM_DETAILS_DISABLED = "PROBLEM_DETAILS_DISABLED";
    public static final String UNEXPECTED_ERROR_UNLOGGED = "UNEXPECTED_ERROR_UNLOGGED";
    public static final String ERROR_HANDLER_STATUS_OK = "ERROR_HANDLER_STATUS_OK";
    public static final String TX_COMMITS_ON_CHECKED = "TX_COMMITS_ON_CHECKED";
    public static final String REQUEST_NOT_VALIDATED = "REQUEST_NOT_VALIDATED";
    // audit
    public static final String AUDIT_MISSING = "AUDIT_MISSING";
    public static final String AUDIT_SECURITY_EVENTS = "AUDIT_SECURITY_EVENTS";
    public static final String AUDIT_LOGGER_UNROUTED = "AUDIT_LOGGER_UNROUTED";
    public static final String AUDIT_BEFORE_COMMIT = "AUDIT_BEFORE_COMMIT";
    public static final String AUDIT_RECORD_SECRET = "AUDIT_RECORD_SECRET";
    public static final String AUDIT_ACTOR_LOST_ASYNC = "AUDIT_ACTOR_LOST_ASYNC";

    /**
     * Rules whose AUTO fixes use logast's support classes ({@link RuleContext#dependOnStarter} checks the list).
     * SETUP_SUPPORT_STARTER belongs to each of their packs.
     */
    public static final Set<String> SUPPORT_USERS = Set.of(ENTRYPOINT_NOT_OBSERVED, MISSING_DOMAIN_MDC, ENTRYPOINT_SILENT,
            ASYNC_CONTEXT_LOSS, SCHEDULED_TASK_UNTRACED, REPEATED_LOG_VALUE, MDC_NOT_CLOSEABLE, MDC_CLEAR, MDC_NESTED_KEY,
            MDC_KEY_ALIAS, JOB_OUTCOME_MISSING, DB_OUTCOME_UNLOGGED, BUSINESS_EVENT_UNMEASURED, METRIC_OUTCOME_UNMEASURED,
            JOB_LAUNCH_UNTRACED, ERROR_RESPONSE_UNTRACED);

    /**
     * The support class a rule's fix needs alone, for the rules whose fixes need one class and not the core set
     * (ObservedContext, MdcScope, …). With only such rules selected, vendor mode copies just that class (the rule does,
     * see ErrorRules) and dependency mode adds the starter only when the fix applies.
     */
    public static final Map<String, String> SUPPORT_SINGLE_CLASS = Map.of(ERROR_RESPONSE_UNTRACED, "ProblemTraceId");

    /** Rule → packs it belongs to. A rule runs when any of its packs is selected (policy.packs / --pack). */
    private static final Map<String, Set<String>> PACKS = new HashMap<>();

    static {
        for (String r : List.of(SWALLOWED_EXCEPTION, LOST_THROWABLE, LOG_AND_RETHROW, EXCEPTION_LOGGED_TWICE,
                STRING_CONCAT_LOG, LOG_FORMAT, GLOSSARY_VIOLATION, PII_IN_LOG, MDC_NOT_CLOSEABLE, MDC_KEY_ALIAS,
                MISSING_DOMAIN_MDC, AREA_MDC_MISSING, ENTRYPOINT_SILENT, MESSAGE_PHRASING, LOG_KEY_STYLE, LOG_LEVEL, REPEATED_LOG_VALUE,
                MDC_CLEAR, MDC_NESTED_KEY, MDC_NOT_OWNER, JOB_OUTCOME_MISSING, SKIP_UNLOGGED, STATE_CHANGE_UNLOGGED,
                BATCH_SUMMARY_MISSING, DB_OUTCOME_UNLOGGED, MESSAGE_SUGGESTED, LIFECYCLE_UNEVEN, LOG_OBJECT_ARGUMENT, LOG_COLLECTION_ARGUMENT, LOG_HELPER, MESSAGE_VAGUE, BUSINESS_EVENT_TIMESTAMP, LOG_KEY_VALUE_IN_MDC, LOG_KEY_NESTING_CONFLICT, LOG_ID_MISSING,
                SETUP_LOGBACK_XML, SETUP_STRUCTURED_LOGGING, RUNTIME_MDC_LOST, RUNTIME_NULL_VALUE, LOG_IN_LOOP, LOG_VOLUME, MDC_KEY_NOT_IN_LOG_OUTPUT, MDC_VALUE_UNVALIDATED)) {
            PACKS.put(r, Set.of("logging"));
        }
        for (String r : List.of(ENTRYPOINT_NOT_OBSERVED, MANUAL_TRACE_MDC, TRACE_KEY_HOLDS_APP_ID, SETUP_OTEL_STARTER, HTTP_CLIENT_UNTRACED,
                KAFKA_OBSERVATION_DISABLED, RABBIT_OBSERVATION_DISABLED, JOB_LAUNCH_UNTRACED, RUNTIME_TRACE_LOST, TRACING_SAMPLING,
                SPAN_NOT_CLOSED, TRACING_EXPORT_UNCONFIGURED, SPAN_NAME_DYNAMIC, TRACE_ID_NOT_LOGGED)) {
            PACKS.put(r, Set.of("tracing"));
        }
        // one switch for @Observed / @NewSpan (tracing) and @Observed / @Timed / @Counted (metrics): each pack alone turns it on
        PACKS.put(OBSERVED_ANNOTATION_INACTIVE, Set.of("tracing", "metrics"));
        // context propagation matters to MDC (logging) and spans (tracing); the starter serves every pack
        PACKS.put(ASYNC_CONTEXT_LOSS, Set.of("logging", "tracing"));
        PACKS.put(SCHEDULED_TASK_UNTRACED, Set.of("logging", "tracing"));
        // a broadcast's per-subscriber lines: the subscriber is missing from MDC (logging) and the line sits in the
        // sender's trace, not the subscriber's (tracing)
        PACKS.put(SSE_BROADCAST_CONTEXT, Set.of("logging", "tracing"));
        // one switch makes the trace (tracing) and the trace ids in log lines (logging) follow a Reactor pipeline (#14)
        PACKS.put(REACTIVE_CONTEXT_LOSS, Set.of("logging", "tracing"));
        for (String r : List.of(METRIC_NAMING, METRIC_HIGH_CARDINALITY_TAG, METRIC_DIRECT_REGISTRY, METRIC_TAG_KEY,
                METRIC_TAG_VALUE, METRIC_REGISTERED_PER_CALL, METRIC_GAUGE_WEAK_REF, BUSINESS_EVENT_UNMEASURED, METRIC_TAG_KEYS_MISMATCH)) {
            PACKS.put(r, Set.of("metrics"));
        }
        for (String r : List.of(HTTP_CLIENT_NO_TIMEOUT, KAFKA_NO_ERROR_HANDLER, UNBOUNDED_EXECUTOR, BLOCKING_WAIT_UNBOUNDED, ROW_BY_ROW_WRITE,
                DB_NO_TIMEOUT, REMOTE_CALL_IN_TRANSACTION, SCHEDULED_WITHOUT_LOCK, RETRY_INACTIVE, SCHEDULER_SINGLE_THREAD,
                SHUTDOWN_NOT_GRACEFUL, HEALTH_PROBE_MISCONFIGURED, READINESS_WITHOUT_DATABASE, CACHE_UNBOUNDED,
                RABBIT_NO_ERROR_HANDLER, RETRY_IN_TRANSACTION, RETRY_SETTINGS_HARDCODED, RETRY_RECOMMENDED, NESTED_RETRY, RETRY_BYPASSED)) {
            PACKS.put(r, Set.of("resilience"));
        }
        for (String r : List.of(ERROR_DETAILS_EXPOSED, UNMAPPED_EXCEPTION, CLIENT_ERROR_AS_SERVER_ERROR, PROBLEM_DETAILS_DISABLED,
                ERROR_RESPONSE_UNTRACED, ASYNC_ERROR_LOST, CAUSE_DROPPED, CATCH_ALL_DEFAULT, UNEXPECTED_ERROR_UNLOGGED,
                ERROR_HANDLER_STATUS_OK, TX_COMMITS_ON_CHECKED, REQUEST_NOT_VALIDATED)) {
            PACKS.put(r, Set.of("errors"));
        }
        for (String r : List.of(AUDIT_MISSING, AUDIT_SECURITY_EVENTS, AUDIT_FAILURES_UNRECORDED, AUDIT_RECORD_INCOMPLETE, AUDIT_LOG_MIXED, DATA_CHANGES_UNAUDITED,
                AUDIT_LOGGER_UNROUTED, AUDIT_BEFORE_COMMIT, AUDIT_RECORD_SECRET, AUDIT_ACTOR_LOST_ASYNC)) {
            PACKS.put(r, Set.of("audit"));
        }
        // service name/version on logs, meters and spans: the packs that emit telemetry
        PACKS.put(SETUP_SERVICE_IDENTITY, Set.of("logging", "tracing", "metrics"));
        PACKS.put(METRIC_OUTCOME_UNMEASURED, Set.of("metrics"));
        PACKS.put(METRIC_CATALOG, Set.of("metrics"));
        // the support set-up belongs to every pack whose fixes use it: a pack selected on its own brings it along (#87)
        Set<String> supportPacks = new TreeSet<>();
        SUPPORT_USERS.forEach(r -> supportPacks.addAll(PACKS.get(r)));
        PACKS.put(SETUP_SUPPORT_STARTER, Set.copyOf(supportPacks));
    }

    /**
     * The pipeline step a rule belongs to (docs/pipeline-plan.md). {@code apply} runs the steps in this order on a
     * scratch copy, with a rescan in between, so each step sees the real result of the previous ones: first add what
     * is missing (setup, structure, lines), then polish (MDC, messages, exceptions, levels), then report.
     */
    public enum Step { SETUP, STRUCTURE, LINES, MDC, MESSAGES, EXCEPTIONS, LEVELS, REPORTS }

    private static final Map<String, Step> STEPS = new HashMap<>();

    static {
        for (String r : List.of(SETUP_SUPPORT_STARTER, SETUP_OTEL_STARTER, SETUP_LOGBACK_XML, SETUP_STRUCTURED_LOGGING,
                SETUP_SERVICE_IDENTITY, TRACING_SAMPLING, KAFKA_OBSERVATION_DISABLED, RABBIT_OBSERVATION_DISABLED, ERROR_RESPONSE_UNTRACED, DB_NO_TIMEOUT, HTTP_CLIENT_UNTRACED, HTTP_CLIENT_NO_TIMEOUT,
                JOB_LAUNCH_UNTRACED, RETRY_INACTIVE, OBSERVED_ANNOTATION_INACTIVE, REACTIVE_CONTEXT_LOSS,
                // a retry answered "yes" in retry.yaml (#109) is added before RETRY_INACTIVE enables it (same step, next
                // round) and RETRY_SETTINGS_HARDCODED (structure) moves its values: one pass
                RETRY_RECOMMENDED,
                // #269: the key is renamed before MDC_NOT_CLOSEABLE scopes it (next step, after a rescan)
                TRACE_KEY_HOLDS_APP_ID)) {
            STEPS.put(r, Step.SETUP);
        }
        for (String r : List.of(MDC_NOT_CLOSEABLE, MDC_CLEAR, MDC_NOT_OWNER, ENTRYPOINT_NOT_OBSERVED, SCHEDULED_TASK_UNTRACED,
                ASYNC_CONTEXT_LOSS, AUDIT_LOG_MIXED, RETRY_SETTINGS_HARDCODED)) {
            STEPS.put(r, Step.STRUCTURE);
        }
        // BUSINESS_EVENT_UNMEASURED reads the lifecycle lines: it goes with the step that adds them (a job outcome
        // line can be what makes a method a business event), not before it
        for (String r : List.of(ENTRYPOINT_SILENT, JOB_OUTCOME_MISSING, BATCH_SUMMARY_MISSING, SKIP_UNLOGGED, STATE_CHANGE_UNLOGGED,
                DB_OUTCOME_UNLOGGED, LIFECYCLE_UNEVEN, SWALLOWED_EXCEPTION, LOST_THROWABLE, BUSINESS_EVENT_UNMEASURED,
                ASYNC_ERROR_LOST, UNEXPECTED_ERROR_UNLOGGED)) {
            STEPS.put(r, Step.LINES);
        }
        // LOG_ID_MISSING (#120) with them: an id it adds to several lines of a method is then REPEATED_LOG_VALUE's to move
        // into MDC, in the same step's rounds (one pass)
        for (String r : List.of(MISSING_DOMAIN_MDC, REPEATED_LOG_VALUE, MDC_KEY_ALIAS, MDC_NESTED_KEY, AREA_MDC_MISSING, LOG_ID_MISSING)) {
            STEPS.put(r, Step.MDC);
        }
        for (String r : List.of(LOG_FORMAT, STRING_CONCAT_LOG, LOG_KEY_STYLE, GLOSSARY_VIOLATION, MESSAGE_PHRASING, PII_IN_LOG,
                LOG_OBJECT_ARGUMENT, LOG_COLLECTION_ARGUMENT, LOG_KEY_VALUE_IN_MDC, MESSAGE_SUGGESTED, MESSAGE_VAGUE, BUSINESS_EVENT_TIMESTAMP, LOG_HELPER)) {
            STEPS.put(r, Step.MESSAGES);
        }
        for (String r : List.of(LOG_AND_RETHROW, EXCEPTION_LOGGED_TWICE, CAUSE_DROPPED)) {
            STEPS.put(r, Step.EXCEPTIONS);
        }
        for (String r : List.of(LOG_LEVEL, LOG_IN_LOOP, LOG_VOLUME)) {
            STEPS.put(r, Step.LEVELS);
        }
        for (String r : List.of(METRIC_NAMING, METRIC_HIGH_CARDINALITY_TAG, METRIC_DIRECT_REGISTRY, METRIC_TAG_KEY, METRIC_TAG_VALUE,
                METRIC_REGISTERED_PER_CALL, METRIC_GAUGE_WEAK_REF, METRIC_TAG_KEYS_MISMATCH, METRIC_OUTCOME_UNMEASURED, METRIC_CATALOG,
                UNBOUNDED_EXECUTOR, KAFKA_NO_ERROR_HANDLER, BLOCKING_WAIT_UNBOUNDED, ROW_BY_ROW_WRITE, REMOTE_CALL_IN_TRANSACTION, SCHEDULED_WITHOUT_LOCK, SCHEDULER_SINGLE_THREAD, SHUTDOWN_NOT_GRACEFUL, HEALTH_PROBE_MISCONFIGURED, READINESS_WITHOUT_DATABASE, CACHE_UNBOUNDED, RABBIT_NO_ERROR_HANDLER, RETRY_IN_TRANSACTION, NESTED_RETRY, RETRY_BYPASSED, CATCH_ALL_DEFAULT, AUDIT_FAILURES_UNRECORDED, AUDIT_RECORD_INCOMPLETE, DATA_CHANGES_UNAUDITED, ERROR_DETAILS_EXPOSED,
                UNMAPPED_EXCEPTION, CLIENT_ERROR_AS_SERVER_ERROR, PROBLEM_DETAILS_DISABLED, ERROR_HANDLER_STATUS_OK, TX_COMMITS_ON_CHECKED, REQUEST_NOT_VALIDATED, AUDIT_MISSING, AUDIT_SECURITY_EVENTS,
                AUDIT_LOGGER_UNROUTED, AUDIT_BEFORE_COMMIT, AUDIT_RECORD_SECRET, AUDIT_ACTOR_LOST_ASYNC,
                MANUAL_TRACE_MDC, LOG_KEY_NESTING_CONFLICT, SPAN_NOT_CLOSED, TRACING_EXPORT_UNCONFIGURED, SPAN_NAME_DYNAMIC, TRACE_ID_NOT_LOGGED, SSE_BROADCAST_CONTEXT, RUNTIME_TRACE_LOST, RUNTIME_MDC_LOST, RUNTIME_NULL_VALUE, MDC_VALUE_UNVALIDATED,
                // #296: last, once every step that puts keys into MDC is done: one pass
                MDC_KEY_NOT_IN_LOG_OUTPUT)) {
            STEPS.put(r, Step.REPORTS);
        }
    }

    public static Step stepOf(String rule) {
        Step s = STEPS.get(rule);
        if (s == null) {
            throw new IllegalStateException("rule " + rule + " has no pipeline step (RuleCatalog.STEPS)");
        }
        return s;
    }

    /** Every pack some rule belongs to: what {@code packs:} and {@code --pack} can select. */
    public static Set<String> packs() {
        Set<String> out = new TreeSet<>();
        PACKS.values().forEach(out::addAll);
        return out;
    }

    public static Set<String> packsOf(String rule) {
        return PACKS.getOrDefault(rule, Set.of("logging"));
    }

    private static final Map<String, String> SEVERITY = Map.ofEntries(
            Map.entry(SWALLOWED_EXCEPTION, "high"), Map.entry(PII_IN_LOG, "high"), Map.entry(ASYNC_CONTEXT_LOSS, "high"),
            Map.entry(REACTIVE_CONTEXT_LOSS, "high"),
            Map.entry(SETUP_SUPPORT_STARTER, "high"), Map.entry(SETUP_OTEL_STARTER, "high"),
            Map.entry(ENTRYPOINT_NOT_OBSERVED, "high"),
            Map.entry(LOST_THROWABLE, "medium"), Map.entry(MISSING_DOMAIN_MDC, "medium"),
            Map.entry(ENTRYPOINT_SILENT, "medium"), Map.entry(MANUAL_TRACE_MDC, "medium"), Map.entry(TRACE_KEY_HOLDS_APP_ID, "high"), Map.entry(MDC_KEY_NOT_IN_LOG_OUTPUT, "high"), Map.entry(MDC_VALUE_UNVALIDATED, "medium"),
            Map.entry(SETUP_LOGBACK_XML, "medium"), Map.entry(LOG_AND_RETHROW, "medium"),
            Map.entry(SETUP_STRUCTURED_LOGGING, "medium"), Map.entry(MDC_NOT_CLOSEABLE, "low"),
            Map.entry(STRING_CONCAT_LOG, "low"), Map.entry(LOG_FORMAT, "low"), Map.entry(GLOSSARY_VIOLATION, "low"),
            Map.entry(MESSAGE_PHRASING, "low"), Map.entry(MDC_KEY_ALIAS, "medium"), Map.entry(LOG_KEY_NESTING_CONFLICT, "medium"), Map.entry(LOG_ID_MISSING, "low"), Map.entry(LOG_KEY_STYLE, "low"), Map.entry(REPEATED_LOG_VALUE, "medium"),
            Map.entry(MDC_CLEAR, "high"), Map.entry(MDC_NOT_OWNER, "high"),
            Map.entry(JOB_OUTCOME_MISSING, "medium"), Map.entry(SKIP_UNLOGGED, "low"), Map.entry(STATE_CHANGE_UNLOGGED, "medium"),
            Map.entry(BATCH_SUMMARY_MISSING, "low"), Map.entry(DB_OUTCOME_UNLOGGED, "medium"),
            Map.entry(SETUP_SERVICE_IDENTITY, "medium"), Map.entry(LIFECYCLE_UNEVEN, "low"), Map.entry(ROW_BY_ROW_WRITE, "medium"), Map.entry(METRIC_OUTCOME_UNMEASURED, "low"), Map.entry(METRIC_CATALOG, "low"), Map.entry(MESSAGE_SUGGESTED, "low"), Map.entry(MDC_NESTED_KEY, "medium"), Map.entry(LOG_OBJECT_ARGUMENT, "high"),
            Map.entry(LOG_COLLECTION_ARGUMENT, "medium"), Map.entry(LOG_HELPER, "medium"), Map.entry(MESSAGE_VAGUE, "low"),
            Map.entry(BUSINESS_EVENT_TIMESTAMP, "low"),
            Map.entry(LOG_KEY_VALUE_IN_MDC, "low"),
            Map.entry(AREA_MDC_MISSING, "medium"), Map.entry(LOG_LEVEL, "medium"), Map.entry(EXCEPTION_LOGGED_TWICE, "medium"),
            Map.entry(HTTP_CLIENT_UNTRACED, "high"), Map.entry(TRACING_SAMPLING, "medium"),
            Map.entry(METRIC_TAG_KEY, "low"), Map.entry(METRIC_TAG_VALUE, "low"), Map.entry(METRIC_REGISTERED_PER_CALL, "low"),
            Map.entry(METRIC_GAUGE_WEAK_REF, "high"), Map.entry(BUSINESS_EVENT_UNMEASURED, "medium"),
            Map.entry(METRIC_TAG_KEYS_MISMATCH, "high"),
            Map.entry(HTTP_CLIENT_NO_TIMEOUT, "high"), Map.entry(KAFKA_NO_ERROR_HANDLER, "medium"),
            Map.entry(UNBOUNDED_EXECUTOR, "medium"), Map.entry(BLOCKING_WAIT_UNBOUNDED, "medium"),
            Map.entry(ERROR_DETAILS_EXPOSED, "high"), Map.entry(ERROR_RESPONSE_UNTRACED, "medium"), Map.entry(DB_NO_TIMEOUT, "high"), Map.entry(REMOTE_CALL_IN_TRANSACTION, "medium"), Map.entry(SCHEDULED_WITHOUT_LOCK, "medium"), Map.entry(RETRY_INACTIVE, "high"), Map.entry(SCHEDULER_SINGLE_THREAD, "medium"), Map.entry(SHUTDOWN_NOT_GRACEFUL, "medium"), Map.entry(HEALTH_PROBE_MISCONFIGURED, "medium"), Map.entry(READINESS_WITHOUT_DATABASE, "low"), Map.entry(CACHE_UNBOUNDED, "medium"), Map.entry(RABBIT_NO_ERROR_HANDLER, "medium"), Map.entry(RETRY_IN_TRANSACTION, "medium"), Map.entry(RETRY_SETTINGS_HARDCODED, "low"), Map.entry(RETRY_RECOMMENDED, "low"), Map.entry(NESTED_RETRY, "medium"), Map.entry(RETRY_BYPASSED, "high"), Map.entry(ASYNC_ERROR_LOST, "high"), Map.entry(CAUSE_DROPPED, "medium"), Map.entry(CATCH_ALL_DEFAULT, "medium"), Map.entry(AUDIT_FAILURES_UNRECORDED, "medium"), Map.entry(AUDIT_RECORD_INCOMPLETE, "medium"), Map.entry(AUDIT_LOG_MIXED, "low"), Map.entry(DATA_CHANGES_UNAUDITED, "low"), Map.entry(UNMAPPED_EXCEPTION, "medium"),
            Map.entry(CLIENT_ERROR_AS_SERVER_ERROR, "medium"), Map.entry(PROBLEM_DETAILS_DISABLED, "low"),
            Map.entry(UNEXPECTED_ERROR_UNLOGGED, "high"), Map.entry(ERROR_HANDLER_STATUS_OK, "medium"), Map.entry(TX_COMMITS_ON_CHECKED, "medium"),
            Map.entry(REQUEST_NOT_VALIDATED, "medium"),
            Map.entry(AUDIT_MISSING, "medium"), Map.entry(AUDIT_SECURITY_EVENTS, "medium"), Map.entry(SCHEDULED_TASK_UNTRACED, "medium"), Map.entry(KAFKA_OBSERVATION_DISABLED, "high"), Map.entry(RABBIT_OBSERVATION_DISABLED, "high"), Map.entry(JOB_LAUNCH_UNTRACED, "high"),
            Map.entry(OBSERVED_ANNOTATION_INACTIVE, "high"), Map.entry(SPAN_NOT_CLOSED, "medium"), Map.entry(TRACING_EXPORT_UNCONFIGURED, "medium"),
            Map.entry(AUDIT_LOGGER_UNROUTED, "medium"), Map.entry(AUDIT_BEFORE_COMMIT, "medium"), Map.entry(AUDIT_RECORD_SECRET, "high"),
            Map.entry(AUDIT_ACTOR_LOST_ASYNC, "high"),
            Map.entry(SPAN_NAME_DYNAMIC, "high"), Map.entry(TRACE_ID_NOT_LOGGED, "medium"), Map.entry(SSE_BROADCAST_CONTEXT, "low"),
            Map.entry(RUNTIME_TRACE_LOST, "high"), Map.entry(RUNTIME_MDC_LOST, "high"), Map.entry(RUNTIME_NULL_VALUE, "medium"),
            Map.entry(LOG_IN_LOOP, "low"), Map.entry(LOG_VOLUME, "medium"),
            Map.entry(METRIC_NAMING, "low"), Map.entry(METRIC_HIGH_CARDINALITY_TAG, "high"), Map.entry(METRIC_DIRECT_REGISTRY, "low"));

    public static Set<String> all() {
        return new TreeSet<>(SEVERITY.keySet());
    }

    public static int rank(String severity) {
        return switch (severity) {
            case "high" -> 3;
            case "medium" -> 2;
            default -> 1;
        };
    }

    /** The severity a rule's findings have unless the policy says otherwise. */
    public static String defaultSeverity(String rule) {
        return SEVERITY.getOrDefault(rule, "low");
    }
}

package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.orders.Edit;
import dev.logast.orders.Slot;
import dev.logast.orders.WorkOrder;
import dev.logast.parse.Hashing;

import java.util.*;

/** Mutable builder; the id is derived from rule + anchor so it survives rescans of unchanged code. */
public final class OrderBuilder {
    /** Rule → order id prefix (package-private for RuleLedgerTest, which reads applied ids in e2e snapshots). */
    /** The rule an order id's prefix stands for ({@code BET} → BUSINESS_EVENT_TIMESTAMP), or null. */
    public static String ruleOfPrefix(String prefix) {
        for (var e : PREFIX.entrySet()) {
            if (e.getValue().equals(prefix)) {
                return e.getKey();
            }
        }
        return null;
    }

    static final Map<String, String> PREFIX = Map.ofEntries(
            Map.entry(RuleCatalog.SWALLOWED_EXCEPTION, "SWA"), Map.entry(RuleCatalog.LOST_THROWABLE, "LTH"),
            Map.entry(RuleCatalog.LOG_AND_RETHROW, "LAR"), Map.entry(RuleCatalog.STRING_CONCAT_LOG, "CAT"),
            Map.entry(RuleCatalog.LOG_FORMAT, "FMT"), Map.entry(RuleCatalog.GLOSSARY_VIOLATION, "GLO"),
            Map.entry(RuleCatalog.PII_IN_LOG, "PII"), Map.entry(RuleCatalog.MDC_NOT_CLOSEABLE, "MDC"),
            Map.entry(RuleCatalog.MANUAL_TRACE_MDC, "TRC"), Map.entry(RuleCatalog.TRACE_KEY_HOLDS_APP_ID, "TKA"), Map.entry(RuleCatalog.MDC_KEY_NOT_IN_LOG_OUTPUT, "MKO"), Map.entry(RuleCatalog.MDC_VALUE_UNVALIDATED, "MVU"), Map.entry(RuleCatalog.MISSING_DOMAIN_MDC, "DOM"),
            Map.entry(RuleCatalog.ENTRYPOINT_NOT_OBSERVED, "OBS"), Map.entry(RuleCatalog.ENTRYPOINT_SILENT, "SIL"),
            Map.entry(RuleCatalog.ASYNC_CONTEXT_LOSS, "ASY"), Map.entry(RuleCatalog.SETUP_OTEL_STARTER, "OTL"),
            Map.entry(RuleCatalog.SETUP_SUPPORT_STARTER, "SUP"), Map.entry(RuleCatalog.SETUP_LOGBACK_XML, "LBK"),
            Map.entry(RuleCatalog.SETUP_STRUCTURED_LOGGING, "SLG"), Map.entry(RuleCatalog.MESSAGE_PHRASING, "PHR"),
            Map.entry(RuleCatalog.MDC_KEY_ALIAS, "MKA"), Map.entry(RuleCatalog.LOG_KEY_NESTING_CONFLICT, "LKN"), Map.entry(RuleCatalog.LOG_ID_MISSING, "LIM"), Map.entry(RuleCatalog.LOG_KEY_STYLE, "LKS"), Map.entry(RuleCatalog.REPEATED_LOG_VALUE, "RLV"),
            Map.entry(RuleCatalog.JOB_OUTCOME_MISSING, "OUT"), Map.entry(RuleCatalog.SKIP_UNLOGGED, "SKP"),
            Map.entry(RuleCatalog.STATE_CHANGE_UNLOGGED, "STC"), Map.entry(RuleCatalog.BATCH_SUMMARY_MISSING, "BSM"),
            Map.entry(RuleCatalog.DB_OUTCOME_UNLOGGED, "DBO"), Map.entry(RuleCatalog.SETUP_SERVICE_IDENTITY, "SID"), Map.entry(RuleCatalog.LIFECYCLE_UNEVEN, "LCU"), Map.entry(RuleCatalog.ROW_BY_ROW_WRITE, "RBR"),
            Map.entry(RuleCatalog.METRIC_OUTCOME_UNMEASURED, "OUM"), Map.entry(RuleCatalog.MESSAGE_SUGGESTED, "SUG"),
            Map.entry(RuleCatalog.MDC_CLEAR, "MCL"), Map.entry(RuleCatalog.MDC_NOT_OWNER, "MNO"), Map.entry(RuleCatalog.MDC_NESTED_KEY, "MNK"), Map.entry(RuleCatalog.LOG_OBJECT_ARGUMENT, "LOA"),
            Map.entry(RuleCatalog.LOG_COLLECTION_ARGUMENT, "LCA"), Map.entry(RuleCatalog.LOG_HELPER, "LHL"), Map.entry(RuleCatalog.MESSAGE_VAGUE, "MVG"),
            Map.entry(RuleCatalog.BUSINESS_EVENT_TIMESTAMP, "BET"),
            Map.entry(RuleCatalog.LOG_KEY_VALUE_IN_MDC, "KVM"),
            Map.entry(RuleCatalog.AREA_MDC_MISSING, "AMM"), Map.entry(RuleCatalog.LOG_LEVEL, "LVL"),
            Map.entry(RuleCatalog.EXCEPTION_LOGGED_TWICE, "ELT"), Map.entry(RuleCatalog.HTTP_CLIENT_UNTRACED, "HTC"),
            Map.entry(RuleCatalog.TRACING_SAMPLING, "SMP"), Map.entry(RuleCatalog.METRIC_TAG_KEY, "MTK"), Map.entry(RuleCatalog.METRIC_TAG_VALUE, "MTV"),
            Map.entry(RuleCatalog.METRIC_REGISTERED_PER_CALL, "MRC"), Map.entry(RuleCatalog.METRIC_GAUGE_WEAK_REF, "MGW"),
            Map.entry(RuleCatalog.BUSINESS_EVENT_UNMEASURED, "BEU"), Map.entry(RuleCatalog.METRIC_TAG_KEYS_MISMATCH, "MTM"), Map.entry(RuleCatalog.METRIC_CATALOG, "MCA"),
            Map.entry(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, "HTO"), Map.entry(RuleCatalog.KAFKA_NO_ERROR_HANDLER, "KEH"),
            Map.entry(RuleCatalog.UNBOUNDED_EXECUTOR, "UEX"), Map.entry(RuleCatalog.BLOCKING_WAIT_UNBOUNDED, "BWU"),
            Map.entry(RuleCatalog.ERROR_DETAILS_EXPOSED, "EDE"), Map.entry(RuleCatalog.ERROR_RESPONSE_UNTRACED, "ERT"), Map.entry(RuleCatalog.DB_NO_TIMEOUT, "DBT"), Map.entry(RuleCatalog.REMOTE_CALL_IN_TRANSACTION, "RCT"), Map.entry(RuleCatalog.SCHEDULED_WITHOUT_LOCK, "SWL"), Map.entry(RuleCatalog.RETRY_INACTIVE, "RTI"), Map.entry(RuleCatalog.SCHEDULER_SINGLE_THREAD, "SST"), Map.entry(RuleCatalog.SHUTDOWN_NOT_GRACEFUL, "SNG"), Map.entry(RuleCatalog.HEALTH_PROBE_MISCONFIGURED, "HPM"), Map.entry(RuleCatalog.READINESS_WITHOUT_DATABASE, "RWD"), Map.entry(RuleCatalog.CACHE_UNBOUNDED, "CUB"), Map.entry(RuleCatalog.RABBIT_NO_ERROR_HANDLER, "REH"), Map.entry(RuleCatalog.RETRY_IN_TRANSACTION, "RIT"), Map.entry(RuleCatalog.RETRY_SETTINGS_HARDCODED, "RSH"), Map.entry(RuleCatalog.RETRY_RECOMMENDED, "RRC"), Map.entry(RuleCatalog.NESTED_RETRY, "NRT"), Map.entry(RuleCatalog.RETRY_BYPASSED, "RBP"), Map.entry(RuleCatalog.ASYNC_ERROR_LOST, "AEL"), Map.entry(RuleCatalog.CAUSE_DROPPED, "CDR"), Map.entry(RuleCatalog.CATCH_ALL_DEFAULT, "CAD"), Map.entry(RuleCatalog.AUDIT_FAILURES_UNRECORDED, "AFU"), Map.entry(RuleCatalog.AUDIT_RECORD_INCOMPLETE, "ARI"), Map.entry(RuleCatalog.AUDIT_LOG_MIXED, "ALM"), Map.entry(RuleCatalog.DATA_CHANGES_UNAUDITED, "DCU"), Map.entry(RuleCatalog.UNMAPPED_EXCEPTION, "UMX"),
            Map.entry(RuleCatalog.CLIENT_ERROR_AS_SERVER_ERROR, "CES"), Map.entry(RuleCatalog.PROBLEM_DETAILS_DISABLED, "PDD"),
            Map.entry(RuleCatalog.UNEXPECTED_ERROR_UNLOGGED, "UEU"), Map.entry(RuleCatalog.ERROR_HANDLER_STATUS_OK, "EHO"), Map.entry(RuleCatalog.TX_COMMITS_ON_CHECKED, "TCC"),
            Map.entry(RuleCatalog.REQUEST_NOT_VALIDATED, "RQV"),
            Map.entry(RuleCatalog.AUDIT_MISSING, "AUM"), Map.entry(RuleCatalog.AUDIT_SECURITY_EVENTS, "AUS"),
            Map.entry(RuleCatalog.AUDIT_LOGGER_UNROUTED, "ALU"), Map.entry(RuleCatalog.AUDIT_BEFORE_COMMIT, "ABC"), Map.entry(RuleCatalog.AUDIT_RECORD_SECRET, "ARS"),
            Map.entry(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC, "AAL"), Map.entry(RuleCatalog.SCHEDULED_TASK_UNTRACED, "STU"),
            Map.entry(RuleCatalog.KAFKA_OBSERVATION_DISABLED, "KFK"), Map.entry(RuleCatalog.RABBIT_OBSERVATION_DISABLED, "RBT"), Map.entry(RuleCatalog.JOB_LAUNCH_UNTRACED, "JOB"),
            Map.entry(RuleCatalog.OBSERVED_ANNOTATION_INACTIVE, "OBA"), Map.entry(RuleCatalog.SPAN_NOT_CLOSED, "SNC"), Map.entry(RuleCatalog.TRACING_EXPORT_UNCONFIGURED, "TEX"),
            Map.entry(RuleCatalog.SPAN_NAME_DYNAMIC, "SND"), Map.entry(RuleCatalog.TRACE_ID_NOT_LOGGED, "TNL"),
            Map.entry(RuleCatalog.SSE_BROADCAST_CONTEXT, "SBC"),
            Map.entry(RuleCatalog.REACTIVE_CONTEXT_LOSS, "RCL"),
            Map.entry(RuleCatalog.RUNTIME_TRACE_LOST, "RTL"), Map.entry(RuleCatalog.RUNTIME_MDC_LOST, "RML"), Map.entry(RuleCatalog.RUNTIME_NULL_VALUE, "RNV"),
            Map.entry(RuleCatalog.LOG_IN_LOOP, "LIL"), Map.entry(RuleCatalog.LOG_VOLUME, "VOL"),
            Map.entry(RuleCatalog.METRIC_NAMING, "MTN"), Map.entry(RuleCatalog.METRIC_HIGH_CARDINALITY_TAG, "MTC"),
            Map.entry(RuleCatalog.METRIC_DIRECT_REGISTRY, "MTD"));

    final String rule;
    String anchor;
    /** Set by {@link RuleContext#orderNth}: the anchor is this group plus the order's place in it, assigned at build time. */
    String ordinalGroup;
    int ordinalLine;
    final List<String> fixes = new ArrayList<>();
    String severity;
    String title;
    String file;
    int line;
    final List<WorkOrder.Location> locations = new ArrayList<>();
    String method;
    List<String> paths = List.of();
    String suggestion;
    final List<Edit> edits = new ArrayList<>();

    /** Drops the edits again (a default that could not be written: the order stays a decision to make). */
    void clearEdits() {
        edits.clear();
    }
    final Map<String, Slot> slots = new LinkedHashMap<>();
    WorkOrder.Context context = WorkOrder.Context.EMPTY;
    final Set<String> dependsOn = new LinkedHashSet<>();

    OrderBuilder(String rule, String anchor, String severity) {
        this.rule = rule;
        this.anchor = anchor;
        this.severity = severity;
        this.fixes.add(rule);
    }

    public String id() {
        return PREFIX.getOrDefault(rule, "ORD") + "-" + Hashing.shortId(rule + "|" + anchor);
    }

    public OrderBuilder fix(String rule) {
        if (!fixes.contains(rule)) {
            fixes.add(rule);
        }
        return this;
    }

    public OrderBuilder at(String file, int line) {
        this.file = file;
        this.line = line;
        return this;
    }

    public OrderBuilder title(String title) {
        this.title = title;
        return this;
    }

    public OrderBuilder suggestion(String s) {
        this.suggestion = s;
        return this;
    }

    public OrderBuilder edit(Edit e) {
        if (e != null && !edits.contains(e)) {
            edits.add(e);
        }
        return this;
    }

    public OrderBuilder edits(Collection<Edit> es) {
        es.forEach(this::edit);
        return this;
    }

    public OrderBuilder slot(String name, Slot slot) {
        slots.put(name, slot);
        return this;
    }

    public OrderBuilder location(String file, int line, String rule) {
        locations.add(new WorkOrder.Location(file, line, rule));
        fix(rule);
        return this;
    }

    public OrderBuilder dependsOn(String id) {
        if (id != null) {
            dependsOn.add(id);
        }
        return this;
    }

    public OrderBuilder context(WorkOrder.Context c) {
        this.context = c;
        return this;
    }

    public OrderBuilder severity(String s) {
        this.severity = s;
        return this;
    }

    private final Map<String, Object> data = new LinkedHashMap<>();

    /** Replaces text in every edit added so far (turns a slot template into generated text). */
    OrderBuilder rewriteEdits(String from, String to) {
        edits.replaceAll(e -> e.text().contains(from) ? new Edit(e.file(), e.kind(), e.start(), e.end(), e.text().replace(from, to)) : e);
        return this;
    }

    String basis;
    String doneWhen;
    /** The code construct the finding is about (a catch, a call), as file@offset: orders on one subject are related. */
    String subject;

    /** The evidence the rule decided on, where the title does not show it: one short line. */
    public OrderBuilder basis(String s) {
        this.basis = s;
        return this;
    }

    /** The observable condition after which the next scan no longer reports it: one short line. */
    public OrderBuilder doneWhen(String s) {
        this.doneWhen = s;
        return this;
    }

    /** The finding is about this tree in this file: other orders about the same tree are listed as related. */
    public OrderBuilder about(String file, org.openrewrite.Tree tree) {
        int start = dev.logast.parse.Pos.start(tree);
        this.subject = start < 0 ? null : file + "@" + start;
        return this;
    }

    public OrderBuilder data(String key, Object value) {
        if (value != null) {
            data.put(key, value);
        }
        return this;
    }

    WorkOrder build() {
        return new WorkOrder(id(), rule, List.copyOf(fixes), severity, title, file, line, List.copyOf(locations),
                method, paths, suggestion, List.copyOf(edits), Map.copyOf(slots), context, List.copyOf(dependsOn),
                java.util.Collections.unmodifiableMap(new LinkedHashMap<>(data)), basis, doneWhen, List.of());
    }
}

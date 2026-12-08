package dev.logast.rules;
import dev.logast.catalog.RuleCatalog;


/**
 * {@code audit} pack: actions that must leave an audit record, not just a log line.
 * <ul>
 *   <li>AUDIT_MISSING: an entrypoint matching {@code audit.actions} (deletes, admin endpoints, exports, grants,
 *       refunds, ...) from which no audit emitter is reachable;</li>
 *   <li>AUDIT_FAILURES_UNRECORDED: the audit call only runs after the work succeeded;</li>
 *   <li>AUDIT_RECORD_INCOMPLETE: the record does not say who did it, or to which record; an audit method's records
 *       cannot say the outcome or the request (correlation id);</li>
 *   <li>AUDIT_LOGGER_UNROUTED: records on the audit logger that the logging configuration mixes in or drops;</li>
 *   <li>AUDIT_BEFORE_COMMIT: a record that leaves before the transaction commits;</li>
 *   <li>AUDIT_RECORD_SECRET: a password, token, PIN, card number or IBAN in a record;</li>
 *   <li>AUDIT_ACTOR_LOST_ASYNC: the actor read from the security context on another thread;</li>
 *   <li>AUDIT_LOG_MIXED: an audit class logs through its class logger;</li>
 *   <li>DATA_CHANGES_UNAUDITED: entities changed with nothing filling {@code @LastModifiedBy}, including bulk
 *       statements that bypass Spring Data auditing;</li>
 *   <li>AUDIT_SECURITY_EVENTS: Spring Security is used but nothing records authentication failures, successes or
 *       denied access durably (an in-memory repository, a listener without an AuthorizationEventPublisher).</li>
 * </ul>
 * An emitter is a call listed in {@code audit.emitters} ({@code com.x.AuditService} or {@code com.x.ActivityLogger#log});
 * with none listed, a call that passes something to a type whose own name says *Audit* (not a builder's step), or
 * passes a value whose own type is named *Audit* (an AuditAction enum value), or publishes an event whose type
 * hierarchy is. An entity extending {@code AbstractAuditable} handed to {@code repository.save} is no audit record (#50).
 */
final class AuditRules {
    private final RuleContext ctx;

    AuditRules(RuleContext ctx) {
        this.ctx = ctx;
    }

    /** #398: each part of the pack is a class of its own; they run in this order (the findings' order) and share one state. */
    void run() {
        AuditSupport.State state = new AuditSupport.State(ctx);
        AuditRecordRules records = new AuditRecordRules(state);
        AuditLoggerRules loggers = new AuditLoggerRules(state);
        if (ctx.enabled(RuleCatalog.AUDIT_MISSING) || ctx.enabled(RuleCatalog.AUDIT_FAILURES_UNRECORDED)) {
            new AuditActionRules(state).missing();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_SECURITY_EVENTS)) {
            new AuditSecurityRules(state).securityEvents();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_RECORD_INCOMPLETE)) {
            records.incompleteRecords();
            records.recordFields();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_LOG_MIXED) || ctx.enabled(RuleCatalog.AUDIT_LOGGER_UNROUTED)) {
            loggers.auditLoggers();   // collects the audit logger's lines for unroutedLogger
        }
        if (ctx.enabled(RuleCatalog.AUDIT_LOGGER_UNROUTED)) {
            loggers.unroutedLogger();
        }
        if (ctx.enabled(RuleCatalog.DATA_CHANGES_UNAUDITED)) {
            new AuditDataChangeRules(state).dataChanges();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_BEFORE_COMMIT)) {
            new AuditCommitRules(state).beforeCommit();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_RECORD_SECRET)) {
            records.secrets();
        }
        if (ctx.enabled(RuleCatalog.AUDIT_ACTOR_LOST_ASYNC)) {
            new AuditAsyncRules(state).actorLostAsync();
        }
    }
}

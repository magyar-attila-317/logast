package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class AuditLoggerRules extends AuditSupport {
    AuditLoggerRules(AuditSupport.State state) {
        super(state);
    }


    // ---- audit lines apart from the application log --------------------------------------------

    /**
     * AUDIT_LOG_MIXED (AUTO): an audit class (named *Audit*, or an emitter in audit.emitters) logs through a logger
     * named after the class, so its lines mix with the application log. Renamed to the policy's audit logger
     * ({@code LoggerFactory.getLogger("audit")}, Lombok {@code @Slf4j(topic = "audit")}), the log pipeline can route them
     * apart: their own index, their own retention.
     */
    void auditLoggers() {
        String name = cfg.logger();
        boolean emit = ctx.enabled(RuleCatalog.AUDIT_LOG_MIXED);
        Set<String> recordMethods = recordMethods();
        for (ClassInfo c : ctx.methodsOwners()) {
            Set<String> fields = auditLoggerFields(c);
            for (MethodInfo m : ctx.a.index.methodsOf(c.fqn())) {
                for (dev.logast.model.LogCall lc : m.facts().logs) {
                    if (onAuditLogger(lc.call(), fields)) {
                        auditLoggerLines.add(new AuditLine(m, lc.level()));
                    }
                }
            }
            if (!auditClass(c)) {
                continue;
            }
            // only a class that records audit events (its methods are called as audit calls), and only its records (#45)
            List<MethodInfo> records = ctx.a.index.methodsOf(c.fqn()).stream().filter(m -> recordMethods.contains(m.key())).toList();
            if (records.isEmpty()) {
                continue;   // AuditController, AuditConfig, an AuditCleanupJob: named like audit, records nothing
            }
            List<String> diagnostics = new ArrayList<>();
            int recordLines = 0;
            int apartRecords = 0;
            boolean diagnosticsOnAudit = false;
            Set<String> auditFields = auditLoggerFields(c);
            for (MethodInfo m : ctx.a.index.methodsOf(c.fqn())) {
                for (dev.logast.model.LogCall lc : m.facts().logs) {
                    boolean onAudit = onAuditLogger(lc.call(), auditFields);
                    if (!records.contains(m) || lc.level().compareTo(dev.logast.model.Level.WARN) >= 0) {
                        diagnostics.add(m.name() + " (" + lc.level().name() + ")");
                        diagnosticsOnAudit |= onAudit;
                    } else if (onAudit) {
                        apartRecords++;
                    } else {
                        recordLines++;
                    }
                }
            }
            if (recordLines == 0 && apartRecords == 0) {
                continue;   // its records are not log lines (written to a store): the class logger carries diagnostics only
            }
            if (recordLines == 0 && !diagnosticsOnAudit) {
                continue;   // records on the audit logger, diagnostics on the class logger: already apart (#84)
            }
            if (!diagnostics.isEmpty()) {
                if (emit && !ctx.ignored(c.file(), Pos.line(c.decl()), RuleCatalog.AUDIT_LOG_MIXED)) {
                    ctx.orderNth(RuleCatalog.AUDIT_LOG_MIXED, c.fqn(), c.file().relPath(), Pos.line(c.decl()), "audit-logger-split")
                            .title(c.simpleName() + " writes audit records and diagnostics through one logger: routed apart, the "
                                    + "diagnostics would leave the application log; mixed, the records do")
                            .suggestion("Give the records their own logger (private static final Logger AUDIT = "
                                    + "LoggerFactory.getLogger(\"" + name + "\")) and keep the class logger for the diagnostics: "
                                    + String.join(", ", diagnostics.stream().distinct().limit(5).toList()) + ".")
                            .doneWhen("its records are written through a logger named \"" + name + "\" and its "
                                    + "diagnostics through the class logger");
                }
                continue;
            }
            // the AUTO rename below moves these records onto the audit logger
            for (MethodInfo m : records) {
                m.facts().logs.stream().filter(lc -> lc.level().compareTo(dev.logast.model.Level.WARN) < 0)
                        .forEach(lc -> auditLoggerLines.add(new AuditLine(m, lc.level())));
            }
            if (!emit) {
                continue;
            }
            dev.logast.parse.SourceFileInfo f = c.file();
            for (Statement s : c.decl().getBody().getStatements()) {
                if (s instanceof J.VariableDeclarations vd && TypeUtils.isAssignableTo("org.slf4j.Logger", vd.getType())) {
                    for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                        if (v.getInitializer() instanceof J.MethodInvocation init && init.getSimpleName().equals("getLogger")
                                && !init.getArguments().isEmpty() && !(init.getArguments().getFirst() instanceof J.Literal)) {
                            Expression arg = init.getArguments().getFirst();
                            order(c, Pos.line(vd)).edit(dev.logast.orders.Edit.replace(f.relPath(), Pos.start(arg), Pos.end(arg),
                                    Text.javaString(name)));
                        }
                    }
                }
            }
            for (J.Annotation a : c.decl().getLeadingAnnotations()) {
                if (a.getSimpleName().equals("Slf4j") && (a.getArguments() == null || a.getArguments().isEmpty()
                        || a.getArguments().getFirst() instanceof J.Empty)) {
                    order(c, Pos.line(a)).edit(dev.logast.orders.Edit.replace(f.relPath(), Pos.start(a), Pos.end(a),
                            "@Slf4j(topic = " + Text.javaString(name) + ")"));
                }
            }
        }
    }

    /** Methods (keys) that some call in the code uses as an audit call. */
    private Set<String> recordMethods() {
        Set<String> out = new HashSet<>();
        for (MethodInfo m : ctx.a.index.methods()) {
            if (m.decl().getBody() == null) {
                continue;
            }
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    if (mi.getMethodType() != null && emitter(mi)) {
                        ctx.a.index.resolve(mi.getMethodType()).forEach(t -> out.add(t.key()));
                    }
                    return super.visitMethodInvocation(mi, p);
                }
            }.visit(m.decl().getBody(), 0);
        }
        return out;
    }

    /** A class named *Audit* (with no audit.emitters configured), or the class of a configured emitter. */
    private boolean auditClass(ClassInfo c) {
        if (!cfg.emitters().isEmpty()) {
            return cfg.emitters().stream().anyMatch(e -> (e.contains("#") ? e.substring(0, e.indexOf('#')) : e).equals(c.fqn()));
        }
        return c.simpleName().contains("Audit") && !c.simpleName().contains("Logger");
    }

    // ---- the audit logger routed somewhere (#92 item 6) -----------------------------------------

    /** A record written through the audit logger (or moved onto it by AUDIT_LOG_MIXED), with its level. */
    private record AuditLine(MethodInfo m, dev.logast.model.Level level) {
    }

    private final List<AuditLine> auditLoggerLines = new ArrayList<>();

    /**
     * AUDIT_LOGGER_UNROUTED (report): records go to the audit logger (or AUDIT_LOG_MIXED moves them there), but the
     * logging configuration does nothing with it. With a {@code logback(-spring).xml} the service owns its appenders:
     * without a {@code <logger name="audit">} the records reach the root appenders, mixed with the application log;
     * with one that has {@code additivity="false"} and no appender-ref, or {@code level="OFF"}, they are dropped
     * (logback manual, Architecture: appender additivity). {@code logging.level.audit} above the records' level drops
     * them too (Boot reference, Logging, Log Levels). Without a logback file, Boot's structured logging writes the logger
     * name as a field of every line, which the pipeline can route on: nothing to report.
     */
    void unroutedLogger() {
        if (auditLoggerLines.isEmpty()) {
            return;
        }
        String name = cfg.logger();
        dev.logast.model.Level lowest = auditLoggerLines.stream().map(AuditLine::level).min(Comparator.naturalOrder()).orElseThrow();
        String where = auditLoggerLines.getFirst().m().label();
        java.nio.file.Path resources = dev.logast.SpringProperties.appResources(ctx.a.project.root());
        String level = ctx.a.springProperties.get("logging.level." + name);
        if (level != null && dropped(level, lowest)) {
            String file = ServiceYaml.path(ctx);
            int line = 1;
            for (String f : resources == null ? List.<String>of() : dev.logast.SpringProperties.FILES) {
                java.nio.file.Path p = resources.resolve(f);
                int at = !java.nio.file.Files.exists(p) ? 0 : lineOf(p, f.endsWith(".properties") ? "logging.level." + name : name + ":");
                if (at > 0) {
                    file = ctx.a.project.root().relativize(p).toString().replace('\\', '/');
                    line = at;   // the last file wins, as Spring Boot reads them
                }
            }
            ctx.order(RuleCatalog.AUDIT_LOGGER_UNROUTED, "audit-logger-level").at(file, line)
                    .title("logging.level." + name + " is " + level + ", but audit records are written at "
                            + lowest.name() + " (" + where + "): they are dropped")
                    .suggestion("Remove logging.level." + name + " or set it to " + lowest.name() + " or lower: every audit "
                            + "record must reach the log.")
                    .doneWhen("logging.level." + name + " is unset, or lets " + lowest.name() + " through");
        }
        if (resources == null) {
            return;
        }
        for (String file : List.of("logback-spring.xml", "logback.xml")) {
            java.nio.file.Path xml = resources.resolve(file);
            if (!java.nio.file.Files.exists(xml)) {
                continue;
            }
            String rel = ctx.a.project.root().relativize(xml).toString().replace('\\', '/');
            org.w3c.dom.Element logger = auditLoggerElement(xml, name);
            if (logger == null) {
                ctx.order(RuleCatalog.AUDIT_LOGGER_UNROUTED, rel).at(rel, 1)
                        .title(file + " has no <logger name=\"" + name + "\">: the audit records (" + where + ") go to the root "
                                + "appenders, mixed with the application log")
                        .suggestion("Route the audit logger apart: <logger name=\"" + name + "\" level=\"INFO\" additivity=\"false\">"
                                + " with an appender-ref to an appender of its own (its own file or index, longer retention).")
                        .doneWhen(file + " declares <logger name=\"" + name + "\">");
                continue;
            }
            boolean noAppender = logger.getElementsByTagName("appender-ref").getLength() == 0;
            String loggerLevel = logger.getAttribute("level");
            boolean off = "OFF".equalsIgnoreCase(loggerLevel) || !loggerLevel.isEmpty() && dropped(loggerLevel, lowest);
            if (off || noAppender && "false".equals(logger.getAttribute("additivity"))) {
                ctx.order(RuleCatalog.AUDIT_LOGGER_UNROUTED, rel + "|dropped").at(rel, Math.max(1, lineOf(xml, "name=\"" + name + "\"")))
                        .title(file + " drops the audit records (" + where + "): the logger \"" + name + "\" "
                                + (off ? "has level " + loggerLevel : "has additivity=\"false\" and no appender-ref"))
                        .suggestion("Give the logger \"" + name + "\" an appender-ref to an appender of its own"
                                + (off ? " and a level that lets " + lowest.name() + " through" : "") + ".")
                        .doneWhen("the logger \"" + name + "\" has an appender-ref" + (off ? " and a level up to " + lowest.name() : "")
                                + ", or additivity left on");
            }
        }
    }

    private static boolean dropped(String level, dev.logast.model.Level records) {
        String l = level.strip().toUpperCase(Locale.ROOT);
        if (l.equals("OFF")) {
            return true;
        }
        try {
            return dev.logast.model.Level.valueOf(l).compareTo(records) > 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The {@code <logger>} element for the audit logger or one of its parents (anywhere, e.g. in a springProfile). */
    private static org.w3c.dom.Element auditLoggerElement(java.nio.file.Path xml, String name) {
        try {
            javax.xml.parsers.DocumentBuilderFactory f = javax.xml.parsers.DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            org.w3c.dom.NodeList loggers = f.newDocumentBuilder().parse(xml.toFile()).getElementsByTagName("logger");
            for (int i = 0; i < loggers.getLength(); i++) {
                org.w3c.dom.Element e = (org.w3c.dom.Element) loggers.item(i);
                String n = e.getAttribute("name");
                if (n.equals(name) || name.startsWith(n + ".")) {
                    return e;
                }
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static int lineOf(java.nio.file.Path file, String text) {
        try {
            List<String> lines = java.nio.file.Files.readAllLines(file);
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).contains(text)) {
                    return i + 1;
                }
            }
        } catch (java.io.IOException | java.io.UncheckedIOException e) {
            // unreadable: not found
        }
        return 0;
    }
}

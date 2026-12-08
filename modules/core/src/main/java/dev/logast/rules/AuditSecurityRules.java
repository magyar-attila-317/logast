package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.regex.Pattern;

final class AuditSecurityRules extends AuditSupport {
    AuditSecurityRules(AuditSupport.State state) {
        super(state);
    }

    private static final Set<String> SECURITY_EVENTS = Set.of(
            "org.springframework.security.authentication.event.AbstractAuthenticationEvent",
            "org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent",
            "org.springframework.security.authentication.event.AuthenticationSuccessEvent",
            "org.springframework.security.authorization.event.AuthorizationDeniedEvent",
            "org.springframework.security.authorization.event.AuthorizationEvent");

    // ---- security events ------------------------------------------------------------------------

    private static final String AUDIT_EVENT_REPOSITORY = "org.springframework.boot.actuate.audit.AuditEventRepository";
    private static final String IN_MEMORY_REPOSITORY = "org.springframework.boot.actuate.audit.InMemoryAuditEventRepository";
    private static final String AUTHORIZATION_EVENT_PUBLISHER = "org.springframework.security.authorization.AuthorizationEventPublisher";
    /** Profiles of a development or test environment: an in-memory repository there is what Boot recommends it for. */
    private static final Pattern DEV_PROFILE = Pattern.compile("(?i)(dev|development|local|test|it|e2e|demo)([-_.]\\w*)?");

    /**
     * AUDIT_SECURITY_EVENTS (report): Spring Security is on the classpath, but nothing records logins and denied access
     * durably. Recorded means: the service listens to Spring Security's events itself (or has an audit type about
     * logins), or Spring Boot's auditing is enabled with an {@code AuditEventRepository} bean. Boot's
     * {@code InMemoryAuditEventRepository} does not count: Boot recommends it "only for development environments"
     * (reference, Actuator, Auditing); it keeps a bounded number of events in memory and loses them on restart, so it
     * is reported where it is declared, unless only a dev/test {@code @Profile} declares it (#92). A listener for
     * authorization events with no {@code AuthorizationEventPublisher} bean hears nothing: "To listen for these events,
     * you must first publish an AuthorizationEventPublisher" (Spring Security reference, Authorization Events).
     */
    void securityEvents() {
        if (!ctx.a.project.probe().hasClass("org.springframework.security.authentication.event.AbstractAuthenticationEvent")) {
            return;
        }
        if (ownLoginRecords()) {
            return;
        }
        List<Object[]> inMemory = new ArrayList<>();   // [file, line, what]
        for (ClassInfo c : ctx.a.index.classes()) {
            if (TypeUtils.isAssignableTo(IN_MEMORY_REPOSITORY, c.type())) {
                if (!devProfile(c.decl().getLeadingAnnotations())) {
                    inMemory.add(new Object[]{c.file(), Pos.line(c.decl()), c.simpleName() + " extends InMemoryAuditEventRepository"});
                }
            } else if (TypeUtils.isAssignableTo(AUDIT_EVENT_REPOSITORY, c.type())
                    || TypeUtils.isAssignableTo("org.springframework.boot.actuate.security.AbstractAuthenticationAuditListener", c.type())) {
                return;   // its own repository: durable as far as logast can tell
            }
        }
        for (MethodInfo m : ctx.a.index.methods()) {
            if (m.type() == null || !TypeUtils.isAssignableTo(AUDIT_EVENT_REPOSITORY, m.type().getReturnType())
                    || !m.hasAnnotation("org.springframework.context.annotation.Bean")) {
                continue;
            }
            boolean memory = TypeUtils.isAssignableTo(IN_MEMORY_REPOSITORY, m.type().getReturnType())
                    || m.decl().getBody() != null && m.decl().getBody().printTrimmed().contains("new InMemoryAuditEventRepository");
            if (!memory) {
                return;   // a bean of another repository
            }
            if (!devProfile(m.decl().getLeadingAnnotations()) && !devProfile(m.owner().decl().getLeadingAnnotations())) {
                inMemory.add(new Object[]{m.file(), m.line(), "@Bean " + m.label()});
            }
        }
        if (!inMemory.isEmpty()) {
            Object[] first = inMemory.getFirst();
            dev.logast.parse.SourceFileInfo f = (dev.logast.parse.SourceFileInfo) first[0];
            int line = (Integer) first[1];
            if (!ctx.ignored(f, line, RuleCatalog.AUDIT_SECURITY_EVENTS)) {
                ctx.order(RuleCatalog.AUDIT_SECURITY_EVENTS, "security-events-in-memory").at(f.relPath(), line)
                        .title("Logins and denied access are recorded in an InMemoryAuditEventRepository (" + first[2] + "): a "
                                + "bounded number of events in memory, lost on every restart; Spring Boot recommends it only for "
                                + "development")
                        .suggestion("Provide an AuditEventRepository that writes to durable storage (the audit store, the "
                                + "audit logger), or declare the in-memory one only under a dev/test @Profile.")
                        .doneWhen("the AuditEventRepository bean outside dev/test profiles is not an InMemoryAuditEventRepository");
            }
            return;
        }
        ClassInfo config = ctx.a.index.classes().stream()
                .filter(c -> c.file().text().contains("SecurityFilterChain")).findFirst().orElse(null);
        String file = config != null ? config.file().relPath() : ServiceYaml.path(ctx);
        int line = config != null ? dev.logast.parse.Pos.line(config.decl()) : 1;
        ctx.order(RuleCatalog.AUDIT_SECURITY_EVENTS, "security-events").at(file, line)
                .title("Spring Security is used but nothing records failed logins, successful logins or denied access: "
                        + "brute force and privilege probing leave no audit trail")
                .suggestion("Listen to AbstractAuthenticationFailureEvent, AuthenticationSuccessEvent and AuthorizationDeniedEvent "
                        + "(@EventListener) and record them through the audit emitter, or provide an AuditEventRepository bean "
                        + "(Spring Boot then records them itself). Authorization events also need an AuthorizationEventPublisher bean.")
                .doneWhen("a listener takes Spring Security's authentication or authorization events, or an AuditEventRepository "
                        + "bean other than the in-memory one exists");
    }

    /**
     * The service records logins itself: an audit-typed event or record about logins, or a listener of Spring Security's
     * authentication events. A listener of authorization events without an AuthorizationEventPublisher bean is reported
     * (it does not cover logins, so the repository check still runs).
     */
    private boolean ownLoginRecords() {
        for (ClassInfo c : ctx.a.index.classes()) {
            if (c.simpleName().matches("(?i).*(login|logon|signin|authenticat|accessdenied).*") && auditType(c.type(), new HashSet<>())) {
                return true;
            }
        }
        MethodInfo authorizationListener = null;
        boolean logins = false;
        for (MethodInfo m : ctx.a.index.methods()) {
            boolean listener = m.hasAnnotation("org.springframework.context.event.EventListener")
                    || m.name().equals("onApplicationEvent");
            if (!listener) {
                continue;
            }
            Set<String> heard = new HashSet<>();
            for (Statement p : m.decl().getParameters()) {
                if (p instanceof J.VariableDeclarations vd) {
                    SECURITY_EVENTS.stream().filter(e -> TypeUtils.isAssignableTo(e, vd.getType())).forEach(heard::add);
                }
            }
            String ann = m.decl().getLeadingAnnotations().toString();
            SECURITY_EVENTS.stream().filter(e -> Pattern.compile("\\b" + e.substring(e.lastIndexOf('.') + 1) + "\\b").matcher(ann).find())
                    .forEach(heard::add);
            if (heard.isEmpty()) {
                continue;
            }
            logins |= heard.stream().anyMatch(e -> e.contains(".authentication."));
            if (authorizationListener == null && heard.stream().anyMatch(e -> e.contains(".authorization."))) {
                authorizationListener = m;
            }
        }
        if (authorizationListener != null && !authorizationPublisher()) {
            MethodInfo m = authorizationListener;
            if (!ctx.ignored(m.file(), m.line(), RuleCatalog.AUDIT_SECURITY_EVENTS)) {
                ctx.order(RuleCatalog.AUDIT_SECURITY_EVENTS, m, m.line(), "security-events-authorization")
                        .title(m.label() + " listens for authorization events, but no AuthorizationEventPublisher bean publishes "
                                + "them: denied access is never recorded")
                        .suggestion("Declare an AuthorizationEventPublisher bean (new SpringAuthorizationEventPublisher("
                                + "applicationEventPublisher)): Spring Security publishes authorization events only through one.")
                        .doneWhen("a class implements AuthorizationEventPublisher, or a method returns one");
            }
        }
        return logins;
    }

    private boolean authorizationPublisher() {
        return ctx.a.index.classes().stream().anyMatch(c -> TypeUtils.isAssignableTo(AUTHORIZATION_EVENT_PUBLISHER, c.type()))
                || ctx.a.index.methods().stream().anyMatch(m -> m.type() != null
                && TypeUtils.isAssignableTo(AUTHORIZATION_EVENT_PUBLISHER, m.type().getReturnType()));
    }

    /** {@code @Profile} naming only development or test profiles. */
    private static boolean devProfile(List<J.Annotation> annotations) {
        for (J.Annotation a : annotations) {
            if (a.getSimpleName().equals("Profile")) {
                List<String> names = new ArrayList<>();
                Annotations.attribute(a, "value").ifPresent(v -> {
                    List<Expression> values = v instanceof J.NewArray na && na.getInitializer() != null ? na.getInitializer() : List.of(v);
                    for (Expression x : values) {
                        if (x instanceof J.Literal l && l.getValue() instanceof String n) {
                            names.add(n.strip());
                        }
                    }
                });
                return !names.isEmpty() && names.stream().allMatch(n -> DEV_PROFILE.matcher(n).matches());
            }
        }
        return false;
    }
}

package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;
import java.util.regex.Pattern;

final class AuditDataChangeRules extends AuditSupport {
    AuditDataChangeRules(AuditSupport.State state) {
        super(state);
    }


    // ---- who last changed a record (Spring Data auditing) -----------------------------------------

    private static final List<String> WRITING_REPOSITORIES = List.of("org.springframework.data.repository.CrudRepository",
            "org.springframework.data.repository.ListCrudRepository", "org.springframework.data.repository.reactive.ReactiveCrudRepository");
    private static final String LAST_MODIFIED_BY = "org.springframework.data.annotation.LastModifiedBy";
    private static final String CREATED_BY = "org.springframework.data.annotation.CreatedBy";

    /**
     * DATA_CHANGES_UNAUDITED (report): an entity changed through a Spring Data repository with nothing recording who
     * last changed it (no {@code @LastModifiedBy}); or entities with {@code @CreatedBy / @LastModifiedBy} but no
     * {@code AuditorAware} bean to fill them, so they stay empty.
     */
    void dataChanges() {
        Map<String, ClassInfo> entities = new LinkedHashMap<>();
        for (ClassInfo repo : ctx.a.index.classes()) {
            if (!repo.isInterface()) {
                continue;
            }
            for (JavaType.FullyQualified iface : repo.type().getInterfaces()) {
                if (iface instanceof JavaType.Parameterized p && WRITING_REPOSITORIES.stream().anyMatch(w -> TypeUtils.isAssignableTo(w, p))
                        && !p.getTypeParameters().isEmpty()) {
                    ClassInfo entity = ctx.a.index.clazz(TypeUtils.asFullyQualified(p.getTypeParameters().getFirst()) == null ? ""
                            : TypeUtils.asFullyQualified(p.getTypeParameters().getFirst()).getFullyQualifiedName());
                    if (entity != null) {
                        entities.putIfAbsent(entity.fqn(), entity);
                    }
                }
            }
        }
        boolean anyAudited = false;
        for (ClassInfo e : entities.values()) {
            boolean lastModifiedBy = hasFieldAnnotation(e, LAST_MODIFIED_BY);
            anyAudited |= lastModifiedBy || hasFieldAnnotation(e, CREATED_BY);
            if (lastModifiedBy || ctx.ignored(e.file(), Pos.line(e.decl()), RuleCatalog.DATA_CHANGES_UNAUDITED)) {
                continue;
            }
            ctx.order(RuleCatalog.DATA_CHANGES_UNAUDITED, "data-audit|" + e.fqn()).at(e.file().relPath(), Pos.line(e.decl()))
                    .title(e.simpleName() + " is changed through a Spring Data repository, but nothing records who last changed it")
                    .suggestion("Add @LastModifiedBy (and @CreatedBy, @LastModifiedDate) fields and enable auditing "
                            + "(@EnableJpaAuditing / @EnableJdbcAuditing with an AuditorAware bean that reads the current user).")
                    .doneWhen(e.simpleName() + " has a field annotated @LastModifiedBy");
        }
        boolean auditorAware = ctx.a.index.classes().stream().anyMatch(c -> TypeUtils.isAssignableTo("org.springframework.data.domain.AuditorAware", c.type()))
                || ctx.a.index.methods().stream().anyMatch(m -> m.type() != null
                && TypeUtils.isAssignableTo("org.springframework.data.domain.AuditorAware", m.type().getReturnType()));
        if (anyAudited && !auditorAware) {
            ClassInfo first = entities.values().stream().filter(e -> hasFieldAnnotation(e, LAST_MODIFIED_BY) || hasFieldAnnotation(e, CREATED_BY))
                    .findFirst().orElseThrow();
            ctx.order(RuleCatalog.DATA_CHANGES_UNAUDITED, "data-audit-auditor").at(first.file().relPath(), Pos.line(first.decl()))
                    .title("Entities have @CreatedBy / @LastModifiedBy, but no AuditorAware bean fills them: they stay empty")
                    .suggestion("Add an AuditorAware bean that returns the current user (from the security context), and enable "
                            + "auditing (@EnableJpaAuditing / @EnableJdbcAuditing).")
                    .doneWhen("a class implements AuditorAware, or a method returns one");
        }
        bulkWrites(entities.values().stream().filter(e -> hasFieldAnnotation(e, LAST_MODIFIED_BY)).toList());
    }

    /** {@code update <table>} / {@code insert into <table>} at the start of a statement (JPQL names the entity instead). */
    private static final Pattern WRITE_STATEMENT = Pattern.compile("^\\s*(update|insert\\s+into)\\s+([\\w.\"`\\[\\]]+)",
            Pattern.CASE_INSENSITIVE);

    /**
     * DATA_CHANGES_UNAUDITED, bulk writes (#92 item 4): a statement that changes rows of an audited entity (one with
     * {@code @LastModifiedBy}) without loading it: a {@code @Modifying @Query("update …")} repository method, a
     * {@code JdbcTemplate / NamedParameterJdbcTemplate} update or batchUpdate, a {@code JdbcClient.sql(…)}. Spring Data
     * fills the auditing fields only when the entity itself is saved, so these rows keep the previous editor. Not when
     * the statement sets the {@code @LastModifiedBy} column itself. Deletes are left alone: the row is gone, and Spring
     * Data auditing records no deletion either.
     */
    private void bulkWrites(List<ClassInfo> audited) {
        if (audited.isEmpty()) {
            return;
        }
        for (ClassInfo c : ctx.a.index.classes()) {
            if (!c.isInterface()) {
                continue;
            }
            for (Statement s : c.decl().getBody().getStatements()) {
                if (!(s instanceof J.MethodDeclaration md) || md.getLeadingAnnotations().stream().noneMatch(a -> a.getSimpleName().equals("Modifying"))) {
                    continue;
                }
                for (J.Annotation a : md.getLeadingAnnotations()) {
                    if (a.getSimpleName().equals("Query")) {
                        String sql = Annotations.attribute(a, "value").map(v -> dev.logast.graph.Constants.concatenated(ctx.a.index, v)).orElse(null);
                        int line = Pos.line(md);
                        bulkWrite(audited, sql, c.file(), line, () -> ctx.orderNth(RuleCatalog.DATA_CHANGES_UNAUDITED,
                                c.fqn() + "#" + md.getSimpleName(), c.file().relPath(), line, "data-audit-bulk"),
                                c.simpleName() + "." + md.getSimpleName() + " (@Modifying @Query)");
                    }
                }
            }
        }
        for (MethodInfo m : ctx.a.index.methods()) {
            if (m.decl().getBody() == null) {
                continue;
            }
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    Expression statement = jdbcStatement(mi);
                    if (statement != null) {
                        String what = TypeUtils.asFullyQualified(mi.getMethodType().getDeclaringType()).getClassName() + "." + mi.getSimpleName();
                        int line = Pos.line(mi);
                        bulkWrite(audited, dev.logast.graph.Constants.concatenated(ctx.a.index, statement), m.file(), line,
                                () -> ctx.orderNth(RuleCatalog.DATA_CHANGES_UNAUDITED, m, line, "data-audit-bulk"), what + " in " + m.label());
                    }
                    return super.visitMethodInvocation(mi, p);
                }
            }.visit(m.decl().getBody(), 0);
        }
    }

    /** The SQL argument of a JdbcTemplate / NamedParameterJdbcTemplate update, or of {@code JdbcClient.sql}. */
    private static Expression jdbcStatement(J.MethodInvocation mi) {
        if (mi.getMethodType() == null || mi.getArguments().isEmpty() || mi.getArguments().getFirst() instanceof J.Empty) {
            return null;
        }
        JavaType.FullyQualified owner = mi.getMethodType().getDeclaringType();
        boolean template = (mi.getSimpleName().equals("update") || mi.getSimpleName().equals("batchUpdate"))
                && (TypeUtils.isAssignableTo("org.springframework.jdbc.core.JdbcOperations", owner)
                || TypeUtils.isAssignableTo("org.springframework.jdbc.core.namedparam.NamedParameterJdbcOperations", owner));
        boolean client = mi.getSimpleName().equals("sql") && TypeUtils.isAssignableTo("org.springframework.jdbc.core.simple.JdbcClient", owner);
        return template || client ? mi.getArguments().getFirst() : null;
    }

    private void bulkWrite(List<ClassInfo> audited, String sql, dev.logast.parse.SourceFileInfo file, int line,
                           java.util.function.Supplier<OrderBuilder> order, String where) {
        if (sql == null) {
            return;
        }
        java.util.regex.Matcher w = WRITE_STATEMENT.matcher(sql);
        if (!w.find()) {
            return;
        }
        String target = w.group(2).replaceAll("[\"`\\[\\]]", "");
        String table = target.substring(target.lastIndexOf('.') + 1);
        ClassInfo entity = audited.stream().filter(e -> e.simpleName().equalsIgnoreCase(table) || tableName(e).equalsIgnoreCase(table))
                .findFirst().orElse(null);
        if (entity == null || setsLastModifiedBy(entity, sql) || ctx.ignored(file, line, RuleCatalog.DATA_CHANGES_UNAUDITED)) {
            return;
        }
        String statement = Text.oneLine(sql.strip(), 120);
        order.get()
                .title(where + " changes " + entity.simpleName() + " rows without loading them (\"" + statement + "\"): Spring Data "
                        + "auditing does not run, so @LastModifiedBy " + (w.group(1).toLowerCase(Locale.ROOT).startsWith("insert")
                        ? "stays empty" : "keeps the previous editor"))
                .suggestion("Change the rows through the repository (load, change, save), or set the @LastModifiedBy column in "
                        + "the statement from the current user (the AuditorAware bean).")
                .doneWhen("the statement sets " + entity.simpleName() + "'s @LastModifiedBy column, or the change goes through save()");
    }

    /** The table an entity maps to: {@code @Table(name / value)}, else its name in snake case (Boot's default naming). */
    private static String tableName(ClassInfo e) {
        for (J.Annotation a : e.decl().getLeadingAnnotations()) {
            if (a.getSimpleName().equals("Table")) {
                Optional<String> name = Annotations.stringAttribute(a, "name", "value");
                if (name.isPresent() && !name.get().isBlank()) {
                    return name.get();
                }
            }
        }
        return snake(e.simpleName());
    }

    private static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }

    /** The statement names the {@code @LastModifiedBy} field or its column ({@code @Column(name)}, else snake case). */
    private static boolean setsLastModifiedBy(ClassInfo e, String sql) {
        for (Statement s : e.decl().getBody().getStatements()) {
            if (s instanceof J.VariableDeclarations vd && vd.getLeadingAnnotations().stream().anyMatch(a -> Annotations.is(a, LAST_MODIFIED_BY))) {
                Set<String> names = new HashSet<>();
                for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                    names.add(v.getSimpleName());
                    names.add(snake(v.getSimpleName()));
                }
                vd.getLeadingAnnotations().stream().filter(a -> a.getSimpleName().equals("Column"))
                        .forEach(a -> Annotations.stringAttribute(a, "name", "value").ifPresent(names::add));
                for (String n : names) {
                    if (Pattern.compile("(?i)(?<![\\w])" + Pattern.quote(n) + "(?![\\w])").matcher(sql).find()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasFieldAnnotation(ClassInfo c, String annotation) {
        for (Statement s : c.decl().getBody().getStatements()) {
            if (s instanceof J.VariableDeclarations vd && vd.getLeadingAnnotations().stream().anyMatch(a -> dev.logast.model.Annotations.is(a, annotation))) {
                return true;
            }
        }
        return false;
    }
}

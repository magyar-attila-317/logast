package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.graph.Types;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import dev.logast.parse.SourceFileInfo;
import org.openrewrite.Cursor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.JavaType;
import org.openrewrite.java.tree.Statement;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class TimeoutScanRules extends ResilienceSupport {
    TimeoutScanRules(RuleContext ctx) {
        super(ctx);
        this.clients = ctx.enabled(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT);
        this.executors = ctx.enabled(RuleCatalog.UNBOUNDED_EXECUTOR);
        this.waits = ctx.enabled(RuleCatalog.BLOCKING_WAIT_UNBOUNDED);
        this.jdbc = ctx.enabled(RuleCatalog.DB_NO_TIMEOUT);
    }

    /** Where a construct sits: a method body, or a field initializer of {@code owner}. */
    record Site(SourceFileInfo file, MethodInfo method, ClassInfo owner, String text) {
        OrderBuilder order(RuleContext ctx, String rule, int line, String anchor) {
            return method != null ? ctx.order(rule, method, line, anchor)
                    : ctx.order(rule, owner.fqn() + "|field|" + anchor).at(file.relPath(), line);
        }

        /** The n-th finding of {@code kind} in this method (or among the class's field initialisers). */
        OrderBuilder orderNth(RuleContext ctx, String rule, int line, String kind) {
            return method != null ? ctx.orderNth(rule, method, line, kind)
                    : ctx.orderNth(rule, owner.fqn() + "|field", file.relPath(), line, kind);
        }

        void context(RuleContext ctx, OrderBuilder b, J tree, String code) {
            if (method != null) {
                b.context(ctx.context(method, Pos.start(tree), Text.oneLine(code, 160), null));
            }
        }
    }
    private final List<String[]> untimedClients = new ArrayList<>();   // file, line: RestClient / RestTemplate builders Boot injects
    private final List<String[]> untimedWebClients = new ArrayList<>(); // file, line: WebClient builders Boot injects
    private final Set<String> seenStatements = new HashSet<>();         // a builder chain is one client
    private int[] bootVersion;                                          // {major, minor}, read once
    private final boolean clients;
    private final boolean executors;
    private final boolean waits;
    private final boolean jdbc;

    /**
     * One pass over every method body and field initialiser for the HTTP clients without timeouts, unbounded executors,
     * unbounded waits on the request path and hand-made JDBC templates; then the clients Spring Boot builds.
     */
    void run() {
        if (!clients && !executors && !waits && !jdbc) {
            return;
        }
        Set<String> onRequestPath = new HashSet<>();
        for (Entrypoint ep : ctx.a.entrypoints) {
            if (ep.kind().is(Entrypoint.Trait.REQUEST)) {
                onRequestPath.addAll(ctx.a.paths.reachableFrom(ep));
            }
        }
        for (MethodInfo m : ctx.methods()) {
            if (m.decl().getBody() != null) {
                SourceFileInfo f = m.file();
                scan(new Site(f, m, m.owner(), f.slice(Pos.start(m.decl().getBody()), Pos.end(m.decl().getBody()))),
                        m.decl().getBody(), onRequestPath.contains(m.key()), new Cursor(new Cursor(null, Cursor.ROOT_VALUE), m.decl()));
            }
        }
        for (ClassInfo c : ctx.methodsOwners()) {
            for (Statement s : c.decl().getBody().getStatements()) {
                if (s instanceof J.VariableDeclarations vd) {
                    for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                        if (v.getInitializer() != null) {
                            scan(new Site(c.file(), null, c, c.file().slice(Pos.start(vd), Pos.end(vd))), v.getInitializer(), false,
                                    new Cursor(new Cursor(null, Cursor.ROOT_VALUE), vd));
                        }
                    }
                }
            }
        }
        if (clients) {
            springClientTimeouts();
        }
    }

    void scan(Site site, J tree, boolean requestPath, Cursor root) {
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration c, Integer p) {
                return c;
            }

            @Override
            public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                JavaType.Method mt = mi.getMethodType();
                if (clients && apacheClient(mi, site.file())) {
                    apacheClientSite(site, mi, getCursor());
                }
                if (mt != null) {
                    String owner = mt.getDeclaringType().getFullyQualifiedName();
                    String name = mt.getName();
                    if (clients) {
                        clientSite(site, mi, owner, name, getCursor());
                    }
                    if (executors && owner.equals("java.util.concurrent.Executors")
                            && Set.of("newCachedThreadPool", "newFixedThreadPool", "newSingleThreadExecutor").contains(name)
                            && !(name.equals("newSingleThreadExecutor") && coalesced(mi, site.file().cu()))) {
                        executor(site, mi, name.equals("newCachedThreadPool")
                                ? "creates threads without limit: a burst of tasks becomes a burst of threads"
                                : "queues tasks without limit: under load the queue grows until memory runs out, and latency with it");
                    }
                    if (jdbc && owner.equals("org.springframework.jdbc.core.simple.JdbcClient") && name.equals("create")
                            && mi.getArguments().size() == 1 && !wrapsTemplate(mi.getArguments().getFirst())) {
                        handMadeJdbc(site, mi, "JdbcClient.create(..)");
                    }
                    if (waits && requestPath && mi.getArguments().stream().allMatch(a -> a instanceof J.Empty) && unboundedWait(owner, name)
                            && !timed(mi.getSelect()) && !completedBefore(mi, getCursor())) {
                        unboundedWaitOrder(site, mi, simpleName(owner) + "." + name + "()");
                    }
                }
                return super.visitMethodInvocation(mi, p);
            }

            @Override
            public J.NewClass visitNewClass(J.NewClass nc, Integer p) {
                if (clients && TypeUtils.isOfClassType(nc.getType(), "org.springframework.web.client.RestTemplate")
                        && (nc.getArguments() == null || nc.getArguments().stream().allMatch(a -> a instanceof J.Empty))) {
                    restTemplate(site, nc, getCursor());
                }
                if (executors && TypeUtils.isOfClassType(nc.getType(), "org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor")
                        && !site.text().contains("setQueueCapacity")) {
                    executor(site, nc, "has an unbounded queue (queueCapacity defaults to Integer.MAX_VALUE), so maxPoolSize never takes effect");
                }
                if (jdbc && (TypeUtils.isOfClassType(nc.getType(), "org.springframework.jdbc.core.JdbcTemplate")
                        || TypeUtils.isOfClassType(nc.getType(), "org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate")
                        && nc.getArguments().size() == 1 && !wrapsTemplate(nc.getArguments().getFirst()))) {
                    handMadeJdbc(site, nc, "new " + simpleName(TypeUtils.asFullyQualified(nc.getType()).getFullyQualifiedName()) + "(..)");
                }
                if (executors && TypeUtils.isOfClassType(nc.getType(), "java.util.concurrent.ThreadPoolExecutor")
                        && nc.getArguments().stream().anyMatch(a -> a instanceof J.NewClass q
                        && TypeUtils.isOfClassType(q.getType(), "java.util.concurrent.LinkedBlockingQueue")
                        && q.getArguments().stream().allMatch(x -> x instanceof J.Empty))) {
                    executor(site, nc, "uses an unbounded LinkedBlockingQueue, so maximumPoolSize never takes effect");
                }
                return super.visitNewClass(nc, p);
            }
        }.visit(tree, 0, root);
    }

    /** Stages that pass on how the stage before them ends, without a wait of their own (#82). */
    private static final Set<String> PASS_THROUGH = Set.of("thenApply", "thenAccept", "thenRun", "exceptionally", "handle",
            "whenComplete");

    private static boolean onCompletableFuture(J.MethodInvocation mi, Set<String> names) {
        return names.contains(mi.getSimpleName()) && mi.getMethodType() != null
                && TypeUtils.isOfClassType(mi.getMethodType().getDeclaringType(), "java.util.concurrent.CompletableFuture");
    }

    /**
     * #82: {@code receiver} ends within a time bound: an {@code orTimeout(..)} / {@code completeOnTimeout(..)} in its
     * chain, followed only by stages that pass the outcome on ({@code exceptionally}, {@code thenApply}, …).
     */
    private static boolean timed(Expression receiver) {
        while (receiver instanceof J.MethodInvocation mi) {
            if (onCompletableFuture(mi, Set.of("orTimeout", "completeOnTimeout"))) {
                return true;
            }
            if (!onCompletableFuture(mi, PASS_THROUGH)) {
                return false;
            }
            receiver = mi.getSelect();
        }
        return false;
    }

    /**
     * #82: a no-argument wait on a local future that a bounded wait has already completed: a statement before it in the
     * same or an enclosing block (so it ran on every path that reaches the wait) waits with a bound on that variable,
     * {@code CompletableFuture.allOf(a, b).get(5, SECONDS);} or {@code a.orTimeout(..).join();}, and the variable is
     * never reassigned in the method. Anything less direct (a try around the bounded wait, a branch) still counts as
     * unbounded.
     */
    private static boolean completedBefore(J.MethodInvocation wait, Cursor cursor) {
        String var = local(wait.getSelect());
        if (var == null) {
            return false;
        }
        J inner = wait;
        J.MethodDeclaration method = null;
        boolean found = false;
        for (Iterator<Object> it = cursor.getPath(); it.hasNext(); ) {
            Object o = it.next();
            if (o instanceof J.MethodDeclaration md) {
                method = md;
                break;
            }
            if (o instanceof J.ClassDeclaration) {
                return false;
            }
            if (!found && o instanceof J.Block b) {
                for (Statement s : b.getStatements()) {
                    if (s == inner) {
                        break;
                    }
                    found |= completes(s).contains(var);
                }
            }
            if (o instanceof J j) {
                inner = j;
            }
        }
        return found && method != null && !reassigned(method, var);
    }

    /** The local futures a statement completes with a bounded wait. */
    private static Set<String> completes(Statement s) {
        Set<String> out = new HashSet<>();
        List<Expression> calls = new ArrayList<>();
        if (s instanceof J.MethodInvocation mi) {
            calls.add(mi);
        } else if (s instanceof J.Assignment a) {
            calls.add(a.getAssignment());
        } else if (s instanceof J.VariableDeclarations vd) {
            vd.getVariables().forEach(v -> calls.add(v.getInitializer()));
        }
        for (Expression e : calls) {
            if (!(e instanceof J.MethodInvocation mi) || mi.getMethodType() == null
                    || !TypeUtils.isAssignableTo("java.util.concurrent.Future", mi.getMethodType().getDeclaringType())) {
                continue;
            }
            boolean noArgs = mi.getArguments().stream().allMatch(a -> a instanceof J.Empty);
            boolean bounded = mi.getSimpleName().equals("get") && mi.getArguments().size() == 2
                    || Set.of("get", "join").contains(mi.getSimpleName()) && noArgs && timed(mi.getSelect());
            if (!bounded) {
                continue;
            }
            // the future itself: orTimeout / completeOnTimeout complete it (they return this)
            Expression receiver = mi.getSelect();
            boolean defaulted = false;
            while (receiver instanceof J.MethodInvocation r && onCompletableFuture(r, Set.of("orTimeout", "completeOnTimeout"))) {
                defaulted |= r.getSimpleName().equals("completeOnTimeout");
                receiver = r.getSelect();
            }
            String var = local(receiver);
            if (var != null) {
                out.add(var);
            } else if (receiver instanceof J.MethodInvocation all && onCompletableFuture(all, Set.of("allOf")) && !defaulted) {
                // allOf(..) ends normally only once every one of its futures has (completeOnTimeout would end it anyway)
                all.getArguments().forEach(a -> {
                    String v = local(a);
                    if (v != null) {
                        out.add(v);
                    }
                });
            }
        }
        return out;
    }

    /** The name of a local variable or parameter, else null. */
    private static String local(J e) {
        return e instanceof J.Identifier id && id.getFieldType() != null && id.getFieldType().getOwner() instanceof JavaType.Method
                ? id.getSimpleName() : null;
    }

    private static boolean reassigned(J.MethodDeclaration method, String var) {
        boolean[] found = {false};
        new JavaIsoVisitor<Integer>() {
            @Override
            public J.Assignment visitAssignment(J.Assignment a, Integer p) {
                found[0] |= a.getVariable() instanceof J.Identifier id && id.getSimpleName().equals(var);
                return super.visitAssignment(a, p);
            }
        }.visit(method, 0);
        return found[0];
    }

    private static boolean unboundedWait(String owner, String name) {
        return name.equals("get") && (owner.equals("java.util.concurrent.Future") || owner.equals("java.util.concurrent.CompletableFuture")
                || owner.equals("java.util.concurrent.FutureTask"))
                || name.equals("join") && (owner.equals("java.util.concurrent.CompletableFuture") || owner.equals("java.lang.Thread"))
                || name.equals("await") && owner.equals("java.util.concurrent.CountDownLatch")
                || name.equals("acquire") && owner.equals("java.util.concurrent.Semaphore");
    }

    // ---- HTTP client timeouts -------------------------------------------------------------------

    /** Records Spring clients built without local timeouts; reports JDK HttpClients without a connect timeout. */
    private void clientSite(Site site, J.MethodInvocation mi, String owner, String name, Cursor cursor) {
        boolean spring = (owner.equals("org.springframework.web.client.RestClient") && Set.of("builder", "create").contains(name))
                || (owner.equals("org.springframework.web.client.RestClient$Builder") && name.equals("build"))
                || (REST_TEMPLATE_BUILDERS.contains(owner) && name.equals("build"));
        boolean webClient = (owner.equals(WEB_CLIENT) && Set.of("builder", "create").contains(name))
                || (owner.equals(WEB_CLIENT + "$Builder") && name.equals("build"));
        boolean jdk = owner.equals("java.net.http.HttpClient") && Set.of("newHttpClient", "newBuilder").contains(name);
        if (!spring && !jdk && !webClient) {
            return;
        }
        J stmt = statement(cursor);
        String statement = stmt == null ? "" : site.file().slice(Pos.start(stmt), Pos.end(stmt));
        if (stmt != null && !seenStatements.add(site.file().relPath() + ":" + Pos.start(stmt))) {
            return;
        }
        if (statement.contains("imeout") || statement.contains("requestFactory(") || statement.contains("RequestFactory")
                || webClient && statement.contains("clientConnector(")) {
            return; // timeouts (or a configured request factory / connector) set right here
        }
        int line = stmt != null ? Pos.line(stmt) : Pos.line(mi.getName());
        if (webClient) {
            // #90 item 6: WebClient.create() / the static WebClient.builder() get no auto-configuration (Spring Boot
            // reference, "Calling REST Services"); a builder Spring injects is left to Spring Boot's settings
            String unconfigured = unconfiguredBuilder(mi, cursor);
            if (unconfigured == null) {
                untimedWebClients.add(new String[]{site.file().relPath(), String.valueOf(line)});   // Boot's builder: YAML
            } else {
                unconfiguredClient(site, mi, line, unconfigured, statement, true, "Build it from the injected WebClient.Builder "
                        + "(" + httpClientProperties(true) + " timeouts apply), or give it a clientConnector with a connect and a "
                        + "response timeout (Reactor Netty: HttpClient.create().option(CONNECT_TIMEOUT_MILLIS, ..)"
                        + ".responseTimeout(..)); Reactor Netty sets no response timeout by default.");
            }
            return;
        }
        if (spring) {
            String unconfigured = unconfiguredBuilder(mi, cursor);
            if (unconfigured == null) {
                untimedClients.add(new String[]{site.file().relPath(), String.valueOf(line)});
            } else {
                unconfiguredClient(site, mi, line, unconfigured, statement, false, springClientRemedy());
            }
            return;
        }
        if (ctx.ignored(site.file(), line, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT)) {
            return;
        }
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, line, "jdk")
                .title("java.net.http.HttpClient without connectTimeout: a dependency that never answers the TCP handshake "
                        + "blocks the caller until the OS gives up (minutes)")
                .suggestion("HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build(), and HttpRequest...timeout(...) per "
                        + "request; or use an injected RestClient.Builder (" + httpClientProperties(false) + " timeouts apply).");
        site.context(ctx, b, mi, statement);
    }

    /**
     * What the client is built from when it is not a builder Spring Boot configured (null when it is). Boot applies
     * spring.http.clients.* only to the builders it auto-configures and injects; {@code RestClient.create()} and the static
     * {@code RestClient.builder()} get no auto-configuration (Spring Boot reference, "Calling REST Services",
     * docs.spring.io/spring-boot/reference/io/rest-client.html). So only a chain that starts at a field or a parameter
     * of the enclosing method (an injected builder) counts as configured (#48).
     */
    private static String unconfiguredBuilder(J.MethodInvocation mi, Cursor cursor) {
        J.MethodInvocation first = mi;
        while (first.getSelect() instanceof J.MethodInvocation inner) {
            first = inner;
        }
        if (first.getMethodType() != null && first.getMethodType().hasFlags(org.openrewrite.java.tree.Flag.Static)) {
            return simpleName(Types.owner(first)).replace('$', '.') + "."
                    + first.getSimpleName() + "()";
        }
        J receiver = first.getSelect() instanceof J.FieldAccess fa && fa.getTarget() instanceof J.Identifier t
                && t.getSimpleName().equals("this") ? fa.getName() : first.getSelect();
        if (receiver instanceof J.Identifier id && id.getFieldType() != null) {
            if (id.getFieldType().getOwner() instanceof JavaType.FullyQualified) {
                return null;   // a field: set from an injected builder
            }
            J.MethodDeclaration method = cursor.firstEnclosing(J.MethodDeclaration.class);
            if (method != null && method.getParameters().stream().anyMatch(p -> p instanceof J.VariableDeclarations vd
                    && vd.getVariables().stream().anyMatch(v -> v.getSimpleName().equals(id.getSimpleName())))) {
                return null;   // a parameter: Spring injects the configured builder
            }
            return "a local builder";
        }
        return receiver instanceof J.NewClass nc && nc.getClazz() != null ? "new " + nc.getClazz() + "()"
                : "a builder Spring Boot does not provide";
    }

    /**
     * A client Spring Boot's spring.http.clients.* timeouts do not reach (#48): reported where it is built, and the
     * property, set or not, does not silence it.
     */
    private void unconfiguredClient(Site site, J tree, int line, String from, String statement, boolean reactive, String remedy) {
        if (ctx.ignored(site.file(), line, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT)) {
            return;
        }
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, line, "unconfigured")
                .title("HTTP client built from " + from + " without timeouts: " + httpClientProperties(reactive) + " does not reach it "
                        + "(Spring Boot configures only the builders it injects), so a slow dependency holds the calling thread")
                .suggestion(remedy);
        site.context(ctx, b, tree, statement);
    }

    private String springClientRemedy() {
        return "Build it from the injected RestClient.Builder / RestTemplateBuilder (" + httpClientProperties(false)
                + " timeouts apply), or give it a requestFactory with connect and read timeouts.";
    }

    /**
     * Spring Boot's RestTemplateBuilder: org.springframework.boot.web.client in Boot 3, org.springframework.boot.restclient
     * from Boot 4.0, in the spring-boot-restclient module (API docs, docs.spring.io/spring-boot/3.5/api/java and /4.0/api/java)
     * (#98).
     */
    private static final Set<String> REST_TEMPLATE_BUILDERS = Set.of("org.springframework.boot.web.client.RestTemplateBuilder",
            "org.springframework.boot.restclient.RestTemplateBuilder");

    /** The service's Spring Boot {major, minor} (see {@link SetupRules#springBootVersion}), read once per scan. */
    private int[] bootVersion() {
        if (bootVersion == null) {
            bootVersion = BootVersions.springBootVersion(ctx);
        }
        return bootVersion;
    }

    /**
     * Spring Boot's HTTP client timeout properties as this Boot version names them, for advice (#98): spring.http.clients.*
     * from 4.0 (and for an unknown version); in 3.x spring.http.client.* for RestClient / RestTemplate and
     * spring.http.reactiveclient.* for WebClient (application properties appendix, 3.5 and 4.0).
     */
    private String httpClientProperties(boolean reactive) {
        int major = bootVersion()[0];
        return major == 0 || major >= 4 ? "spring.http.clients.*" : reactive ? "spring.http.reactiveclient.*" : "spring.http.client.*";
    }

    private static final String WEB_CLIENT = "org.springframework.web.reactive.function.client.WebClient";
    /** Apache HttpClient: 5.x (classic and async) and 4.x. */
    private static final List<String> APACHE_PACKAGES = List.of("org.apache.hc.client5.http.", "org.apache.http.impl.");
    private static final Set<String> APACHE_FACTORIES = Set.of("HttpClients", "HttpClientBuilder", "HttpAsyncClients",
            "HttpAsyncClientBuilder");

    /**
     * #90 item 6: {@code HttpClients.createDefault()} / {@code .custom()} / {@code HttpClientBuilder.create()} of Apache
     * HttpClient, resolved or (the library is not on logast's classpath) imported from its packages.
     */
    private static boolean apacheClient(J.MethodInvocation mi, SourceFileInfo f) {
        if (!Set.of("createDefault", "createSystem", "custom", "create").contains(mi.getSimpleName())
                || !(mi.getSelect() instanceof J.Identifier factory) || !APACHE_FACTORIES.contains(factory.getSimpleName())) {
            return false;
        }
        JavaType.Method mt = mi.getMethodType();
        if (mt != null && !(mt.getDeclaringType() instanceof JavaType.Unknown)) {
            String owner = mt.getDeclaringType().getFullyQualifiedName();
            return APACHE_PACKAGES.stream().anyMatch(owner::startsWith);
        }
        String text = f.text();
        return APACHE_PACKAGES.stream().anyMatch(pkg -> java.util.regex.Pattern.compile("(?m)^import\\s+"
                + java.util.regex.Pattern.quote(pkg) + "[\\w.]*\\b" + factory.getSimpleName() + ";").matcher(text).find());
    }

    /**
     * Apache HttpClient built by hand (#90 item 6): no Spring Boot setting reaches it, its socket/response timeout is
     * undefined by default (no timeout) and its connect timeout 3 minutes (httpclient5 ConnectionConfig /
     * RequestConfig). Reported unless the statement configures timeouts, a RequestConfig, ConnectionConfig or
     * connection manager.
     */
    private void apacheClientSite(Site site, J.MethodInvocation mi, Cursor cursor) {
        J stmt = statement(cursor);
        String statement = stmt == null ? "" : site.file().slice(Pos.start(stmt), Pos.end(stmt));
        if (stmt != null && !seenStatements.add(site.file().relPath() + ":" + Pos.start(stmt))) {
            return;
        }
        if (statement.contains("imeout") || statement.contains("RequestConfig") || statement.contains("ConnectionConfig")
                || statement.contains("ConnectionManager")) {
            return;
        }
        int line = stmt != null ? Pos.line(stmt) : Pos.line(mi.getName());
        if (ctx.ignored(site.file(), line, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT)) {
            return;
        }
        String from = ((J.Identifier) mi.getSelect()).getSimpleName() + "." + mi.getSimpleName() + "()";
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, line, "apache")
                .title("Apache HttpClient built with " + from + " without timeouts: its response (socket) timeout is "
                        + "undefined by default and its connect timeout 3 minutes, and no Spring Boot setting reaches it, so "
                        + "a dependency that stops answering holds the calling thread")
                .suggestion("Set the timeouts on the client: setDefaultRequestConfig(RequestConfig.custom().setResponseTimeout(..)"
                        + ".build()) and a ConnectionConfig with setConnectTimeout(..) / setSocketTimeout(..) on its "
                        + "connection manager; or call through Spring's injected RestClient.Builder (" + httpClientProperties(false) + " "
                        + "applies to the HttpComponents request factory it creates).")
                .doneWhen("the statement that builds the client sets a timeout, a RequestConfig, a ConnectionConfig or a "
                        + "connection manager");
        site.context(ctx, b, mi, statement);
    }

    /** The statement containing the cursor (the whole builder chain / declaration). */
    private static J statement(Cursor c) {
        Cursor cur = c;
        for (Cursor p = c.getParentTreeCursor(); p.getValue() instanceof J j && !(j instanceof J.Block)
                && !(j instanceof J.MethodDeclaration) && !(j instanceof J.ClassDeclaration); p = p.getParentTreeCursor()) {
            cur = p;
            if (j instanceof J.VariableDeclarations) {
                break;
            }
        }
        return cur.getValue() instanceof J j ? j : null;
    }

    /** {@code new RestTemplate()}: no request factory, so no timeouts, and no Spring Boot configuration either (#48). */
    private void restTemplate(Site site, J.NewClass nc, Cursor cursor) {
        J stmt = statement(cursor);
        String statement = stmt == null ? "" : site.file().slice(Pos.start(stmt), Pos.end(stmt));
        if (stmt != null && !seenStatements.add(site.file().relPath() + ":" + Pos.start(stmt))) {
            return;
        }
        if (statement.contains("imeout") || statement.contains("RequestFactory")) {
            return;
        }
        unconfiguredClient(site, nc, stmt != null ? Pos.line(stmt) : Pos.line(nc), "new RestTemplate()", statement, false,
                springClientRemedy());
    }

    /**
     * YAML orders: Spring Boot applies its HTTP client properties to every client built from the builders it injects
     * (Spring Boot reference, "Calling REST Services"). The names depend on the version (application properties
     * appendix): Boot 4 has spring.http.clients.* for RestClient, RestTemplate and WebClient alike; Boot 3.5 has
     * spring.http.client.* for RestClient / RestTemplate and spring.http.reactiveclient.* for WebClient; Boot 3.4 only
     * the former; earlier versions neither. An unknown version gets Boot 4's names (logast's default target). Where no
     * property exists the clients are reported instead.
     */
    void springClientTimeouts() {
        int[] boot = bootVersion();
        if (boot[0] == 3 || boot[0] > 0 && boot[0] < 3) {
            boolean three = boot[0] == 3;
            clientTimeouts(untimedClients, "client", "http-timeouts", "HTTP clients",
                    three && boot[1] >= 4 ? null : "Spring Boot " + boot[0] + "." + boot[1] + " has no property for them "
                            + "(spring.http.client.* came with 3.4): build them with timeouts (RestTemplateBuilder.connectTimeout(..) "
                            + "/ readTimeout(..), or a requestFactory with connect and read timeouts on the RestClient.Builder).");
            clientTimeouts(untimedWebClients, "reactiveclient", "http-timeouts-reactive", "WebClients",
                    three && boot[1] >= 5 ? null : "Spring Boot " + boot[0] + "." + boot[1] + " has no property for them "
                            + "(spring.http.reactiveclient.* came with 3.5): declare a WebClientCustomizer that sets a "
                            + "clientConnector with a connect and a response timeout (Reactor Netty: HttpClient.create()"
                            + ".option(CONNECT_TIMEOUT_MILLIS, ..).responseTimeout(..)).");
            return;
        }
        List<String[]> all = new ArrayList<>(untimedClients);
        all.addAll(untimedWebClients);
        clientTimeouts(all, "clients", "http-timeouts", "HTTP clients", null);
    }

    /**
     * One order for {@code clients}: sets spring.http.{@code group}.connect-timeout / read-timeout, or, when this Spring
     * Boot version has no such property ({@code noProperty} says what to do instead), reports them.
     */
    private void clientTimeouts(List<String[]> clients, String group, String anchor, String what, String noProperty) {
        String prefix = "spring\\.http\\." + java.util.regex.Pattern.quote(group) + "\\.";
        Map<String, String> props = ctx.a.springProperties;
        boolean read = props.keySet().stream().anyMatch(k -> k.matches(prefix + ".*read-?timeout"));
        boolean connect = props.keySet().stream().anyMatch(k -> k.matches(prefix + ".*connect-?timeout"));
        if (clients.isEmpty() || noProperty == null && read && connect) {
            return;
        }
        var cfg = ctx.policy.resilience();
        String[] first = clients.getFirst();
        String missing = noProperty != null || !read && !connect ? "connect/read" : read ? "connect" : "read";
        OrderBuilder b = ctx.order(RuleCatalog.HTTP_CLIENT_NO_TIMEOUT, anchor).at(first[0], Integer.parseInt(first[1]))
                .title(what + " without " + missing + " timeout: Spring Boot sets none, so a slow dependency holds "
                        + "request threads until they run out");
        clients.stream().skip(1).forEach(c -> b.location(c[0], Integer.parseInt(c[1]), RuleCatalog.HTTP_CLIENT_NO_TIMEOUT));
        if (noProperty != null) {
            b.suggestion(noProperty);
            return;
        }
        b.suggestion("Sets spring.http." + group + ".connect-timeout=" + cfg.httpConnectTimeout() + " / read-timeout="
                + cfg.httpReadTimeout() + " (policy resilience.*) for every client built from Spring's builders; "
                + "clients that need longer get their own requestFactory settings.");
        List<String> needed = new ArrayList<>();
        if (!connect) {
            needed.add("httpConnectTimeout");
        }
        if (!read) {
            needed.add("httpReadTimeout");
        }
        String proposal = "spring.http." + group + "." + String.join(" / ", needed.stream().map(n -> n.equals("httpConnectTimeout")
                ? "connect-timeout=" + cfg.httpConnectTimeout() : "read-timeout=" + cfg.httpReadTimeout()).toList());
        String unchosen = needed.stream().filter(n -> !cfg.chose(n)).findFirst().orElse(null);
        if (unchosen != null) {
            proposedOnly(b, String.join(" / ", needed), proposal);
            return;
        }
        StringBuilder snippet = new StringBuilder("spring:\n  http:\n    " + group + ":\n");
        if (!connect) {
            snippet.append("      connect-timeout: ").append(cfg.httpConnectTimeout()).append('\n');
        }
        if (!read) {
            snippet.append("      read-timeout: ").append(cfg.httpReadTimeout()).append('\n');
        }
        ServiceYaml.merge(ctx, b, snippet.toString());
    }

    /** An expression that is itself a JdbcTemplate (the new one wraps it, timeout included): not a template of its own. */
    private static boolean wrapsTemplate(Expression arg) {
        return arg.getType() != null && JDBC_TYPES.stream().anyMatch(t -> TypeUtils.isAssignableTo(t, arg.getType()));
    }

    /**
     * DB_NO_TIMEOUT, a JdbcTemplate created by hand (#41): Spring Boot applies spring.jdbc.template.* only to the
     * JdbcTemplate it auto-configures and the NamedParameterJdbcTemplate / JdbcClient built on it (Spring Boot
     * reference, "SQL Databases", "Using JdbcTemplate" / "Using JdbcClient",
     * docs.spring.io/spring-boot/reference/data/sql.html). One made with {@code new} keeps the driver's default, usually
     * no timeout. Report: the property, set or not, does not reach it.
     */
    private void handMadeJdbc(Site site, J tree, String what) {
        int line = tree instanceof J.MethodInvocation mi ? Pos.line(mi.getName()) : Pos.line(tree);
        String scope = site.method() != null ? site.text() : site.file().text();
        if (scope.contains("setQueryTimeout") || ctx.ignored(site.file(), line, RuleCatalog.DB_NO_TIMEOUT)) {
            return;
        }
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.DB_NO_TIMEOUT, line, "hand-made-jdbc")
                .title(what + " creates a JdbcTemplate of its own: spring.jdbc.template.query-timeout does not reach it "
                        + "(Spring Boot configures only the template it provides), so a hanging query holds its connection "
                        + "and thread forever")
                .suggestion("Inject Spring Boot's JdbcTemplate / NamedParameterJdbcTemplate / JdbcClient instead "
                        + "(spring.jdbc.template.* applies to it), or call setQueryTimeout(seconds) on this one.")
                .doneWhen("the template is injected instead of created here, or setQueryTimeout(..) is called "
                        + (site.method() != null ? "in the same method" : "in the same class"));
        site.context(ctx, b, tree, tree.printTrimmed());
    }

    /**
     * #299: a single-thread executor in a field that is only fed through a compare-and-set guard (an AtomicBoolean
     * {@code pending.compareAndSet(false, true)} before the submit, reset when the task ends): at most one task is ever
     * queued, so the queue is bounded in practice. Every method that submits to the field must hold such a guard.
     */
    private static boolean coalesced(J.MethodInvocation factory, J.CompilationUnit cu) {
        // the field the factory call initialises, found by position (the visitor may run on a part of the file)
        int at = Pos.start(factory);
        J.ClassDeclaration owner = null;
        J.VariableDeclarations.NamedVariable field = null;
        for (J.ClassDeclaration c : cu.getClasses()) {
            for (org.openrewrite.java.tree.Statement st : c.getBody().getStatements()) {
                if (st instanceof J.VariableDeclarations vd) {
                    for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                        if (v.getInitializer() != null && Pos.start(v.getInitializer()) <= at && at < Pos.end(v.getInitializer())) {
                            owner = c;
                            field = v;
                        }
                    }
                }
            }
        }
        if (owner == null) {
            return false;
        }
        java.util.regex.Pattern submit = java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(field.getSimpleName())
                + "\\s*\\.\\s*(submit|execute)\\s*\\(");
        int submitting = 0;
        for (org.openrewrite.java.tree.Statement st : owner.getBody().getStatements()) {
            if (st instanceof J.MethodDeclaration md && md.getBody() != null) {
                String body = md.getBody().printTrimmed();
                if (submit.matcher(body).find()) {
                    submitting++;
                    if (!body.contains(".compareAndSet(")) {
                        return false;
                    }
                }
            }
        }
        return submitting > 0;
    }

    // ---- reports --------------------------------------------------------------------------------

    private void executor(Site site, J tree, String why) {
        int line = tree instanceof J.MethodInvocation mi ? Pos.line(mi.getName()) : Pos.line(tree);
        if (ctx.ignored(site.file(), line, RuleCatalog.UNBOUNDED_EXECUTOR)) {
            return;
        }
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.UNBOUNDED_EXECUTOR, line, "executor")
                .title(Text.oneLine(tree.printTrimmed(), 60) + " " + why)
                .suggestion("Bound it: new ThreadPoolExecutor(core, max, 60s, new ArrayBlockingQueue<>(capacity), rejection policy), "
                        + "or ThreadPoolTaskExecutor with setQueueCapacity(..); decide what happens when it is full "
                        + "(CallerRunsPolicy slows the producer down instead of dropping work).")
                .doneWhen("the executor is not created by this Executors factory");
        site.context(ctx, b, tree, tree.printTrimmed());
    }

    private void unboundedWaitOrder(Site site, J.MethodInvocation mi, String what) {
        int line = Pos.line(mi.getName());
        if (ctx.ignored(site.file(), line, RuleCatalog.BLOCKING_WAIT_UNBOUNDED)) {
            return;
        }
        OrderBuilder b = site.orderNth(ctx, RuleCatalog.BLOCKING_WAIT_UNBOUNDED, line, "wait")
                .title(what + " without a timeout on a request path: if the work never finishes, the request thread waits forever")
                .suggestion("Wait with a bound: get(5, TimeUnit.SECONDS) / orTimeout(..) / await(5, SECONDS), and handle the "
                        + "TimeoutException (fail the request, or return a partial answer).")
                .doneWhen("the wait takes a timeout argument (get(5, TimeUnit.SECONDS), await(5, SECONDS), tryAcquire(..)), "
                        + "orTimeout(..) precedes it in the chain, or an earlier bounded wait on the same future "
                        + "(allOf(..).get(5, SECONDS)) runs first on every path");
        site.context(ctx, b, mi, mi.printTrimmed());
    }
}

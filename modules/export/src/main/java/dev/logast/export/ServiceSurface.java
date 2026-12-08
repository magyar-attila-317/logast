package dev.logast.export;

import dev.logast.Analysis;
import dev.logast.SpringProperties;
import dev.logast.catalog.RuleCatalog;
import dev.logast.graph.Constants;
import dev.logast.graph.Types;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.Entrypoint;
import dev.logast.model.MethodInfo;
import dev.logast.orders.ScanResult;
import dev.logast.orders.WorkOrder;
import dev.logast.parse.Pos;
import dev.logast.rules.MetricsMap;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.tree.*;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a service shows the other services (#113): its outgoing calls (HTTP clients, messages it sends), its
 * entrypoints (request mappings, listeners), whether each carries the trace on, and the outcomes it counts. Fleet
 * matches one service's calls against the others' entrypoints and compares the meters of the same outcome.
 *
 * @param calls   outgoing HTTP requests and messages with a known path, topic or queue
 * @param entries request mappings and listeners
 * @param counted outcomes the logs report that a meter counts
 * @param application its {@code spring.application.name}, a name other services' base URLs may use for it (#128); null
 *                    when not set (or in a snapshot written before it)
 */
public record ServiceSurface(List<Call> calls, List<Entry> entries, List<MetricsMap.Counted> counted, String application) {
    public ServiceSurface {
        calls = calls == null ? List.of() : List.copyOf(calls);
        entries = entries == null ? List.of() : List.copyOf(entries);
        counted = counted == null ? List.of() : List.copyOf(counted);
    }

    public ServiceSurface(List<Call> calls, List<Entry> entries, List<MetricsMap.Counted> counted) {
        this(calls, entries, counted, null);
    }

    /**
     * Why the trace does not go on at this side.
     *
     * @param rule  the rule whose fix closes it, or null when logast has none (a property to set by hand)
     * @param order the id of the order of this scan that fixes it, or null
     */
    public record Break(String what, String rule, String order, String fix) {
    }

    /**
     * An outgoing request or message.
     *
     * @param kind   http, kafka, rabbit or jms
     * @param verb   the HTTP method, null when unknown or not HTTP
     * @param target the path (with {@code {?}} for a value not known in the code), topic or queue
     * @param base   scheme and host when known: literally in the URI, from a property (application.yml, a profile file,
     *               the placeholder's default), the client's {@code baseUrl} / {@code rootUri}, OpenFeign's {@code url} or
     *               {@code name}; null when not (then the call is matched on its path only)
     * @param client RestClient, WebClient, RestTemplate, OpenFeign, HTTP interface, KafkaTemplate, RabbitTemplate, JmsTemplate
     * @param breaks null when the trace goes on
     */
    public record Call(String kind, String verb, String target, String base, String client, String method, String file,
                       int line, Break breaks) {
    }

    /**
     * An entrypoint another service can reach.
     *
     * @param kind   http, kafka, rabbit or jms
     * @param verb   the HTTP method; null for any (a {@code @RequestMapping} without one) and for messaging
     * @param target the path or topic / queue
     * @param breaks null when the entrypoint continues the caller's trace
     */
    public record Entry(String kind, String verb, String target, String label, String method, String file, int line,
                        Break breaks) {
    }

    private static final Map<String, String> REST_TEMPLATE = Map.ofEntries(
            Map.entry("getForObject", "GET"), Map.entry("getForEntity", "GET"), Map.entry("headForHeaders", "HEAD"),
            Map.entry("postForObject", "POST"), Map.entry("postForEntity", "POST"), Map.entry("postForLocation", "POST"),
            Map.entry("put", "PUT"), Map.entry("patchForObject", "PATCH"), Map.entry("delete", "DELETE"),
            Map.entry("exchange", ""), Map.entry("execute", ""));
    private static final Set<String> VERBS = Set.of("get", "post", "put", "patch", "delete", "head", "options");
    private static final Map<String, String> MAPPINGS = Map.of("GetMapping", "GET", "PostMapping", "POST", "PutMapping", "PUT",
            "PatchMapping", "PATCH", "DeleteMapping", "DELETE", "RequestMapping", "");
    private static final Map<String, String> EXCHANGES = Map.of("GetExchange", "GET", "PostExchange", "POST", "PutExchange", "PUT",
            "PatchExchange", "PATCH", "DeleteExchange", "DELETE", "HttpExchange", "");
    private static final Pattern URL = Pattern.compile("^((?:https?|lb)://[^/]*)(.*)$");   // lb://: an OpenFeign client name (#137)
    /** Marks a part of a URI the code does not know (a variable, a property without a value). */
    private static final String UNKNOWN = "\u0000";
    /**
     * #137: the base of an OpenFeign client without a url: its name, which the load balancer resolves. It names a service
     * only when the team names clients after services; a name that names none (`reportingClient`) is no host.
     */
    public static final String CLIENT_NAME = "lb://";

    public static ServiceSurface of(Analysis a, ScanResult r) {
        Props props = new Props(a.springProperties, SpringProperties.profileValues(a.project.root()));
        String app = props.get("spring.application.name");
        app = app == null ? null : placeholders(props, app);
        return new ServiceSurface(new Calls(a, r, props).find(), entries(a, r, props), MetricsMap.counted(a),
                app == null || app.contains(UNKNOWN) || app.isBlank() ? null : app.strip());
    }

    /** #374: the Kafka brokers the service's own code configures (templates where the deployment sets them). */
    public static List<String> kafkaBootstrap(Analysis a, ScanResult r) {
        Props props = new Props(a.springProperties, SpringProperties.profileValues(a.project.root()));
        return new Calls(a, r, props).bootstrap();
    }

    /** #391: the datasource URLs the service's own code builds (templates where the configuration sets them). */
    public static List<String> datasourceUrls(Analysis a, ScanResult r) {
        Props props = new Props(a.springProperties, SpringProperties.profileValues(a.project.root()));
        return new Calls(a, r, props).datasourceUrls();
    }

    /** The SFTP servers the service's own code connects to (templates where the deployment sets them). */
    public static List<String> sftpHosts(Analysis a, ScanResult r) {
        Props props = new Props(a.springProperties, SpringProperties.profileValues(a.project.root()));
        return new Calls(a, r, props).sftpHosts();
    }

    /**
     * The service's properties (#128): the base configuration, else a value only profile files or profile documents set
     * when they agree on it (a local one, {@code localhost} or a loopback address, left out when another remains).
     */
    public record Props(Map<String, String> base, Map<String, List<String>> profiles) {
        String get(String key) {
            String v = base.get(key);
            if (v != null) {
                return v;
            }
            List<String> values = profiles.getOrDefault(key, List.of());
            if (values.size() > 1) {
                List<String> remote = values.stream().filter(x -> !LOCAL.matcher(x).find()).toList();
                values = remote.isEmpty() ? values : remote;
            }
            return values.size() == 1 ? values.getFirst() : null;
        }
    }

    private static final Pattern LOCAL = Pattern.compile("(?i)^(?:[a-z][a-z0-9+.-]*://)?(?:[^@/]*@)?(?:localhost|127\\.[0-9.]+|0\\.0\\.0\\.0|\\[::1])(?:[:/]|$)");

    // ---- entrypoints ------------------------------------------------------------------------------------------------

    private static List<Entry> entries(Analysis a, ScanResult r, Props props) {
        List<Entry> out = new ArrayList<>();
        for (Entrypoint ep : a.entrypoints) {
            MethodInfo m = ep.method();
            String file = m.file().relPath();
            Break b = ep.observedByFramework() ? null : entryBreak(ep, r, file, m.line());
            switch (ep.kind()) {
                case HTTP -> {
                    for (String label : ep.labels()) {
                        String[] vp = label.split(" ", 2);
                        String verb = vp.length == 2 && Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(vp[0]) ? vp[0] : null;
                        out.add(new Entry("http", verb, vp.length == 2 ? vp[1] : vp[0], label, m.label(), file, m.line(), b));
                    }
                }
                case KAFKA, RABBIT, JMS -> {
                    String kind = ep.kind().name().toLowerCase(Locale.ROOT);
                    for (String dest : destinations(a, m, ep.kind(), props)) {
                        out.add(new Entry(kind, null, dest, ep.label(), m.label(), file, m.line(), b));
                    }
                }
                default -> {
                }
            }
        }
        out.sort(Comparator.comparing(Entry::file).thenComparingInt(Entry::line).thenComparing(Entry::target));
        return out;
    }

    private static Break entryBreak(Entrypoint ep, ScanResult r, String file, int line) {
        String what = switch (ep.kind()) {
            case KAFKA -> "the listener is not observed: it does not continue the record's trace";
            case RABBIT -> "the listener is not observed: it does not continue the message's trace";
            default -> "the entrypoint is not observed: it starts a trace of its own";
        };
        for (String rule : List.of(RuleCatalog.ENTRYPOINT_NOT_OBSERVED, RuleCatalog.KAFKA_OBSERVATION_DISABLED, RuleCatalog.RABBIT_OBSERVATION_DISABLED)) {
            for (WorkOrder o : r.orders()) {
                if (o.rule().equals(rule) && at(o, file, line)) {
                    return new Break(what, rule, o.id(), o.suggestion() != null ? o.suggestion() : o.title());
                }
            }
        }
        String fix = switch (ep.kind()) {
            case KAFKA -> "spring.kafka.listener.observation-enabled: true (not for batch listeners)";
            case RABBIT -> "spring.rabbitmq.listener.<simple|direct>.observation-enabled: true";
            default -> "observe the entrypoint";
        };
        return new Break(what, null, null, fix);
    }

    private static boolean at(WorkOrder o, String file, int line) {
        return file.equals(o.file()) && o.line() == line
                || o.locations() != null && o.locations().stream().anyMatch(l -> file.equals(l.file()) && l.line() == line);
    }

    /** The topics / queues / destinations a listener's annotation names, with property placeholders resolved. */
    private static List<String> destinations(Analysis a, MethodInfo m, Entrypoint.Kind kind, Props props) {
        String annotation = switch (kind) {
            case KAFKA -> "KafkaListener";
            case RABBIT -> "RabbitListener";
            default -> "JmsListener";
        };
        String[] attributes = switch (kind) {
            case KAFKA -> new String[]{"topics", "value"};
            case RABBIT -> new String[]{"queues", "value"};
            default -> new String[]{"destination"};
        };
        List<String> out = new ArrayList<>();
        List<J.Annotation> annotations = new ArrayList<>(m.decl().getLeadingAnnotations());
        annotations.addAll(m.owner().decl().getLeadingAnnotations());   // a class-level @KafkaListener with @KafkaHandler methods
        for (J.Annotation an : annotations) {
            if (!an.getSimpleName().equals(annotation)) {
                continue;
            }
            Annotations.attribute(an, attributes).ifPresent(e -> {
                List<Expression> values = e instanceof J.NewArray na ? na.getInitializer() == null ? List.of() : na.getInitializer() : List.of(e);
                for (Expression v : values) {
                    String s = v instanceof J.Empty ? null : Constants.concatenated(a.index, v);
                    String resolved = s == null ? null : template(props, s);   // #366: a topic an env var sets stays a template
                    if (resolved != null && !resolved.contains(UNKNOWN)) {
                        out.addAll(split(resolved));   // #368: #{'${topics}'.split(',')}
                    }
                }
            });
            break;
        }
        return out;
    }

    /**
     * {@code ${app.topic:orders}} → the property's value in the service's application.yml (else a profile's, see
     * {@link Props}), else its default; a value that holds placeholders itself ({@code ${BILLING_URL:http://billing}})
     * is resolved too.
     */
    static String placeholders(Props props, String s) {
        return dev.logast.Placeholders.nested(s, props::get, UNKNOWN);
    }

    /**
     * #366: a topic or queue name with the service's configuration resolved and the keys it does not set kept as
     * {@code ${KEY}} / {@code ${KEY:default}}: the deployment sets them (env vars, often from a ConfigMap), and the fleet
     * resolves them per environment ({@link #resolve}).
     */
    public static String template(Props props, String s) {
        return template(props, s, 0);
    }

    private static String template(Props props, String s, int depth) {
        java.util.regex.Matcher m = dev.logast.Placeholders.PATTERN.matcher(s);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String key = m.group(1).strip();
            String v = props.get(key);
            String part;
            if (v != null) {
                part = v.contains("${") ? depth < 5 ? template(props, v, depth + 1) : UNKNOWN : v;
            } else {
                part = "${" + key + (m.group(2) == null ? "" : ":" + m.group(2)) + "}";
            }
            m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(part));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** #368: SpEL that splits one property into several names: {@code #{'${kafka.topics}'.split(',')}}. */
    private static final Pattern SPEL_SPLIT = Pattern.compile("^#\\{\\s*['\"](.*)['\"]\\s*\\.split\\(\\s*['\"](.+?)['\"]\\s*\\)\\s*}$");
    /** #368: a split whose value the deployment sets: {@code split(,):${TOPICS}}, split once resolved ({@link #names}). */
    private static final String SPLIT = "split(";

    /** #368: a listener's names: a SpEL split of a known value is its parts; of a template, the template marked to split. */
    public static List<String> split(String target) {
        java.util.regex.Matcher m = SPEL_SPLIT.matcher(target.strip());
        if (!m.matches()) {
            return List.of(target);
        }
        String value = m.group(1);
        String sep = m.group(2);
        if (value.contains("${")) {
            return List.of(SPLIT + sep + "):" + value);
        }
        return java.util.Arrays.stream(value.split(Pattern.quote(sep))).map(String::strip).filter(x -> !x.isEmpty()).toList();
    }

    /**
     * #366, #368: the names a target stands for with these env vars: a template resolved ({@link #resolve}), a marked
     * split cut into its parts; none when a key has neither a value nor a default.
     */
    public static List<String> names(String target, Map<String, String> env) {
        if (target != null && target.startsWith(SPLIT)) {
            int close = target.indexOf("):", SPLIT.length());
            String sep = target.substring(SPLIT.length(), close);
            String value = resolve(target.substring(close + 2), env);
            return value == null ? List.of() : java.util.Arrays.stream(value.split(Pattern.quote(sep))).map(String::strip)
                    .filter(x -> !x.isEmpty()).toList();
        }
        String t = resolve(target, env);
        return t == null || t.isBlank() ? List.of() : List.of(t);   // #371: an empty default names no topic
    }

    /**
     * #366: a template's value with these env vars (the key as written, or in Spring's env form), else the placeholder's
     * default; null when one has neither. With no env vars, the defaults only.
     */
    public static String resolve(String target, Map<String, String> env) {
        if (target == null || !target.contains("${")) {
            return target;
        }
        return dev.logast.Placeholders.strict(target, key -> {
            String v = env.get(key);
            v = v != null ? v : env.get(key.replace('.', '_').replace("-", "").toUpperCase(Locale.ROOT));
            v = v != null ? v : env.get(key.replace('.', '_').replace('-', '_').toUpperCase(Locale.ROOT));   // #372
            // a reference the facts could not follow (a ConfigMap not in the render, a secret) names nothing
            return v == null || v.matches("^(configmap|secret|k8s-secret|field):.*") ? null : v;
        });
    }

    // ---- outgoing calls ---------------------------------------------------------------------------------------------

    private static final class Calls {
        final Analysis a;
        final ScanResult r;
        final Props props;
        final List<Call> out = new ArrayList<>();
        /** #366: while a topic or queue is read, keys the configuration does not set stay templates. */
        boolean messaging;

        Calls(Analysis a, ScanResult r, Props props) {
            this.a = a;
            this.r = r;
            this.props = props;
        }

        List<Call> find() {
            for (MethodInfo m : a.index.methods()) {
                if (m.decl().getBody() == null || m.owner().fqn().startsWith(a.supportPackage + ".")) {
                    continue;
                }
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration c, Integer p) {
                        return c;
                    }

                    @Override
                    public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                        call(m, mi);
                        return super.visitMethodInvocation(mi, p);
                    }
                }.visit(m.decl().getBody(), 0);
            }
            for (ClassInfo c : a.index.classes()) {
                if (c.isInterface()) {
                    declarative(c);
                }
            }
            out.sort(Comparator.comparing(Call::file).thenComparingInt(Call::line));
            return out;
        }

        private void call(MethodInfo m, J.MethodInvocation mi) {
            List<Expression> args = mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).toList();
            String owner = owner(m, mi);
            String name = mi.getSimpleName();
            int line = Pos.line(mi.getName());
            String file = m.file().relPath();
            if (owner == null || args.isEmpty()) {
                return;
            }
            if (name.equals("uri") && (owner.startsWith("org.springframework.web.client.RestClient")
                    || owner.startsWith("org.springframework.web.reactive.function.client.WebClient"))
                    && mi.getSelect() instanceof J.MethodInvocation verbCall) {
                String verb = VERBS.contains(verbCall.getSimpleName()) ? verbCall.getSimpleName().toUpperCase(Locale.ROOT)
                        : verbCall.getSimpleName().equals("method") ? httpMethod(verbCall.getArguments().getFirst()) : null;
                String client = owner.contains("RestClient") ? "RestClient" : "WebClient";
                http(m, mi, verb, args.getFirst(), client, root(verbCall.getSelect()), file, line);
            } else if (REST_TEMPLATE.containsKey(name) && (owner.endsWith("RestTemplate") || owner.endsWith("RestOperations"))) {
                String verb = REST_TEMPLATE.get(name);
                if (verb.isEmpty()) {
                    verb = args.size() > 1 ? httpMethod(args.get(1)) : null;
                }
                http(m, mi, verb, args.getFirst(), "RestTemplate", root(mi.getSelect()), file, line);
            } else if (name.equals("send") && (owner.endsWith("KafkaTemplate") || owner.endsWith("KafkaOperations"))) {
                Expression topic = args.getFirst() instanceof J.NewClass nc && nc.getArguments() != null && !nc.getArguments().isEmpty()
                        ? nc.getArguments().getFirst() : args.getFirst();
                String t = destination(m, topic);
                // #369: a topic the method is given: what its callers pass (switch arms, properties accessors), each a call
                List<String> topics = t != null && !t.contains(UNKNOWN) ? List.of(t) : follow(m, topic);
                for (String each : topics) {
                    out.add(new Call("kafka", null, each, null, "KafkaTemplate", m.label(), file, line, kafkaBreak()));
                }
            } else if (Set.of("convertAndSend", "send").contains(name) && (owner.endsWith("RabbitTemplate")
                    || owner.endsWith("AmqpTemplate") || owner.endsWith("RabbitOperations"))) {
                // (routingKey, message) on the default exchange, or (exchange, routingKey, message): the routing key names the queue
                Expression key = args.size() >= 3 ? args.get(1) : args.size() == 2 ? args.getFirst() : null;
                String t = key == null ? null : destination(m, key);
                if (t != null && !t.contains(UNKNOWN)) {
                    out.add(new Call("rabbit", null, t, null, "RabbitTemplate", m.label(), file, line, rabbitBreak()));
                }
            } else if (Set.of("convertAndSend", "send").contains(name) && (owner.endsWith("JmsTemplate") || owner.endsWith("JmsOperations"))
                    && args.size() == 2) {
                String t = destination(m, args.getFirst());
                if (t != null && !t.contains(UNKNOWN)) {
                    // Spring Boot puts the ObservationRegistry on the JmsTemplate it configures (JmsAutoConfiguration)
                    out.add(new Call("jms", null, t, null, "JmsTemplate", m.label(), file, line, null));
                }
            }
        }

        /** The declaring type of the called method; for an unresolved call, the type its receiver field is declared with. */
        private String owner(MethodInfo m, J.MethodInvocation mi) {
            if (mi.getMethodType() != null) {
                return Types.owner(mi);
            }
            if (mi.getSelect() instanceof J.Identifier id) {
                for (Statement s : m.owner().decl().getBody().getStatements()) {
                    if (s instanceof J.VariableDeclarations vd && vd.getTypeExpression() != null
                            && vd.getVariables().stream().anyMatch(v -> v.getSimpleName().equals(id.getSimpleName()))) {
                        String t = vd.getTypeExpression().printTrimmed().replaceAll("<.*$", "");
                        return t.substring(t.lastIndexOf('.') + 1);
                    }
                }
            }
            return null;
        }

        private static String httpMethod(Expression e) {
            String s = e == null ? "" : e.printTrimmed();
            String v = s.substring(s.lastIndexOf('.') + 1).replaceAll("\\W", "").toUpperCase(Locale.ROOT);
            return Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(v) ? v : null;
        }

        /** The start of a call chain: {@code restClient} in {@code restClient.get()}, {@code RestClient.create()}. */
        private static Expression root(Expression e) {
            while (e instanceof J.MethodInvocation mi && mi.getSelect() != null
                    && !(mi.getSelect() instanceof J.Identifier id && Character.isUpperCase(id.getSimpleName().charAt(0)))) {
                e = mi.getSelect();
            }
            return e;
        }

        private void http(MethodInfo m, J.MethodInvocation mi, String verb, Expression uri, String client, Expression receiver,
                          String file, int line) {
            String u = value(m, uri);
            if (u == null) {
                return;
            }
            if (!URL.matcher(u).matches() && !u.startsWith(UNKNOWN)) {
                String base = clientBase(m, receiver);   // a relative URI: the client's base URL in front (#128)
                if (base != null) {
                    u = base + "/" + u;
                }
            }
            String[] bp = basePath(u.replaceAll("(?<!:)/{2,}", "/"));
            if (bp == null) {
                return;
            }
            out.add(new Call("http", verb, bp[1], bp[0], client, m.label(), file, line, httpBreak(m, client, receiver)));
        }

        /**
         * Whether the client sends the trace: HTTP_CLIENT_UNTRACED reports a client built by hand where it is built. A
         * call through a field is untraced when its class builds that kind of client by hand, or when it gets the client
         * injected and a {@code @Bean} method of the service builds that kind by hand.
         */
        private Break httpBreak(MethodInfo m, String client, Expression receiver) {
            String file = m.file().relPath();
            List<WorkOrder> untraced = r.orders().stream().filter(o -> o.rule().equals(RuleCatalog.HTTP_CLIENT_UNTRACED)
                    && o.title() != null && o.title().startsWith(client)).toList();
            for (WorkOrder o : untraced) {
                if (file.equals(o.file())) {
                    return new Break(o.title(), o.rule(), o.id(), o.suggestion());
                }
            }
            String field = receiver instanceof J.Identifier id ? id.getSimpleName()
                    : receiver instanceof J.FieldAccess fa ? fa.getSimpleName() : null;
            boolean builtHere = field != null && Pattern.compile("\\b" + Pattern.quote(field) + "\\s*=\\s*[^;]*(build|create)\\(")
                    .matcher(m.file().text()).find();
            if (field == null || builtHere) {
                return null;
            }
            for (WorkOrder o : untraced) {
                MethodInfo builder = methodAt(o.file(), o.line());
                if (builder != null && builder.hasAnnotation("org.springframework.context.annotation.Bean")) {
                    return new Break(o.title() + " (the " + client + " bean of " + builder.label()
                            + ", if that is the one injected here)", o.rule(), o.id(), o.suggestion());
                }
            }
            return null;
        }

        private MethodInfo methodAt(String file, int line) {
            for (MethodInfo m : a.index.methods()) {
                if (m.file().relPath().equals(file) && Pos.line(m.decl()) <= line && m.decl().getBody() != null
                        && Pos.endLine(m.decl().getBody()) >= line) {
                    return m;
                }
            }
            return null;
        }

        private Break kafkaBreak() {
            if ("true".equals(a.springProperties.get("spring.kafka.template.observation-enabled"))) {
                return null;
            }
            WorkOrder o = r.orders().stream().filter(x -> x.rule().equals(RuleCatalog.KAFKA_OBSERVATION_DISABLED)
                    && x.title() != null && x.title().contains("template")).findFirst().orElse(null);
            return new Break("KafkaTemplate without observation: the record carries no trace", RuleCatalog.KAFKA_OBSERVATION_DISABLED,
                    o == null ? null : o.id(), "spring.kafka.template.observation-enabled: true");
        }

        private Break rabbitBreak() {
            if ("true".equals(a.springProperties.get("spring.rabbitmq.template.observation-enabled"))) {
                return null;
            }
            return new Break("RabbitTemplate without observation: the message carries no trace", null, null,
                    "spring.rabbitmq.template.observation-enabled: true");
        }

        private static boolean known(String s) {
            return s != null && !s.isBlank() && !s.contains(UNKNOWN);
        }

        /**
         * #137: {@code spring.cloud.openfeign.client.config.<client>.url} (or the older {@code feign.client.config…}),
         * resolved; null when unset or not known.
         */
        private String feignUrl(String client) {
            if (client == null) {
                return null;
            }
            for (String key : List.of("spring.cloud.openfeign.client.config." + client + ".url", "feign.client.config." + client + ".url")) {
                String v = props.get(key);
                if (v != null) {
                    v = placeholders(props, v).strip();
                    return known(v) ? v : null;
                }
            }
            return null;
        }

        /** {@code @FeignClient} and HTTP interface ({@code @HttpExchange}) methods: each one a call. */
        private void declarative(ClassInfo c) {
            J.Annotation feign = annotation(c.decl().getLeadingAnnotations(), "FeignClient");
            J.Annotation exchange = annotation(c.decl().getLeadingAnnotations(), "HttpExchange");
            boolean exchangeMethods = c.decl().getBody().getStatements().stream().anyMatch(s -> s instanceof J.MethodDeclaration md
                    && md.getLeadingAnnotations().stream().anyMatch(an -> EXCHANGES.containsKey(an.getSimpleName())));
            if (feign == null && exchange == null && !exchangeMethods) {
                return;
            }
            Map<String, String> verbs = feign != null ? MAPPINGS : EXCHANGES;
            String prefix = "";
            String base = null;
            if (feign != null) {
                prefix = Annotations.attribute(feign, "path").map(e -> literal(c, e)).orElse("");
                base = Annotations.attribute(feign, "url").map(e -> literal(c, e)).orElse(null);
                if (base == null) {
                    // no url: the client's configured url (#137), else the load balancer resolves its name, which is a
                    // service id only when the team names clients after services (#128)
                    String id = Annotations.attribute(feign, "name", "value").map(e -> literal(c, e)).orElse(null);
                    String context = Annotations.attribute(feign, "contextId").map(e -> literal(c, e)).orElse(null);
                    String configured = feignUrl(known(context) ? context.strip() : known(id) ? id.strip() : null);
                    if (configured != null) {
                        base = configured.contains("://") ? configured : "http://" + configured;
                    } else {
                        base = known(id) ? CLIENT_NAME + id.strip() : null;
                    }
                } else if (!base.contains(UNKNOWN) && !base.contains("://")) {
                    base = "http://" + base;   // url = "billing:8080"
                }
            } else if (exchange != null) {
                prefix = Annotations.attribute(exchange, "value", "url").map(e -> literal(c, e)).orElse("");
            }
            if (prefix == null) {
                prefix = UNKNOWN;
            }
            String client = feign != null ? "OpenFeign" : "HTTP interface";
            Break b = declarativeBreak(c, feign != null);
            for (MethodInfo m : a.index.methodsOf(c.fqn())) {
                for (J.Annotation an : m.decl().getLeadingAnnotations()) {
                    if (!verbs.containsKey(an.getSimpleName())) {
                        continue;
                    }
                    String verb = verbs.get(an.getSimpleName());
                    if (verb.isEmpty()) {
                        verb = Annotations.attribute(an, "method").map(Calls::httpMethod).orElse(null);
                    }
                    String path = Annotations.attribute(an, "value", "path", "url").map(e -> literal(c, e)).orElse("");
                    if (path == null) {
                        continue;
                    }
                    String full = (base == null || base.contains(UNKNOWN) ? UNKNOWN : base) + "/" + prefix + "/" + path;
                    String[] bp = basePath(full.replaceAll("(?<!:)/{2,}", "/"));
                    if (bp != null) {
                        out.add(new Call("http", verb, bp[1], bp[0], client, m.label(), c.file().relPath(), Pos.line(an), b));
                    }
                    break;
                }
            }
        }

        /** OpenFeign without feign-micrometer (HTTP_CLIENT_UNTRACED lists every client); an HTTP interface backed by a client built by hand. */
        private Break declarativeBreak(ClassInfo c, boolean feign) {
            String file = c.file().relPath();
            for (WorkOrder o : r.orders()) {
                if (!o.rule().equals(RuleCatalog.HTTP_CLIENT_UNTRACED)) {
                    continue;
                }
                if (feign && at(o, file, Pos.line(c.decl()))) {
                    return new Break(o.title(), o.rule(), o.id(), o.suggestion());
                }
                if (!feign && o.file() != null) {
                    String builder = a.project.files().stream().filter(f -> f.relPath().equals(o.file())).map(f -> f.text())
                            .findFirst().orElse("");
                    if (builder.contains(c.simpleName() + ".class") && builder.contains("HttpServiceProxyFactory")) {
                        return new Break(o.title() + " (the client behind " + c.simpleName() + ")", o.rule(), o.id(), o.suggestion());
                    }
                }
            }
            return null;
        }

        private String literal(ClassInfo c, Expression e) {
            String s = Constants.concatenated(a.index, e);
            return s == null ? null : placeholders(props, s);
        }

        private static J.Annotation annotation(List<J.Annotation> annotations, String simpleName) {
            return annotations.stream().filter(an -> an.getSimpleName().equals(simpleName)).findFirst().orElse(null);
        }

        /**
         * A string the code builds: literals and constants, {@code @Value("${…}")} fields from application.yml,
         * {@code a + b} concatenations; a part it does not know becomes {@link #UNKNOWN}.
         */
        /** #369: every call in the service, once: who calls a method whose parameter names a topic. */
        private List<Map.Entry<MethodInfo, J.MethodInvocation>> allCalls;

        /**
         * #369: the names an expression can hold, followed back through the code: a parameter → what each caller passes
         * (a few levels up), a call of a project method → each value it returns ({@code switch} arms and ternaries
         * too), an accessor of a {@code @ConfigurationProperties} class → its key's value (a template when the
         * deployment sets it). Empty when none is known.
         */
        /** #374: what one follow has visited (method + expression) and how many steps it took. */
        private final Set<String> followedNow = new java.util.HashSet<>();
        /** #374: a properties accessor gives its key ({@code ${a.b}}), not the configuration's value. */
        private boolean keysOnly;
        private int steps;
        private static final int MAX_HOPS = 12;
        private static final int MAX_STEPS = 5_000;

        /** #369, #374: {@link #followed(MethodInfo, Expression, int)} from a fresh start: one send's or put's argument. */
        private List<String> follow(MethodInfo m, Expression e) {
            followedNow.clear();
            steps = 0;
            return followed(m, e, 0);
        }

        private List<String> followed(MethodInfo m, Expression e, int depth) {
            Set<String> out = new java.util.LinkedHashSet<>();
            while (e instanceof J.Parentheses<?> p && p.getTree() instanceof Expression inner) {
                e = inner;
            }
            String v = destination(m, e);
            if (v != null && !v.contains(UNKNOWN)) {
                return List.of(v);
            }
            // #374: a cycle (a method passing a value back to its caller) stops at the expression already followed; the
            // budget bounds the fan-out (every caller of every parameter); the hop cap is only a last resort
            if (depth > MAX_HOPS || ++steps > MAX_STEPS || !followedNow.add(m.key() + "#" + System.identityHashCode(e))) {
                return List.of();
            }
            if (e instanceof J.FieldAccess fa && fa.getTarget() instanceof J.Identifier self && self.getSimpleName().equals("this")) {
                e = fa.getName();   // this.topic: the field
            }
            if (e instanceof J.Ternary t) {
                out.addAll(followed(m, t.getTruePart(), depth));
                out.addAll(followed(m, t.getFalsePart(), depth));
            } else if (e instanceof J.SwitchExpression sw) {
                arms(sw).forEach(x -> out.addAll(followed(m, x, depth)));
            } else if (e instanceof J.Identifier id) {
                String name = id.getSimpleName();
                Expression init = localInitializer(m, name);
                int i = parameterIndex(m, name);
                if (init != null) {   // #374: a local: its initializer
                    out.addAll(followed(m, init, depth + 1));
                } else if (i >= 0) {
                    for (var c : callsOf(m)) {
                        List<Expression> args = c.getValue().getArguments();
                        if (i < args.size()) {
                            out.addAll(followed(c.getKey(), args.get(i), depth + 1));
                        }
                    }
                } else {   // #374: a field: what its class's constructors (and methods) assign to it
                    for (var as : fieldAssignments(m.owner(), name)) {
                        out.addAll(followed(as.getKey(), as.getValue(), depth + 1));
                    }
                }
            } else if (e instanceof J.MethodInvocation mi) {
                List<String> keys = propertyPaths(m, mi, 0);
                if (!keys.isEmpty()) {
                    for (String key : keys) {
                        // #374: the key itself when the caller resolves it per environment (profiles too), else its template
                        String t = keysOnly ? "${" + configKey(key) + "}" : template(props, "${" + configKey(key) + "}");
                        if (!t.contains(UNKNOWN)) {
                            out.add(t);
                        }
                    }
                } else {
                    for (MethodInfo target : targets(m, mi)) {
                        for (Expression r : returned(target)) {
                            out.addAll(followed(target, r, depth + 1));
                        }
                    }
                }
            }
            return List.copyOf(out);
        }

        /**
         * #374: the configuration keys an expression reads through a {@code @ConfigurationProperties} bean: the bean (a
         * parameter, field or local of its type) is its prefix, each accessor a segment ({@code props.report().topics()
         * .mainInbound()} → {@code kafka.report.topics.mainInbound}), through locals, parameters (what the callers pass)
         * and fields (what the constructors assign). Empty when the expression is no such chain.
         */
        private List<String> propertyPaths(MethodInfo m, Expression e, int depth) {
            if (depth > MAX_HOPS || ++steps > MAX_STEPS) {
                return List.of();
            }
            while (e instanceof J.Parentheses<?> p && p.getTree() instanceof Expression inner) {
                e = inner;
            }
            if (e instanceof J.FieldAccess fa && fa.getTarget() instanceof J.Identifier self && self.getSimpleName().equals("this")) {
                e = fa.getName();
            }
            Set<String> out = new java.util.LinkedHashSet<>();
            if (e instanceof J.MethodInvocation mi) {
                if (mi.getSelect() == null || mi.getArguments().stream().anyMatch(x -> !(x instanceof J.Empty))) {
                    return List.of();
                }
                String name = mi.getSimpleName();
                if (name.matches("(get|is)[A-Z].*")) {
                    name = Character.toLowerCase(name.charAt(name.startsWith("is") ? 2 : 3)) + name.substring(name.startsWith("is") ? 3 : 4);
                }
                for (String base : propertyPaths(m, mi.getSelect(), depth + 1)) {
                    out.add(base + "." + name);
                }
            } else if (e instanceof J.Identifier id) {
                String name = id.getSimpleName();
                String prefix = prefixOf(declaredType(m, name));
                if (prefix != null) {
                    return List.of(prefix);
                }
                Expression init = localInitializer(m, name);
                int i = parameterIndex(m, name);
                if (init != null) {
                    out.addAll(propertyPaths(m, init, depth + 1));
                } else if (i >= 0) {
                    for (var c : callsOf(m)) {
                        List<Expression> args = c.getValue().getArguments();
                        if (i < args.size()) {
                            out.addAll(propertyPaths(c.getKey(), args.get(i), depth + 1));
                        }
                    }
                } else {
                    for (var as : fieldAssignments(m.owner(), name)) {
                        out.addAll(propertyPaths(as.getKey(), as.getValue(), depth + 1));
                    }
                }
            }
            return List.copyOf(out);
        }

        /** #374: a path as the configuration writes it: as the code names it when set so, else in kebab case. */
        private String configKey(String path) {
            if (props.get(path) != null) {
                return path;
            }
            String kebab = path.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase(Locale.ROOT);
            return kebab;
        }

        /** The prefix of a {@code @ConfigurationProperties} class of this simple or qualified name; null for another type. */
        private String prefixOf(String type) {
            if (type == null) {
                return null;
            }
            String simple = type.substring(type.lastIndexOf('.') + 1);
            for (ClassInfo c : a.index.classes()) {
                String fqn = c.fqn().replace('$', '.');
                if ((fqn.equals(type) || fqn.endsWith("." + type) || fqn.endsWith("." + simple) && !type.contains("."))) {
                    String p = dev.logast.trace.Binding.prefix(c);
                    if (p != null) {
                        return p;
                    }
                }
            }
            return null;
        }

        /** The declared type of a parameter, local or field of {@code m} (generics dropped); null when unknown. */
        private static String declaredType(MethodInfo m, String name) {
            for (Statement p : m.decl().getParameters()) {
                if (p instanceof J.VariableDeclarations vd && vd.getTypeExpression() != null
                        && vd.getVariables().stream().anyMatch(x -> x.getSimpleName().equals(name))) {
                    return vd.getTypeExpression().printTrimmed().replaceAll("<.*", "").replaceAll("^.*\\s", "");
                }
            }
            String[] local = {null};
            if (m.decl().getBody() != null) {
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations visitVariableDeclarations(J.VariableDeclarations vd, Integer x) {
                        if (local[0] == null && vd.getTypeExpression() != null && vd.getVariables().stream().anyMatch(v -> v.getSimpleName().equals(name))) {
                            local[0] = vd.getTypeExpression().printTrimmed().replaceAll("<.*", "");
                        }
                        return vd;
                    }
                }.visit(m.decl().getBody(), 0);
            }
            return local[0] != null ? local[0] : fieldType(m.owner(), name);
        }

        /** A local variable's initializer in {@code m}; null when {@code name} is no local with one. */
        private static Expression localInitializer(MethodInfo m, String name) {
            Expression[] init = {null};
            if (m.decl().getBody() != null) {
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.VariableDeclarations.NamedVariable visitVariable(J.VariableDeclarations.NamedVariable v, Integer x) {
                        if (init[0] == null && v.getSimpleName().equals(name) && v.getInitializer() != null) {
                            init[0] = v.getInitializer();
                        }
                        return v;
                    }

                    @Override
                    public J.Lambda visitLambda(J.Lambda l, Integer x) {
                        return l;
                    }
                }.visit(m.decl().getBody(), 0);
            }
            return init[0];
        }

        /** #374: what is assigned to a field of {@code c} ({@code this.f = x} / {@code f = x}), with the method that does it. */
        private List<Map.Entry<MethodInfo, Expression>> fieldAssignments(ClassInfo c, String field) {
            List<Map.Entry<MethodInfo, Expression>> out = new ArrayList<>();
            for (Statement st : c.decl().getBody().getStatements()) {
                if (st instanceof J.VariableDeclarations vd) {
                    for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                        if (v.getSimpleName().equals(field) && v.getInitializer() != null) {
                            a.index.methodsOf(c.fqn()).stream().filter(MethodInfo::hasBody).findFirst()
                                    .ifPresent(any -> out.add(Map.entry(any, v.getInitializer())));
                        }
                    }
                }
            }
            for (MethodInfo m : a.index.methodsOf(c.fqn())) {
                if (m.decl().getBody() == null) {
                    continue;
                }
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.Assignment visitAssignment(J.Assignment as, Integer x) {
                        Expression v = as.getVariable();
                        String n = v instanceof J.FieldAccess fa && fa.getTarget() instanceof J.Identifier t && t.getSimpleName().equals("this")
                                ? fa.getSimpleName() : v instanceof J.Identifier id ? id.getSimpleName() : null;
                        if (field.equals(n) && (v instanceof J.FieldAccess || localInitializer(m, field) == null && parameterIndex(m, field) < 0)) {
                            out.add(Map.entry(m, as.getAssignment()));
                        }
                        return as;
                    }
                }.visit(m.decl().getBody(), 0);
            }
            return out;
        }

        /**
         * #374: the Kafka brokers the code configures itself: {@code put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, x)} (also
         * {@code ConsumerConfig}, {@code CommonClientConfigs}, {@code AdminClientConfig}, or {@code "bootstrap.servers"}),
         * {@code x} followed as a topic is.
         */
        List<String> bootstrap() {
            Set<String> out = new java.util.LinkedHashSet<>();
            a.index.eachCall((m, mi) -> {
                List<Expression> args = mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).toList();
                if (!mi.getSimpleName().equals("put") || args.size() != 2) {
                    return;
                }
                Expression k = args.getFirst();
                boolean bootstrap = k instanceof J.FieldAccess fa && fa.getSimpleName().equals("BOOTSTRAP_SERVERS_CONFIG")
                        || k instanceof J.Identifier id && id.getSimpleName().equals("BOOTSTRAP_SERVERS_CONFIG")
                        || k instanceof J.Literal l && "bootstrap.servers".equals(l.getValue());
                if (bootstrap) {
                    messaging = true;
                    keysOnly = true;
                    try {
                        out.addAll(follow(m, args.get(1)));
                    } finally {
                        messaging = false;
                        keysOnly = false;
                    }
                }
            });
            return List.copyOf(out);
        }

        /**
         * #391: the datasource URLs the code builds itself: the argument of Hikari's {@code setJdbcUrl} (on a
         * {@code HikariConfig} or {@code HikariDataSource}) and of Spring Boot's {@code DataSourceBuilder.url}, followed
         * to the configuration key it comes from, as templates ({@code ${key}}).
         */
        List<String> datasourceUrls() {
            Set<String> out = new java.util.LinkedHashSet<>();
            a.index.eachCall((m, mi) -> {
                List<Expression> args = mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).toList();
                boolean url = args.size() == 1 && switch (mi.getSimpleName()) {
                    case "setJdbcUrl" -> calls(m, mi, "com.zaxxer.hikari.HikariConfig");
                    case "url" -> calls(m, mi, "org.springframework.boot.jdbc.DataSourceBuilder");
                    default -> false;
                };
                if (!url) {
                    return;
                }
                messaging = true;
                keysOnly = true;
                try {
                    out.addAll(follow(m, args.getFirst()));
                } finally {
                    messaging = false;
                    keysOnly = false;
                }
            });
            return List.copyOf(out);
        }

        /**
         * The SFTP servers the code connects to: the host argument of the documented client calls (Spring Integration's
         * {@code DefaultSftpSessionFactory.setHost}, JSch's {@code getSession(user, host[, port])}, sshj's
         * {@code SSHClient.connect(host[, port])}, Apache MINA's {@code SshClient.connect(user, host, port)}), as templates
         * where the configuration or the deployment sets them.
         */
        List<String> sftpHosts() {
            Set<String> out = new java.util.LinkedHashSet<>();
            a.index.eachCall((m, mi) -> {
                List<Expression> args = mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).toList();
                int host = switch (mi.getSimpleName()) {
                    case "setHost" -> args.size() == 1 && calls(m, mi, "org.springframework.integration.sftp.session.DefaultSftpSessionFactory") ? 0 : -1;
                    case "getSession" -> args.size() >= 2 && args.size() <= 3 && calls(m, mi, "com.jcraft.jsch.JSch") ? 1 : -1;
                    case "connect" -> args.size() <= 2 && !args.isEmpty() && calls(m, mi, "net.schmizz.sshj.SSHClient") ? 0
                            : args.size() == 3 && calls(m, mi, "org.apache.sshd.client.SshClient") ? 1 : -1;
                    default -> -1;
                };
                if (host < 0) {
                    return;
                }
                messaging = true;
                keysOnly = true;
                try {
                    out.addAll(follow(m, args.get(host)));
                } finally {
                    messaging = false;
                    keysOnly = false;
                }
            });
            return List.copyOf(out);
        }

        /** Whether {@code mi} calls a method of {@code type}: by its resolved type, else by the file importing the type. */
        private static boolean calls(MethodInfo m, J.MethodInvocation mi, String type) {
            if (mi.getMethodType() != null && mi.getMethodType().getDeclaringType() != null
                    && !(mi.getMethodType().getDeclaringType() instanceof org.openrewrite.java.tree.JavaType.Unknown)) {
                return org.openrewrite.java.tree.TypeUtils.isAssignableTo(type, mi.getMethodType().getDeclaringType());
            }
            String pkg = type.substring(0, type.lastIndexOf('.'));
            return m.file().cu().getImports().stream().map(i -> i.getTypeName())
                    .anyMatch(n -> n.equals(type) || n.equals(pkg + ".*"));
        }

        private static int parameterIndex(MethodInfo m, String name) {
            List<Statement> ps = m.decl().getParameters();
            for (int i = 0; i < ps.size(); i++) {
                if (ps.get(i) instanceof J.VariableDeclarations vd
                        && vd.getVariables().stream().anyMatch(x -> x.getSimpleName().equals(name))) {
                    return i;
                }
            }
            return -1;
        }

        /** The calls of {@code m}: by its resolved type, else by name and argument count in a class that has it. */
        private List<Map.Entry<MethodInfo, J.MethodInvocation>> callsOf(MethodInfo m) {
            if (allCalls == null) {
                List<Map.Entry<MethodInfo, J.MethodInvocation>> all = new ArrayList<>();
                a.index.eachCall((caller, mi) -> all.add(Map.entry(caller, mi)));
                allCalls = all;
            }
            int argc = (int) m.decl().getParameters().stream().filter(x -> x instanceof J.VariableDeclarations).count();
            List<Map.Entry<MethodInfo, J.MethodInvocation>> out = new ArrayList<>();
            for (var c : allCalls) {
                J.MethodInvocation mi = c.getValue();
                if (!mi.getSimpleName().equals(m.name()) || mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).count() != argc) {
                    continue;
                }
                if (mi.getMethodType() != null ? a.index.resolve(mi.getMethodType()).contains(m) : true) {
                    out.add(c);
                }
            }
            return out;
        }

        /** The project methods a call runs: by its resolved type, else the caller's own class's method of that name. */
        private List<MethodInfo> targets(MethodInfo caller, J.MethodInvocation mi) {
            if (mi.getMethodType() != null) {
                return a.index.resolve(mi.getMethodType());
            }
            if (mi.getSelect() != null && !(mi.getSelect() instanceof J.Identifier id && id.getSimpleName().equals("this"))) {
                return List.of();
            }
            long argc = mi.getArguments().stream().filter(x -> !(x instanceof J.Empty)).count();
            return a.index.methodsOf(caller.owner().fqn()).stream().filter(x -> x.name().equals(mi.getSimpleName()) && x.hasBody()
                    && x.decl().getParameters().stream().filter(p -> p instanceof J.VariableDeclarations).count() == argc).toList();
        }

        private static String fieldType(ClassInfo c, String field) {
            for (Statement st : c.decl().getBody().getStatements()) {
                if (st instanceof J.VariableDeclarations vd && vd.getTypeExpression() != null
                        && vd.getVariables().stream().anyMatch(v -> v.getSimpleName().equals(field))) {
                    return vd.getTypeExpression().printTrimmed().replaceAll("<.*", "");
                }
            }
            return null;
        }

        /** What a method returns: each {@code return}'s expression (not those of its lambdas or local classes). */
        private static List<Expression> returned(MethodInfo m) {
            List<Expression> out = new ArrayList<>();
            if (m.decl().getBody() == null) {
                return out;
            }
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.Return visitReturn(J.Return r, Integer p) {
                    if (r.getExpression() != null) {
                        out.add(r.getExpression());
                    }
                    return r;
                }

                @Override
                public J.Lambda visitLambda(J.Lambda l, Integer p) {
                    return l;
                }

                @Override
                public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                    return cd;
                }
            }.visit(m.decl().getBody(), 0);
            return out;
        }

        /** A switch expression's results: each arrow case's expression, each {@code yield}. */
        private static List<Expression> arms(J.SwitchExpression sw) {
            List<Expression> out = new ArrayList<>();
            for (Statement st : sw.getCases().getStatements()) {
                if (!(st instanceof J.Case c)) {
                    continue;
                }
                if (c.getBody() instanceof Expression x) {
                    out.add(x);
                } else {
                    new JavaIsoVisitor<Integer>() {
                        @Override
                        public J.Yield visitYield(J.Yield y, Integer p) {
                            out.add(y.getValue());
                            return y;
                        }
                    }.visit(c, 0);
                }
            }
            return out;
        }

        /** #366: a topic or queue name: as {@link #value}, keys the configuration does not set kept as templates. */
        private String destination(MethodInfo m, Expression e) {
            messaging = true;
            try {
                return value(m, e);
            } finally {
                messaging = false;
            }
        }

        private String value(MethodInfo m, Expression e) {
            if (e instanceof J.Parentheses<?> p && p.getTree() instanceof Expression inner) {
                return value(m, inner);
            }
            if (e instanceof J.Binary b && b.getOperator() == J.Binary.Type.Addition) {
                String left = value(m, b.getLeft());
                String right = value(m, b.getRight());
                return left == null || right == null ? null : left + right;
            }
            String s = Constants.string(a.index, e);
            if (s != null) {
                return keysOnly ? s : messaging ? template(props, s) : placeholders(props, s);   // keys: resolved per environment later
            }
            if (e instanceof J.Identifier id) {
                String injected = valueParameter(m.decl().getParameters(), id.getSimpleName());   // a @Bean method's parameter
                if (injected == null) {
                    injected = injectedValue(m.owner(), id.getSimpleName());
                }
                if (injected != null) {
                    return injected;
                }
            }
            return UNKNOWN;   // a variable, a call, a URI object: matched without it, or not at all when nothing else is known
        }

        /** A field set from {@code @Value("${orders.url}")} (on the field or a constructor parameter of the same name). */
        private String injectedValue(ClassInfo c, String name) {
            List<J.VariableDeclarations> decls = new ArrayList<>();
            for (Statement s : c.decl().getBody().getStatements()) {
                if (s instanceof J.VariableDeclarations vd) {
                    decls.add(vd);
                } else if (s instanceof J.MethodDeclaration md && md.isConstructor()) {
                    md.getParameters().stream().filter(p -> p instanceof J.VariableDeclarations)
                            .forEach(p -> decls.add((J.VariableDeclarations) p));
                }
            }
            return valueOf(decls, name);
        }

        private String valueParameter(List<Statement> parameters, String name) {
            return valueOf(parameters.stream().filter(p -> p instanceof J.VariableDeclarations)
                    .map(p -> (J.VariableDeclarations) p).toList(), name);
        }

        private String valueOf(List<J.VariableDeclarations> decls, String name) {
            for (J.VariableDeclarations vd : decls) {
                if (vd.getVariables().stream().noneMatch(v -> v.getSimpleName().equals(name))) {
                    continue;
                }
                for (J.Annotation an : vd.getLeadingAnnotations()) {
                    if (an.getSimpleName().equals("Value")) {
                        String v = Annotations.attribute(an, "value").map(x -> Constants.string(a.index, x)).orElse(null);
                        if (v != null) {
                            return keysOnly ? v : messaging ? template(props, v) : placeholders(props, v);
                        }
                    }
                }
            }
            return null;
        }

        /**
         * The base URL of the client a call goes through (#128): {@code baseUrl(…)} (RestClient, WebClient) or
         * {@code rootUri(…)} (RestTemplateBuilder) where the receiver field is built, in its class; for an injected client,
         * the {@code @Bean} method of the service that builds it (the one named like the field, else the only one of that
         * client type). Null when none is known.
         */
        private String clientBase(MethodInfo m, Expression receiver) {
            String field = receiver instanceof J.Identifier id ? id.getSimpleName()
                    : receiver instanceof J.FieldAccess fa ? fa.getSimpleName() : null;
            if (field == null) {
                return receiver == null ? null : baseIn(m, receiver);   // RestClient.builder().baseUrl(…).build().get()…
            }
            ClassInfo c = m.owner();
            String type = null;
            boolean assigned = false;
            for (Statement s : c.decl().getBody().getStatements()) {
                if (s instanceof J.VariableDeclarations vd) {
                    for (J.VariableDeclarations.NamedVariable v : vd.getVariables()) {
                        if (v.getSimpleName().equals(field)) {
                            type = vd.getTypeExpression() == null ? null : simpleType(vd.getTypeExpression());
                            if (v.getInitializer() != null) {
                                assigned = true;
                                String b = baseIn(m, v.getInitializer());
                                if (b != null) {
                                    return b;
                                }
                            }
                        }
                    }
                }
            }
            for (MethodInfo other : a.index.methodsOf(c.fqn())) {
                if (other.decl().getBody() == null) {
                    continue;
                }
                List<Expression> values = new ArrayList<>();
                new JavaIsoVisitor<Integer>() {
                    @Override
                    public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration cd, Integer p) {
                        return cd;
                    }

                    @Override
                    public J.Assignment visitAssignment(J.Assignment as, Integer p) {
                        Expression v = as.getVariable();
                        String n = v instanceof J.Identifier id ? id.getSimpleName() : v instanceof J.FieldAccess fa ? fa.getSimpleName() : null;
                        if (field.equals(n)) {
                            values.add(as.getAssignment());
                        }
                        return super.visitAssignment(as, p);
                    }
                }.visit(other.decl().getBody(), 0);
                for (Expression v : values) {
                    assigned = true;
                    String b = baseIn(other, v);
                    if (b != null) {
                        return b;
                    }
                }
            }
            if (assigned || type == null) {
                return null;   // built in the class without a base URL
            }
            List<MethodInfo> beans = new ArrayList<>();
            for (MethodInfo bm : a.index.methods()) {
                if (bm.decl().getBody() != null && bm.hasAnnotation("org.springframework.context.annotation.Bean")
                        && bm.decl().getReturnTypeExpression() != null && simpleType(bm.decl().getReturnTypeExpression()).equals(type)) {
                    beans.add(bm);
                }
            }
            MethodInfo bean = beans.stream().filter(bm -> bm.decl().getSimpleName().equals(field)).findFirst()
                    .orElse(beans.size() == 1 ? beans.getFirst() : null);
            return bean == null ? null : baseIn(bean, bean.decl().getBody());
        }

        private static String simpleType(TypeTree t) {
            return t.printTrimmed().replaceAll("<.*$", "").replaceAll("^.*\\.", "");
        }

        /** The value of the first {@code baseUrl(…)} / {@code rootUri(…)} in {@code tree}, evaluated in {@code m}. */
        private String baseIn(MethodInfo m, J tree) {
            List<Expression> args = new ArrayList<>();
            new JavaIsoVisitor<Integer>() {
                @Override
                public J.MethodInvocation visitMethodInvocation(J.MethodInvocation mi, Integer p) {
                    boolean create = mi.getSimpleName().equals("create") && mi.getSelect() instanceof J.Identifier id
                            && Set.of("RestClient", "WebClient").contains(id.getSimpleName());   // RestClient.create(baseUrl)
                    if (args.isEmpty() && (create || Set.of("baseUrl", "rootUri").contains(mi.getSimpleName()))
                            && !mi.getArguments().isEmpty() && !(mi.getArguments().getFirst() instanceof J.Empty)) {
                        args.add(mi.getArguments().getFirst());
                    }
                    return super.visitMethodInvocation(mi, p);
                }
            }.visit(tree, 0);
            if (args.isEmpty()) {
                return null;
            }
            String v = value(m, args.getFirst());
            return v == null || v.equals(UNKNOWN) ? null : v;
        }
    }

    /** {scheme://host or null, path}: the path without query; unknown parts as {@code {?}}; null when no path is known. */
    public static String[] basePath(String uri) {
        String base = null;
        String rest = uri;
        Matcher um = URL.matcher(uri);
        if (um.matches() && !um.group(1).contains(UNKNOWN)) {
            base = um.group(1);
            rest = um.group(2);
        } else if (uri.startsWith(UNKNOWN)) {
            rest = uri.substring(UNKNOWN.length());   // the base from a variable or property: the path part only
        }
        int q = rest.indexOf('?');
        rest = q >= 0 ? rest.substring(0, q) : rest;
        rest = rest.replace(UNKNOWN, "{?}");
        if (rest.isEmpty() || rest.equals("{?}") || rest.startsWith("{?}") && !rest.startsWith("{?}/")) {
            return null;   // nothing of the path is known
        }
        rest = ("/" + rest).replaceAll("/{2,}", "/");
        if (rest.length() > 1 && rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        return new String[]{base, rest};
    }
}

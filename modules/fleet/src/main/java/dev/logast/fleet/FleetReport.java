package dev.logast.fleet;

import dev.logast.catalog.RuleCatalog;
import dev.logast.export.ServiceSurface;

import com.fasterxml.jackson.core.type.TypeReference;
import dev.logast.orders.OrderJson;
import dev.logast.orders.ScanResult;
import dev.logast.orders.WorkOrder;
import dev.logast.rules.RuleHelp;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Compliance across services. Score per service and pack: {@code 100 × files / (files + 3·high + 1·medium + 0.25·low)}
 * — 100 only without findings, size-normalised, simple enough to explain. Snapshots are kept so the next report shows
 * the trend.
 */
public final class FleetReport {
    public record Service(String name, String root, int files, int entrypoints, Map<String, Integer> severity,
                          Map<String, Integer> rules, Map<String, Double> packScore, double score,
                          List<String> overrides, List<dev.logast.metrics.MeterCatalog.Meter> meters, Double logCoverage,
                          ServiceSurface surface) {
        public Service(String name, String root, int files, int entrypoints, Map<String, Integer> severity,
                       Map<String, Integer> rules, Map<String, Double> packScore, double score,
                       List<String> overrides, List<dev.logast.metrics.MeterCatalog.Meter> meters) {
            this(name, root, files, entrypoints, severity, rules, packScore, score, overrides, meters, null, null);
        }

        public Service {
            meters = meters == null ? List.of() : List.copyOf(meters);   // snapshots written before meters existed
        }
    }

    /** @param links what only the comparison of the services shows (#113); null in snapshots written before it */
    /**
     * @param servers #394: the servers each member connects to, as {@code <env>: <server id>} (env "" when no deployment
     *                names one); null in history files written before it
     */
    public record Snapshot(String created, List<Service> services, FleetLinks.Result links, Map<String, List<String>> servers) {
        public Snapshot(String created, List<Service> services, FleetLinks.Result links) {
            this(created, services, links, null);
        }

        /** #394: the servers of {@code connections}, per member, as a history file keeps them. */
        static Map<String, List<String>> servers(FleetGraph.Connections connections) {
            Map<String, java.util.Set<String>> out = new TreeMap<>();
            connections.byEnv().forEach((env, list) -> list.forEach(c ->
                    out.computeIfAbsent(c.service(), k -> new TreeSet<>()).add((env.isEmpty() ? "" : env + ": ") + c.server())));
            Map<String, List<String>> r = new TreeMap<>();
            out.forEach((k, v) -> r.put(k, List.copyOf(v)));
            return r;
        }
    }

    private FleetReport() {
    }

    /** @param packs selected packs; unselected ones get no score (shown as "–") */
    public static Service service(String name, ScanResult r, List<String> overrides, List<String> packs) {
        return service(name, r, overrides, packs, List.of(), null);
    }

    /** @param surface its calls, entrypoints and counted outcomes, for comparing it with the other services (#113) */
    public static Service service(String name, ScanResult r, List<String> overrides, List<String> packs,
                                  List<dev.logast.metrics.MeterCatalog.Meter> meters, ServiceSurface surface) {
        Map<String, Integer> sev = new TreeMap<>();
        Map<String, Integer> rules = new TreeMap<>();
        Map<String, double[]> perPack = new TreeMap<>();
        for (WorkOrder o : r.orders()) {
            sev.merge(o.severity(), 1, Integer::sum);
            o.fixes().forEach(f -> rules.merge(f, 1, Integer::sum));
            for (String pack : RuleCatalog.packsOf(o.rule())) {
                perPack.computeIfAbsent(pack, k -> new double[1])[0] += weight(o.severity());
            }
        }
        int files = Math.max(1, r.stats().files());
        Map<String, Double> packScore = new TreeMap<>();
        for (String pack : packs) {
            double w = perPack.containsKey(pack) ? perPack.get(pack)[0] : 0;
            packScore.put(pack, round(100.0 * files / (files + w)));
        }
        double total = r.orders().stream().mapToDouble(o -> weight(o.severity())).sum();
        return new Service(name, r.root(), r.stats().files(), r.stats().entrypoints(), sev, rules, packScore,
                round(100.0 * files / (files + total)), overrides, meters,
                r.coverage() == null || r.coverage().total() == 0 ? null : r.coverage().percent(), surface);
    }

    private static double weight(String severity) {
        return switch (severity) {
            case "high" -> 3;
            case "medium" -> 1;
            default -> 0.25;
        };
    }

    private static double round(double d) {
        return Math.round(d * 10) / 10.0;
    }

    /**
     * What a report page shows besides the services (#397: one value instead of a chain of overloads): how the services
     * link (null: compared here), company.yaml's suggestions (#129), the next steps on top (#149; null: no box), the
     * servers per environment (#370).
     */
    public record Page(List<Service> services, FleetLinks.Result links, List<String> company, List<String> next,
                       FleetGraph.Connections connections) {
        public Page {
            links = links != null ? links : FleetLinks.of(services);
            company = company == null ? List.of() : company;
            connections = connections == null ? FleetGraph.Connections.NONE : connections;
        }

        public static Page of(List<Service> services) {
            return new Page(services, null, null, null, null);
        }

        public Page withLinks(FleetLinks.Result l) {
            return new Page(services, l, company, next, connections);
        }

        public Page withCompany(List<String> c) {
            return new Page(services, links, c, next, connections);
        }

        public Page withNext(List<String> n) {
            return new Page(services, links, company, n, connections);
        }

        public Page withConnections(FleetGraph.Connections c) {
            return new Page(services, links, company, next, c);
        }
    }

    /** Writes fleet-&lt;timestamp&gt;.json and fleet.html into {@code out}; returns the HTML path. */
    public static Path write(Path out, Page page) {
        try {
            Files.createDirectories(out);
            Snapshot previous = latest(out);
            Snapshot now = new Snapshot(Instant.now().toString(), page.services(), page.links(), Snapshot.servers(page.connections()));
            OrderJson.MAPPER.writeValue(out.resolve("fleet-" + now.created().replace(':', '-') + ".json").toFile(), now);
            Path html = out.resolve("fleet.html");
            Files.writeString(html, FleetPage.html(now, previous, page.company(), page.next(), page.connections()));
            return html;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * #141: as {@link #write(Path, Page)} for a page rewritten by every overview and member scan: one history file per
     * day ({@code fleet-<date>.json}, rewritten during the day), the trend against the last earlier day.
     */
    public static Path writeDaily(Path out, Page page) {
        try {
            Files.createDirectories(out);
            Snapshot now = new Snapshot(Instant.now().toString(), page.services(), page.links(), Snapshot.servers(page.connections()));
            String today = "fleet-" + now.created().substring(0, 10);
            Snapshot previous = latest(out, today);
            OrderJson.MAPPER.writeValue(out.resolve(today + ".json").toFile(), now);
            Path html = out.resolve("fleet.html");
            Files.writeString(html, FleetPage.html(now, previous, page.company(), page.next(), page.connections()));
            return html;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static Snapshot latest(Path out) throws IOException {
        return latest(out, null);
    }

    /** The newest history file, or the newest one named before {@code before} (an earlier day). */
    static Snapshot latest(Path out, String before) throws IOException {
        if (!Files.isDirectory(out)) {
            return null;
        }
        try (Stream<Path> s = Files.list(out)) {
            Optional<Path> last = s.filter(p -> p.getFileName().toString().matches("fleet-.*\\.json"))
                    .filter(p -> before == null || p.getFileName().toString().compareTo(before) < 0).max(Comparator.naturalOrder());
            return last.isEmpty() ? null : OrderJson.MAPPER.readValue(last.get().toFile(), new TypeReference<Snapshot>() {
            });
        }
    }

    /** #149: the steps as a box on top; a command or file in backticks becomes code. */
    static String nextBox(List<String> next) {
        if (next == null) {
            return "";
        }
        if (next.isEmpty()) {
            return "<div class=next><b>Next steps</b><div class=muted>Nothing left: the members follow the company policy and "
                    + "nothing high is open.</div></div>\n";
        }
        StringBuilder out = new StringBuilder("<div class=next><b>Next steps</b><ol>\n");
        for (String step : next) {
            String[] parts = esc(step).split("`", -1);
            out.append("<li>");
            for (int i = 0; i < parts.length; i++) {
                out.append(i % 2 == 1 ? "<code>" + parts[i] + "</code>" : parts[i]);
            }
            out.append("</li>\n");
        }
        return out.append("</ol></div>\n").toString();
    }

    /** #129: the settings company.yaml could take from its members (commented suggestions there). */
    static String companyRows(List<String> company) {
        if (company == null || company.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<h2>Company policy: what the members agree on</h2>\n<div class=muted>Commented "
                + "suggestions in the fleet's company.yaml: uncomment one to make it every member's setting.</div><ul>\n");
        company.forEach(c -> out.append("<li><code>").append(esc(c)).append("</code></li>\n"));
        return out.append("</ul>\n").toString();
    }

    /** #113: broken pairs first, then the ones that carry the trace on. */
    static String traceRows(FleetLinks.Result links) {
        if (links == null || links.trace().isEmpty()) {
            return "<tr><td colspan=3 class=muted>No call reaches an entrypoint of another service.</td></tr>";
        }
        StringBuilder out = new StringBuilder();
        List<FleetLinks.Trace> sorted = new ArrayList<>(links.trace());
        sorted.sort(Comparator.comparing((FleetLinks.Trace t) -> t.breaks().isEmpty()));
        for (FleetLinks.Trace t : sorted) {
            StringBuilder verdict = new StringBuilder();
            if (t.breaks().isEmpty()) {
                verdict.append("<span class=up>goes on</span>");
            }
            if (t.call().breaks() != null) {
                verdict.append("<span class=down>breaks at ").append(esc(t.caller())).append("</span>: ")
                        .append(esc(t.call().breaks().what())).append("<div class=muted>fix: ")
                        .append(esc(FleetLinks.fix(t.call().breaks(), t.caller()))).append("</div>");
            }
            if (t.entry() != null && t.entry().breaks() != null) {
                verdict.append("<span class=down>breaks at ").append(esc(t.callee())).append("</span>: ")
                        .append(esc(t.entry().breaks().what())).append("<div class=muted>fix: ")
                        .append(esc(FleetLinks.fix(t.entry().breaks(), t.callee()))).append("</div>");
            }
            for (FleetLinks.Candidate c : t.candidates()) {
                if (c.breaks()) {
                    verdict.append("<span class=").append(t.breaks().contains("callee") ? "down" : "medium").append(">breaks at ")
                            .append(esc(c.service())).append(" if it goes there</span>: ").append(esc(c.entry().breaks().what()))
                            .append("<div class=muted>fix: ").append(esc(FleetLinks.fix(c.entry().breaks(), c.service()))).append("</div>");
                }
            }
            if (t.note() != null) {
                verdict.append("<div class=muted>").append(esc(t.note())).append("</div>");
            }
            out.append("<tr><td>").append(call(t)).append("</td><td>").append(entries(t)).append("</td><td>").append(verdict).append("</td></tr>\n");
        }
        return out.toString();
    }

    private static String call(FleetLinks.Trace t) {
        return "<b>" + esc(t.caller()) + "</b> <code>" + esc(FleetLinks.target(t.call())) + "</code><div class=muted>"
                + esc(t.call().client()) + " · " + esc(t.call().file() + ":" + t.call().line())
                + (t.call().base() == null ? "" : " · " + esc(t.call().base())) + "</div>";
    }

    /** The callee's entrypoint, or one line per candidate of an ambiguous (or other-host) call. */
    private static String entries(FleetLinks.Trace t) {
        if (t.entry() != null) {
            return "<b>" + esc(t.callee()) + "</b> <code>" + esc(t.entry().label()) + "</code><div class=muted>"
                    + esc(t.entry().file() + ":" + t.entry().line()) + "</div>";
        }
        return t.candidates().stream().map(c -> "<b>" + esc(c.service()) + "</b>? <code>" + esc(c.entry().label())
                + "</code><div class=muted>" + esc(c.entry().file() + ":" + c.entry().line()) + "</div>").collect(Collectors.joining());
    }

    /** #128: calls whose path another service has while their host names a different one: not links. */
    static String otherHostRows(FleetLinks.Result links) {
        if (links == null || links.otherHost().isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<h2>Same path, other host</h2>\n<div class=muted>The path is another service's, "
                + "the host of the base URL names a different one or none of the fleet: not counted as a link. A stale URL, or a "
                + "service outside the fleet.</div><div class='wrap scroll'><table class=fixed>\n<tr><th>Call</th><th>Has the path</th><th>Host</th></tr>\n");
        for (FleetLinks.Trace t : links.otherHost()) {
            out.append("<tr><td>").append(call(t)).append("</td><td>").append(entries(t)).append("</td><td>")
                    .append(esc(t.note())).append("</td></tr>\n");
        }
        return out.append("</table></div>").toString();
    }

    static String metricNameRows(FleetLinks.Result links) {
        if (links == null || links.metrics().isEmpty()) {
            return "<tr><td colspan=3 class=muted>No outcome is counted under different names.</td></tr>";
        }
        StringBuilder out = new StringBuilder();
        for (FleetLinks.MetricNames mn : links.metrics()) {
            out.append("<tr><td>").append(esc(mn.outcome())).append("</td><td>")
                    .append(mn.uses().stream().map(u -> "<code>" + esc(u.meter()) + "</code> " + esc(u.service())).distinct()
                            .collect(Collectors.joining("<br>")))
                    .append("</td><td>").append(mn.uses().stream().map(u -> esc(u.service() + " " + u.file() + ":" + u.line()
                            + " \"" + u.message() + "\" (" + u.how() + ")")).collect(Collectors.joining("<br>")))
                    .append("</td></tr>\n");
        }
        return out.toString();
    }

    /** Meters shared by services (consistent or not) and names that differ only in spelling. */
    public static String meterRows(List<Service> services) {
        Map<String, Map<String, Set<String>>> byName = new TreeMap<>();   // name -> service -> "type [keys]"
        Map<String, Set<String>> similar = new TreeMap<>();                // normalized -> names
        for (Service s : services) {
            for (var m : s.meters()) {
                if (m.source().equals("framework")) {
                    continue;
                }
                byName.computeIfAbsent(m.name(), k -> new TreeMap<>()).computeIfAbsent(s.name(), k -> new TreeSet<>())
                        .add(m.type() + " " + new TreeSet<>(m.tags()));
                similar.computeIfAbsent(normalize(m.name()), k -> new TreeSet<>()).add(m.name());
            }
        }
        StringBuilder out = new StringBuilder();
        int[] n = {0};
        byName.forEach((name, perService) -> {
            if (perService.size() < 2 || n[0] >= 60) {
                return;
            }
            Set<String> shapes = new TreeSet<>();
            perService.values().forEach(shapes::addAll);
            String finding = shapes.size() == 1 ? "<span class=up>consistent</span>"
                    : "<span class=down>differs:</span> " + esc(perService.entrySet().stream()
                    .map(e -> e.getKey() + " " + String.join(" | ", e.getValue())).collect(Collectors.joining("; ")));
            out.append("<tr><td><code>").append(esc(name)).append("</code></td><td>").append(esc(String.join(", ", perService.keySet())))
                    .append("</td><td>").append(finding).append("</td></tr>\n");
            n[0]++;
        });
        similar.values().stream().filter(names -> names.size() > 1).limit(40).forEach(names -> {
            Set<String> where = new TreeSet<>();
            names.forEach(nm -> where.addAll(byName.getOrDefault(nm, Map.of()).keySet()));
            out.append("<tr><td><code>").append(esc(String.join("</code> · <code>", names))).append("</code></td><td>")
                    .append(esc(String.join(", ", where))).append("</td><td><span class=medium>similar names</span>: pick one</td></tr>\n");
        });
        return out.isEmpty() ? "<tr><td colspan=3 class=muted>No meter is shared by two services.</td></tr>" : out.toString();
    }

    /** orders.placed / order_placed / ordersPlaced → "orderplaced". */
    public static String normalize(String name) {
        StringBuilder sb = new StringBuilder();
        for (String w : name.replaceAll("([a-z0-9])([A-Z])", "$1.$2").toLowerCase(Locale.ROOT).split("[._\\-]+")) {
            sb.append(w.length() > 3 && w.endsWith("s") && !w.endsWith("ss") ? w.substring(0, w.length() - 1) : w);
        }
        return sb.toString();
    }

    static String bar(double score) {
        String color = score >= 90 ? "var(--good)" : score >= 70 ? "var(--mid)" : "var(--bad)";
        return "<span class=bar><i style='width:" + Math.max(2, score) + "%;background:" + color + "'></i></span><b>" + score + "</b>";
    }

    static String delta(double d) {
        if (Math.abs(d) < 0.05) {
            return "<span class=muted>±0</span>";
        }
        return d > 0 ? "<span class=up>▲ " + round(d) + "</span>" : "<span class=down>▼ " + round(-d) + "</span>";
    }

    /** #142: a rule id with its plain label; hovering it shows what it finds and how it is fixed. */
    static String rule(String id) {
        RuleHelp.Help h = RuleHelp.of(id);
        return "<span class=rule data-rule='" + esc(id) + "'><code>" + esc(id) + "</code>"
                + (h.label() == null ? "" : " <span class=lbl>" + esc(h.label()) + "</span>") + "</span>";
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;").replace("\"", "&quot;");
    }
}

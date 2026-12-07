package dev.logast.fleet;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The links between the services of a fleet as an inline SVG diagram for fleet.html (#140): one box per service in
 * columns by call depth (callers left), one arrow per caller → callee pair, its line by the weakest doubt of its calls
 * (solid: confirmed or a message, dashed: path only, dotted: ambiguous), red when the trace breaks on the pair.
 */
public final class FleetGraph {
    static final int ROW = 58;
    static final int MAX_BOX_W = 300;
    static final int CHAR_W = 7;
    static final int GAP = 90;
    static final int BOX_H = 34;
    static final int PAD = 20;

    /** One caller → callee pair. {@code match} is the surest of its calls: confirmed (or a message), pathOnly, ambiguous. */
    record Edge(String from, String to, String match, boolean broken, List<String> calls) {
    }

    private FleetGraph() {
    }

    /** The pairs, sorted by caller and callee. Calls to another host are not links and are left out. */
    static List<Edge> edges(FleetLinks.Result links) {
        Map<String, List<String>> calls = new TreeMap<>();
        Map<String, String> match = new HashMap<>();
        Set<String> broken = new HashSet<>();
        if (links != null) {
            for (FleetLinks.Trace t : links.trace()) {
                String line = (t.call().verb() == null ? t.call().kind() : t.call().verb()) + " " + t.call().target()
                        + (t.note() == null ? "" : " (" + t.note() + ")");
                if (t.callee() != null) {
                    boolean breaks = !t.breaks().isEmpty();
                    add(calls, match, broken, t.caller(), t.callee(), t.match() == null ? FleetLinks.CONFIRMED : t.match(),
                            breaks, (breaks ? "breaks: " : "goes on: ") + line);
                }
                for (String callee : new LinkedHashSet<>(t.candidates().stream().map(FleetLinks.Candidate::service).toList())) {
                    boolean breaks = t.breaks().contains("caller") || t.candidates().stream()
                            .anyMatch(c -> c.service().equals(callee) && c.breaks());
                    add(calls, match, broken, t.caller(), callee, FleetLinks.AMBIGUOUS, breaks,
                            (breaks ? "breaks: " : "goes on: ") + line);
                }
            }
        }
        List<Edge> out = new ArrayList<>();
        calls.forEach((key, lines) -> {
            String[] ends = key.split("\u0000");
            out.add(new Edge(ends[0], ends[1], match.get(key), broken.contains(key), lines));
        });
        return out;
    }

    private static void add(Map<String, List<String>> calls, Map<String, String> match, Set<String> broken, String from,
                            String to, String how, boolean breaks, String line) {
        if (from.equals(to)) {
            return;
        }
        String key = from + "\u0000" + to;
        calls.computeIfAbsent(key, k -> new ArrayList<>()).add(line);
        match.merge(key, how, (a, b) -> rank(a) <= rank(b) ? a : b);
        if (breaks) {
            broken.add(key);
        }
    }

    private static int rank(String match) {
        return switch (match) {
            case FleetLinks.CONFIRMED -> 0;
            case FleetLinks.PATH_ONLY -> 1;
            default -> 2;
        };
    }

    /** The column of each service: the longest chain of calls that leads to it, cycles cut where they close. */
    static Map<String, Integer> columns(Collection<String> services, List<Edge> edges) {
        Set<String> nodes = new TreeSet<>(services);
        edges.forEach(e -> {
            nodes.add(e.from());
            nodes.add(e.to());
        });
        Map<String, List<String>> out = new TreeMap<>();
        edges.forEach(e -> out.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to()));
        // depth-first from every node in name order; an edge back into the current path closes a cycle and is ignored
        Map<String, List<String>> in = new HashMap<>();
        Set<String> done = new HashSet<>();
        for (String n : nodes) {
            forward(n, out, new LinkedHashSet<>(), done, in);
        }
        Map<String, Integer> col = new TreeMap<>();
        for (String n : nodes) {
            depth(n, in, col);
        }
        return col;
    }

    private static void forward(String n, Map<String, List<String>> out, Set<String> path, Set<String> done,
                                Map<String, List<String>> in) {
        if (done.contains(n)) {
            return;
        }
        path.add(n);
        for (String to : out.getOrDefault(n, List.of())) {
            if (path.contains(to)) {
                continue;
            }
            in.computeIfAbsent(to, k -> new ArrayList<>()).add(n);
            forward(to, out, path, done, in);
        }
        path.remove(n);
        done.add(n);
    }

    private static int depth(String n, Map<String, List<String>> in, Map<String, Integer> col) {
        Integer known = col.get(n);
        if (known != null) {
            return known;
        }
        int d = 0;
        for (String from : in.getOrDefault(n, List.of())) {
            d = Math.max(d, depth(from, in, col) + 1);
        }
        col.put(n, d);
        return d;
    }

    /**
     * The services of each column, ordered so that arrows cross less: a few sweeps that move each service to the mean
     * position of the services it links to (the barycenter heuristic), names breaking ties.
     */
    static List<List<String>> order(Map<String, Integer> col, List<Edge> edges) {
        int n = col.values().stream().mapToInt(Integer::intValue).max().orElse(0) + 1;
        List<List<String>> cols = new ArrayList<>();
        for (int c = 0; c < n; c++) {
            cols.add(new ArrayList<>());
        }
        new TreeMap<>(col).forEach((name, c) -> cols.get(c).add(name));
        Map<String, List<String>> near = new HashMap<>();
        edges.forEach(e -> {
            near.computeIfAbsent(e.from(), k -> new ArrayList<>()).add(e.to());
            near.computeIfAbsent(e.to(), k -> new ArrayList<>()).add(e.from());
        });
        Map<String, Double> pos = new HashMap<>();
        cols.forEach(c -> place(c, pos));
        // one column at a time, left to right then back, each against its neighbours' current places
        for (int sweep = 0; sweep < 8; sweep++) {
            for (int k = 0; k < n; k++) {
                List<String> c = cols.get(sweep % 2 == 0 ? k : n - 1 - k);
                Map<String, Double> key = new HashMap<>();
                for (String s : c) {
                    key.put(s, near.getOrDefault(s, List.of()).stream().filter(o -> !c.contains(o))
                            .mapToDouble(pos::get).average().orElse(pos.get(s)));
                }
                c.sort(java.util.Comparator.<String>comparingDouble(key::get).thenComparing(java.util.Comparator.naturalOrder()));
                place(c, pos);
            }
        }
        return cols;
    }

    /** Relative places (0 top, 1 bottom), so columns of different heights compare, as they are drawn fanned out. */
    private static void place(List<String> c, Map<String, Double> pos) {
        for (int i = 0; i < c.size(); i++) {
            pos.put(c.get(i), c.size() == 1 ? 0.5 : (double) i / (c.size() - 1));
        }
    }

    private static boolean hasBackEdge(List<Edge> edges, Map<String, int[]> at) {
        return edges.stream().anyMatch(e -> at.get(e.to())[0] <= at.get(e.from())[0]);
    }

    /** The diagram, or a line saying there is nothing to draw. */
    /**
     * #370: a service's connection to a server (a database, a Kafka cluster) in one environment.
     *
     * @param server its id across the fleet ({@code postgres:host:port}, {@code kafka:brokers})
     * @param label  the box's text
     * @param lines  what the edge's tooltip says: the database and tables, the topics, the property that names it
     */
    public record Connection(String service, String server, String label, String kind, List<String> lines) {
    }

    /**
     * #370: the connections to servers per environment (prod first; one entry with key "" when no deployment names
     * an environment), and each server's tooltip.
     */
    public record Connections(Map<String, List<Connection>> byEnv, Map<String, List<String>> servers, Map<String, Note> notes,
                              List<Gap> gaps) {
        public static final Connections NONE = new Connections(Map.of(), Map.of(), Map.of(), List.of());

        public Connections(Map<String, List<Connection>> byEnv, Map<String, List<String>> servers) {
            this(byEnv, servers, Map.of(), List.of());
        }

        public Connections(Map<String, List<Connection>> byEnv, Map<String, List<String>> servers, Map<String, Note> notes) {
            this(byEnv, servers, notes, List.of());
        }

        public Connections {
            notes = notes == null ? Map.of() : Map.copyOf(notes);
            gaps = gaps == null ? List.of() : List.copyOf(gaps);
        }

        /** #393: the same, with what logast could not discover. */
        public Connections withGaps(List<Gap> g) {
            return new Connections(byEnv, servers, notes, g);
        }

        /** #388: the note on a member ({@code service:<name>}) or a server (its id), or null. */
        public Note note(String id) {
            return notes.get(id);
        }

        boolean isEmpty() {
            return byEnv.values().stream().allMatch(List::isEmpty);
        }
    }

    public static String svg(Collection<String> services, FleetLinks.Result links) {
        return svg(services, links, Connections.NONE);
    }

    /**
     * The services' links and, #370, the servers they connect to: one graph per environment with a switcher (the
     * first, prod when there is one, shown), server boxes dashed, their edges blue with the details in the tooltip.
     */
    public static String svg(Collection<String> services, FleetLinks.Result links, Connections connections) {
        List<Edge> trace = edges(links);
        StringBuilder out = new StringBuilder();
        Set<String> linked = new TreeSet<>();
        trace.forEach(e -> {
            linked.add(e.from());
            linked.add(e.to());
        });
        if (connections == null || connections.isEmpty()) {
            if (trace.isEmpty()) {
                return "<p class=muted>No call reaches an entrypoint of another service: nothing to draw.</p>";
            }
            out.append(graph(trace, Map.of(), ""));
        } else {
            List<String> envs = new ArrayList<>(connections.byEnv().keySet());
            boolean switcher = envs.size() > 1 || !envs.getFirst().isEmpty();
            if (switcher) {
                out.append("<div class=envs>Environment: <select class=env-pick aria-label='Environment'>");
                for (String env : envs) {
                    out.append("<option value='").append(esc(env)).append("'>").append(esc(env.isEmpty() ? "every" : env)).append("</option>");
                }
                out.append("</select></div>\n");
            }
            for (int i = 0; i < envs.size(); i++) {
                String env = envs.get(i);
                // #370: a service's servers are tags on its box and a list beside the diagram, not lines: one database
                // every service uses would draw a line from each, and hide the calls between them
                Map<String, Map<String, Tag>> tags = new TreeMap<>();
                Map<String, Set<String>> members = new TreeMap<>();
                Map<String, String> labels = new TreeMap<>();
                for (Connection c : connections.byEnv().get(env)) {
                    tags.computeIfAbsent(c.service(), k -> new TreeMap<>())
                            .computeIfAbsent(c.server(), k -> new Tag(c.server(), c.kind(), named(connections, c), new ArrayList<>()))
                            .lines().addAll(c.lines());
                    members.computeIfAbsent(c.server(), k -> new TreeSet<>()).add(c.service());
                    FleetGraph.Note note = connections.note(c.server());   // #388: the name people gave it
                    labels.put(c.server(), note != null && note.name() != null ? note.name() : c.label());
                    linked.add(c.service());
                }
                out.append("<div class=env-view data-env='").append(esc(env)).append("'").append(i == 0 ? "" : " hidden").append(">\n")
                        .append(trace.isEmpty() && tags.isEmpty() ? "<p class=muted>Nothing to draw in this environment.</p>" : graph(trace, tags, "-" + i))
                        .append(serverList(labels, members, connections.servers(), connections))
                        .append("</div>\n");
            }
        }
        out.append("<div class=hidden-boxes hidden>Hidden: <span class=names></span> <button type=button class=show-all>show all</button></div>\n");
        out.append(LEGEND);
        List<String> alone = new TreeSet<>(services).stream().filter(n -> !linked.contains(n)).toList();
        if (!alone.isEmpty()) {
            out.append("<div class=muted>No link to or from another service: ").append(esc(String.join(", ", alone)))
                    .append("</div>\n");
        }
        out.append(SCRIPT);
        return out.toString();
    }

    /**
     * #393: what logast could not discover about a member, as {@code logast gap} lists it: its id ({@code database:svc}),
     * kind, the member it belongs to, what is missing, and the facts that show it (with why, #390).
     */
    public record Gap(String id, String kind, String member, String summary, List<String> evidence) {
        public Gap {
            evidence = evidence == null ? List.of() : List.copyOf(evidence);
        }
    }

    /** #388: what knowledge.yml says of a service or a server. */
    public record Note(String name, String owner, String description, boolean external, Map<String, String> links) {
        public Note {
            links = links == null ? Map.of() : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(links));
        }
    }

    /** #370: a server a service connects to, as a tag on its box: what the tag's tooltip says comes from {@code lines}. */
    record Tag(String server, String kind, String label, List<String> lines) {
    }

    /** #370: the kind a tag shows ("postgres", "kafka"), a server whose address is hidden or unknown marked so. */
    private static String tagText(String kind, int n) {
        return kind + (n > 1 ? " ×" + n : "");
    }

    /** One graph: services in columns by depth, the calls between them; each service's servers ({@code tags}) on its box. */
    private static String graph(List<Edge> edges, Map<String, Map<String, Tag>> tags, String id) {
        Set<String> linked = new TreeSet<>(tags.keySet());
        edges.forEach(e -> {
            linked.add(e.from());
            linked.add(e.to());
        });
        Map<String, Integer> col = new TreeMap<>(columns(linked, edges));
        List<List<String>> cols = order(col, edges);
        int rows = cols.stream().mapToInt(List::size).max().orElse(1);
        boolean tagged = !tags.isEmpty();
        int boxH = tagged ? BOX_H + 16 : BOX_H;
        int row = tagged ? ROW + 16 : ROW;
        Map<String, List<Map.Entry<String, List<Tag>>>> groups = new TreeMap<>();   // service → kind → its servers
        tags.forEach((svc, byServer) -> {
            Map<String, List<Tag>> byKind = new java.util.LinkedHashMap<>();
            byServer.values().forEach(t -> byKind.computeIfAbsent(t.kind(), k -> new ArrayList<>()).add(t));
            groups.put(svc, new ArrayList<>(byKind.entrySet()));
        });
        int longest = linked.stream().mapToInt(n -> Math.max(n.length(), groups.getOrDefault(n, List.of()).stream()
                .mapToInt(g -> tagText(g.getKey(), g.getValue().size()).length() + 3).sum())).max().orElse(10);
        int boxW = Math.max(120, Math.min(MAX_BOX_W, longest * CHAR_W + 30));
        int chars = (boxW - 30) / CHAR_W;
        int colW = boxW + GAP;
        Map<String, int[]> at = new HashMap<>();
        for (int c = 0; c < cols.size(); c++) {
            List<String> names = cols.get(c);
            // fanned out: a shorter column spreads over the height of the tallest, one service sits in the middle
            double step = names.size() == 1 ? 0 : (double) (rows - 1) * row / (names.size() - 1);
            int top = names.size() == 1 ? PAD + (rows - 1) * row / 2 : PAD;
            for (int i = 0; i < names.size(); i++) {
                at.put(names.get(i), new int[]{PAD + c * colW, (int) Math.round(top + i * step)});
            }
        }
        int width = PAD * 2 + Math.max(0, cols.size() - 1) * colW + boxW;
        int height = PAD * 2 + (rows - 1) * row + boxH + (hasBackEdge(edges, at) ? row : 0);
        StringBuilder svg = new StringBuilder();
        svg.append("<div class=wrap><svg class=graph width=").append(width).append(" height=").append(height)
                .append(" viewBox='0 0 ").append(width).append(' ').append(height)
                .append("' role=img aria-label='Connections between services'>\n<defs>")
                .append(marker("arrow" + id, "var(--muted)")).append(marker("arrow-bad" + id, "var(--bad)")).append("</defs>\n");
        for (Edge e : edges) {
            int[] a = at.get(e.from());
            int[] b = at.get(e.to());
            double x1 = a[0] + boxW;
            double y1 = a[1] + boxH / 2.0;
            double x2 = b[0];
            double y2 = b[1] + boxH / 2.0;
            String d;
            if (x2 > x1) {
                double mid = (x1 + x2) / 2;
                d = "M" + x1 + " " + y1 + " C" + mid + " " + y1 + " " + mid + " " + y2 + " " + (x2 - 2) + " " + y2;
            } else {
                // a call back to an earlier column (a cycle): loop below the boxes
                double low = Math.max(a[1], b[1]) + boxH + row / 2.0;
                d = "M" + x1 + " " + y1 + " C" + (x1 + 60) + " " + low + " " + (x2 - 60) + " " + low + " " + (x2 - 2) + " " + y2;
            }
            String title = e.from() + " → " + e.to() + ": " + summary(e) + "\n" + String.join("\n", e.calls());
            svg.append("<path class='edge ").append(e.match()).append(e.broken() ? " broken" : "").append("' data-from='")
                    .append(esc(e.from())).append("' data-to='").append(esc(e.to())).append("' d='").append(d)
                    .append("' marker-end='url(#").append(e.broken() ? "arrow-bad" : "arrow").append(id)
                    .append(")'><title>").append(esc(title)).append("</title></path>\n");
        }
        for (Map.Entry<String, int[]> n : new TreeMap<>(at).entrySet()) {
            String name = n.getKey();
            int[] p = n.getValue();
            String shown = name.length() > chars ? name.substring(0, chars - 1) + "…" : name;
            List<Map.Entry<String, List<Tag>>> mine = groups.getOrDefault(name, List.of());
            List<String> servers = mine.stream().flatMap(g -> g.getValue().stream()).map(Tag::server).toList();
            svg.append("<g class='node' data-name='").append(esc(name)).append("' data-servers='").append(esc(String.join("|", servers)))
                    .append("'><title>").append(esc(name)).append("</title><rect x=").append(p[0]).append(" y=").append(p[1])
                    .append(" width=").append(boxW).append(" height=").append(boxH).append(" rx=6></rect><text x=")
                    .append(p[0] + boxW / 2).append(" y=").append(p[1] + (tagged ? 15 : boxH / 2 + 4)).append(">").append(esc(shown))
                    .append("</text>");
            if (!mine.isEmpty()) {
                svg.append("<text class=tags x=").append(p[0] + boxW / 2).append(" y=").append(p[1] + boxH - 10).append(">");
                for (int i = 0; i < mine.size(); i++) {
                    var g = mine.get(i);
                    if (i > 0) {
                        svg.append("<tspan class=sep> · </tspan>");
                    }
                    List<String> tip = new ArrayList<>();
                    g.getValue().forEach(t -> {
                        tip.add(t.label());
                        new LinkedHashSet<>(t.lines()).forEach(l -> tip.add("  " + l));
                    });
                    svg.append("<tspan class='tag ").append(esc(g.getKey())).append("' data-servers='")
                            .append(esc(String.join("|", g.getValue().stream().map(Tag::server).toList()))).append("'>")
                            .append(esc(tagText(g.getKey(), g.getValue().size()))).append("<title>").append(esc(String.join("\n", tip)))
                            .append("</title></tspan>");
                }
                svg.append("</text>");
            }
            svg.append("<text class=hide x=").append(p[0] + boxW - 9).append(" y=").append(p[1] + 12)
                    .append("><title>hide this box</title>×</text></g>\n");
        }
        return svg.append("</svg></div>\n").toString();
    }

    /** #370: the servers of one environment beside the diagram: each with its address and the services that use it. */
    /** #388: a server's label, with the name knowledge.yml gives it in front. */
    private static String named(Connections connections, Connection c) {
        Note note = connections.note(c.server());
        return note != null && note.name() != null ? note.name() + " (" + c.label() + ")" : c.label();
    }

    private static String serverList(Map<String, String> labels, Map<String, Set<String>> members, Map<String, List<String>> info,
                                     Connections connections) {
        if (labels.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("<div class=servers><h4>Servers (").append(labels.size())
                .append(")</h4><p class=muted>Click one to light up the services that use it.</p><ul>");
        List<String> ids = new ArrayList<>(labels.keySet());
        ids.sort(java.util.Comparator.<String>comparingInt(k -> -members.get(k).size()).thenComparing(labels::get));
        for (String server : ids) {
            List<String> lines = info.getOrDefault(server, List.of());
            String address = lines.size() > 1 ? lines.get(1) : "";
            Set<String> users = members.get(server);
            out.append("<li data-servers='").append(esc(server)).append("' title='").append(esc(String.join("\n", lines)))
                    .append("'><b>").append(esc(labels.get(server))).append("</b>")
                    .append(connections.note(server) != null && connections.note(server).external() ? " <span class=ext>external</span>" : "")
                    .append(" <span class=muted>").append(users.size())
                    .append(users.size() == 1 ? " service" : " services").append("</span><div class=muted>").append(esc(address))
                    .append("</div><div class=users>").append(esc(String.join(", ", users))).append("</div></li>");
        }
        return out.append("</ul></div>\n").toString();
    }

    /**
     * Clicking a box shows only its links (again: all) and opens its breakdown; its × hides it (and its lines) in every
     * environment until "show all". A server tag or a server in the list lights up the services that use it. The switcher
     * shows one environment.
     */
    static final String SCRIPT = """
            <script>
            (function () {
              var hidden = {};
              function each(sel, root, f) { Array.prototype.forEach.call((root || document).querySelectorAll(sel), f); }
              function ids(el) { return (el.dataset.servers || '').split('|').filter(function (x) { return x; }); }
              function applyHidden() {
                each('svg.graph .node', null, function (n) { n.classList.toggle('gone', !!hidden[n.dataset.name]); });
                each('svg.graph .edge', null, function (e) { e.classList.toggle('gone', !!(hidden[e.dataset.from] || hidden[e.dataset.to])); });
                var names = Object.keys(hidden).sort(), bar = document.querySelector('.hidden-boxes');
                if (bar) { bar.hidden = !names.length; bar.querySelector('.names').textContent = names.join(', '); }
              }
              function clear(svg) {
                svg.dataset.focus = '';
                svg.classList.remove('focus');
                each('.on', svg, function (x) { x.classList.remove('on'); });
                var view = svg.closest('.env-view');
                if (view) each('.servers li.on', view, function (x) { x.classList.remove('on'); });
              }
              function lightServers(svg, wanted, key) {
                var on = svg.dataset.focus !== key;
                clear(svg);
                if (!on) return false;
                svg.dataset.focus = key;
                svg.classList.add('focus');
                function hit(el) { return ids(el).some(function (i) { return wanted.indexOf(i) >= 0; }); }
                each('.node', svg, function (n) { if (hit(n)) n.classList.add('on'); });
                each('.tag', svg, function (t) { if (hit(t)) t.classList.add('on'); });
                var view = svg.closest('.env-view');
                if (view) each('.servers li', view, function (li) { if (hit(li)) li.classList.add('on'); });
                return true;
              }
              each('svg.graph .node', null, function (n) {
                n.addEventListener('click', function (ev) {
                  var svg = n.closest('svg'), name = n.dataset.name;
                  if (ev.target.closest('.hide')) { hidden[name] = true; applyHidden(); return; }
                  var tag = ev.target.closest('.tag');
                  if (tag) { lightServers(svg, ids(tag), 'servers:' + tag.dataset.servers); return; }
                  var on = svg.dataset.focus !== name;
                  clear(svg);
                  if (!on) return;
                  svg.dataset.focus = name;
                  svg.classList.add('focus');
                  each('.edge', svg, function (e) { e.classList.toggle('on', e.dataset.from === name || e.dataset.to === name); });
                  each('.node', svg, function (m) {
                    var near = m === n || Array.prototype.some.call(svg.querySelectorAll('.edge.on'), function (e) {
                      return e.dataset.from === m.dataset.name || e.dataset.to === m.dataset.name;
                    });
                    m.classList.toggle('on', near);
                  });
                  if (window.openService) openService(name);
                });
              });
              each('.servers li', null, function (li) {
                li.addEventListener('click', function () {
                  var svg = li.closest('.env-view').querySelector('svg.graph');
                  if (svg) lightServers(svg, ids(li), 'servers:' + li.dataset.servers);
                  if (window.openServer) openServer(li.dataset.servers);
                });
              });
              each('.hidden-boxes .show-all', null, function (b) { b.addEventListener('click', function () { hidden = {}; applyHidden(); }); });
              each('select.env-pick', null, function (s) {
                s.addEventListener('change', function () {
                  each('.env-view', null, function (v) { v.hidden = v.dataset.env !== s.value; });
                });
              });
            })();
            </script>
            """;

    /** What the lines mean, each next to a sample of itself (#140: "path only" alone said nothing). */
    static final String LEGEND = """
            <div class=legend>
            <div><svg width=44 height=10><line x1=0 y1=5 x2=44 y2=5 class='edge confirmed'/></svg><span><b>sure</b>: the call's
              URL names this service (its host is the service's name), or it is a message to a topic or queue the service listens to</span></div>
            <div><svg width=44 height=10><line x1=0 y1=5 x2=44 y2=5 class='edge pathOnly'/></svg><span><b>likely</b>: the URL's
              host is not in the code (it comes from config logast could not read), but only this service has an endpoint
              with that URL path and method; or both sides name a topic by the same property, whose value logast can't
              see</span></div>
            <div><svg width=44 height=10><line x1=0 y1=5 x2=44 y2=5 class='edge ambiguous'/></svg><span><b>unsure</b>: several
              services have an endpoint with that URL path and the host doesn't decide: an arrow to each</span></div>
            <div><svg width=44 height=10><line x1=0 y1=5 x2=44 y2=5 class='edge confirmed broken'/></svg><span><b>red</b>: on
              at least one of these calls the trace id is lost, so the two services' logs of one request can't be joined
              (hover the arrow: which calls, and the Trace table below: which side to fix)</span></div>
            <div><span class=tag-sample>postgres · kafka</span><span><b>tags</b>: the servers the service connects to (a
              database, a Kafka cluster, an SFTP server), as its deployment in the chosen environment sets them; hover a tag
              for the address, the database and tables, or the property that names it; click it, or a server in the list,
              to light up every service that uses it</span></div>
            <div class=muted>Arrows point from the calling service to the called one. Hover an arrow for its calls; click a
              service for its breakdown and only its links (click again to show all); its × hides the box.</div>
            </div>
            """;

    /** The page's styles for the diagram. */
    public static final String CSS = """
            svg.graph{display:block;font:12px system-ui,sans-serif}
            svg.graph .node rect{fill:var(--card);stroke:var(--fg);stroke-width:1.2}svg.graph .node{cursor:pointer}
            svg.graph .node text{fill:var(--fg);text-anchor:middle}
            svg.graph .edge{fill:none;stroke:var(--muted);stroke-width:1.6}svg.graph .edge:hover{stroke-width:3.5}
            svg.graph .edge.pathOnly{stroke-dasharray:6 4}svg.graph .edge.ambiguous{stroke-dasharray:2 4}
            svg.graph .edge.broken{stroke:var(--bad)}
            :root{--data:#3f7cb5}@media (prefers-color-scheme:dark){:root{--data:#7fb0de}}
            svg.graph .node text.tags{font-size:10.5px}svg.graph .tag{fill:var(--data)}svg.graph .tag:hover{text-decoration:underline}
            svg.graph .sep{fill:var(--muted)}svg.graph .tag.on{font-weight:700}
            svg.graph .node text.hide{fill:var(--muted);font-size:14px;opacity:0}svg.graph .node:hover text.hide{opacity:1}
            svg.graph .gone{display:none}.envs{font-size:13px;margin:4px 0 8px}
            svg.graph.focus .edge:not(.on),svg.graph.focus .node:not(.on){opacity:.15}
            .env-view{display:flex;gap:18px;align-items:flex-start}.env-view[hidden]{display:none}.env-view>.wrap{flex:1;min-width:0}
            .servers{flex:none;width:300px;max-height:640px;overflow:auto;font-size:12px}.servers h4{margin:0 0 2px}
            .servers p{margin:0 0 6px}.servers ul{list-style:none;margin:0;padding:0}
            .servers li{padding:6px 8px;border-bottom:1px solid var(--line);cursor:pointer;overflow-wrap:anywhere}
            .servers li:hover{background:var(--card)}.servers li.on{background:var(--card);box-shadow:inset 3px 0 0 var(--data)}
            .servers .users{margin-top:2px}.hidden-boxes{font-size:12px;margin:6px 0}
            .legend{font-size:12px;margin-top:8px}.legend>div{display:flex;gap:10px;align-items:baseline;margin:3px 0}
            .legend svg{flex:none}.legend .edge{fill:none;stroke:var(--muted);stroke-width:2}
            .legend .tag-sample{flex:none;color:var(--data);font-size:11px;white-space:nowrap}
            .legend .edge.pathOnly{stroke-dasharray:6 4}.legend .edge.ambiguous{stroke-dasharray:2 4}.legend .edge.broken{stroke:var(--bad)}
            """;

    /** "the trace breaks on 2 of 3 calls", "the trace goes on (2 calls)". */
    private static String summary(Edge e) {
        long breaks = e.calls().stream().filter(c -> c.startsWith("breaks: ")).count();
        int n = e.calls().size();
        return breaks > 0 ? "the trace breaks on " + breaks + " of " + n + (n == 1 ? " call" : " calls")
                : "the trace goes on (" + n + (n == 1 ? " call)" : " calls)");
    }

    private static String marker(String id, String color) {
        return "<marker id=" + id + " viewBox='0 0 10 10' refX=9 refY=5 markerWidth=7 markerHeight=7 orient=auto-start-reverse>"
                + "<path d='M0 0L10 5L0 10z' style='fill:" + color + "'></path></marker>";
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;").replace("\"", "&quot;");
    }
}

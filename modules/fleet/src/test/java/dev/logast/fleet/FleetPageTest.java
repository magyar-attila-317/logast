package dev.logast.fleet;

import dev.logast.export.ServiceSurface;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #389: fleet.html in views, what the fleet is first; #388: the notes of knowledge.yml on services and servers. */
class FleetPageTest {

    static FleetReport.Service service(String name, double score, Map<String, Integer> sev, Map<String, Integer> rules,
                                       Map<String, Double> packs, ServiceSurface surface) {
        return new FleetReport.Service(name, null, 40, 6, sev, rules, packs, score, List.of(), List.of(), 80.0, surface);
    }

    /** A sample fleet: orders calls billing over HTTP (the trace breaks at orders), billing publishes to shipping. */
    static String samplePage() {
        return samplePage(null);
    }

    static String samplePage(FleetReport.Snapshot previous) {
        ServiceSurface.Break lost = new ServiceSurface.Break("RestTemplate built with new", "REST_TEMPLATE_UNTRACED", null, "build it from the RestTemplateBuilder");
        FleetReport.Service orders = service("orders", 62.5, Map.of("high", 3, "medium", 4), Map.of("REST_TEMPLATE_UNTRACED", 1, "SWALLOWED_EXCEPTION", 3),
                Map.of("logging", 70.0, "tracing", 55.0, "metrics", 100.0),
                new ServiceSurface(List.of(new ServiceSurface.Call("http", "POST", "/invoices", "http://billing", "RestTemplate", "Client.bill", "Client.java", 12, lost)),
                        List.of(), List.of(), null));
        FleetReport.Service billing = service("billing", 93.0, Map.of("low", 2), Map.of("MDC_NOT_SCOPED", 2), Map.of("logging", 93.0, "tracing", 100.0, "metrics", 100.0),
                new ServiceSurface(List.of(new ServiceSurface.Call("kafka", null, "invoice-created", null, "KafkaTemplate", "Out.send", "Out.java", 4, null)),
                        List.of(new ServiceSurface.Entry("http", "POST", "/invoices", "POST /invoices", "Api.create", "Api.java", 9, null)), List.of(), null));
        FleetReport.Service shipping = service("shipping", 100.0, Map.of(), Map.of(), Map.of("logging", 100.0, "tracing", 100.0, "metrics", 100.0),
                new ServiceSurface(List.of(), List.of(new ServiceSurface.Entry("kafka", null, "invoice-created", "invoice-created", "In.on", "In.java", 3, null)),
                        List.of(), null));
        List<FleetReport.Service> all = List.of(orders, billing, shipping);
        Map<String, List<FleetGraph.Connection>> byEnv = new LinkedHashMap<>();
        byEnv.put("prod", List.of(
                new FleetGraph.Connection("orders", "postgres:pg-main.example.net:5432", "postgres pg-main.example.net:5432", "postgres", List.of("database: orders", "writes: orders.order")),
                new FleetGraph.Connection("billing", "postgres:pg-main.example.net:5432", "postgres pg-main.example.net:5432", "postgres", List.of("database: billing")),
                new FleetGraph.Connection("billing", "kafka:k1.example.net:9092,k2.example.net:9092", "kafka k1.example.net:9092 +1", "kafka", List.of("publishes: invoice-created")),
                new FleetGraph.Connection("shipping", "kafka:k1.example.net:9092,k2.example.net:9092", "kafka k1.example.net:9092 +1", "kafka", List.of("consumes: invoice-created"))));
        Map<String, List<String>> servers = Map.of(
                "postgres:pg-main.example.net:5432", List.of("postgres pg-main.example.net:5432", "address: pg-main.example.net:5432"),
                "kafka:k1.example.net:9092,k2.example.net:9092", List.of("kafka k1.example.net:9092 +1", "brokers: k1.example.net:9092,k2.example.net:9092"));
        Map<String, FleetGraph.Note> notes = Map.of(
                "service:billing", new FleetGraph.Note("Billing", "team-payments", "Bills orders at month end.", false,
                        new LinkedHashMap<>(Map.of("design", "https://wiki.example.com/billing", "bad", "javascript:alert(1)"))),
                "kafka:k1.example.net:9092,k2.example.net:9092", new FleetGraph.Note("Shared Kafka", "platform team", null, true, Map.of()));
        FleetReport.Snapshot now = new FleetReport.Snapshot("2026-12-07T21:00:00Z", all, FleetLinks.of(all));
        return FleetPage.html(now, previous, List.of(), List.of("Close 1 trace break between services: `logast apply .` in orders"),
                new FleetGraph.Connections(byEnv, servers, notes).withGaps(List.of(new FleetGraph.Gap("kafka:shipping", "kafka", "shipping",
                        "publishes or consumes 1 Kafka topic(s), but no broker address is known for it",
                        List.of("topics: invoice-created", "why: spring.kafka.bootstrap-servers has no value in the configuration")))));
    }

    @Test
    void theFleetComesFirstWithWhatPeopleWroteAboutIt() throws IOException {
        String html = samplePage();
        Path out = Path.of("build/fleet-page/fleet.html");   // to look at by hand
        Files.createDirectories(out.getParent());
        Files.writeString(out, html);

        assertThat(html.indexOf("<section class=view id=view-fleet")).as("the fleet first, then its state")
                .isLessThan(html.indexOf("<section class=view id=view-state"));
        assertThat(html).contains("<a href='#fleet' data-view='fleet' role=tab>Fleet</a>", "<a href='#packs' data-view='packs' role=tab>Packs</a>");
        // #388: the service card shows its name, owner, description and links
        assertThat(html).contains("<article class='card svc' tabindex=0 data-name='billing'", "<h3>Billing</h3>", "<div class=id>billing</div>",
                "<p class=desc>Bills orders at month end.</p>", "<span class=owner>team-payments</span>",
                "<a href='https://wiki.example.com/billing' target=_blank rel=noopener>design</a>");
        assertThat(html).as("a link that is no web page is not clickable").doesNotContain("href='javascript:")
                .contains("<span title='javascript:alert(1)'>bad</span>");
        // the server card: its name, kind, external, and the services that use it
        assertThat(html).contains("<h3>Shared Kafka</h3><span class='kind k-kafka'>kafka</span><span class=ext>external</span>",
                "<div class=id>k1.example.net:9092,k2.example.net:9092</div>",
                "<button type=button class=chip data-open='billing'>billing</button><button type=button class=chip data-open='shipping'>shipping</button>");
        assertThat(html).as("the diagram's server list and tag tooltip by the name").contains("<b>Shared Kafka</b> <span class=ext>external</span>",
                "<title>Shared Kafka (kafka k1.example.net:9092 +1)");
        // the state: what to fix, in words, the trace break first
        assertThat(html).contains("<li>Trace lost on 1 call to billing: the two sides&#39; logs of one request can&#39;t be joined</li>",
                "<span class=down>3 high to fix first</span>", "<span class=up>at the standard</span>");
        // packs: a cell per service and pack, opening the service at that pack
        assertThat(html).contains("<td class='num cell bad' data-name='orders' data-pack='tracing'>55.0</td>");
        assertThat(html).as("the side panel's data").contains("\"display\":\"Billing\"", "\"rulePacks\":{", "\"toFix\":[");
        assertThat(html).contains("<h2>Connections</h2>", "<div class=servers>", "<h2>Trace across services</h2>");
        // #393: the gaps: a view, a count in the header, the command that reports one
        assertThat(html).contains("<a href='#gaps' data-view='gaps' role=tab>Gaps</a>",
                "<a class=stat href='#gaps' title='What logast could not discover'><b class=mid>1</b><span>gap</span></a>",
                "<article class='card gap' tabindex=0 data-name='shipping'",
                "<li>spring.kafka.bootstrap-servers has no value in the configuration</li>",
                "<pre class=cmd>logast gap . kafka:shipping --issue</pre>", "\"gaps\":[{\"id\":\"kafka:shipping\"");
    }

    /** #394: what changed since the last earlier report: services, links, trace breaks, servers, scores. */
    @Test
    void theChangesSinceTheLastEarlierReport() {
        FleetReport.Service orders = service("orders", 70.0, Map.of(), Map.of(), Map.of(), new ServiceSurface(List.of(), List.of(), List.of(), null));
        FleetReport.Service billing = service("billing", 93.0, Map.of(), Map.of(), Map.of(), new ServiceSurface(List.of(), List.of(), List.of(), null));
        FleetReport.Service legacy = service("legacy", 50.0, Map.of(), Map.of(), Map.of(), new ServiceSurface(List.of(), List.of(), List.of(), null));
        FleetReport.Snapshot previous = new FleetReport.Snapshot("2026-12-06T08:00:00Z", List.of(orders, billing, legacy),
                FleetLinks.of(List.of(orders, billing, legacy)), Map.of("orders", List.of("prod: postgres:pg-old.example.net:5432")));
        String html = samplePage(previous);
        assertThat(html).contains("<a href='#changes' data-view='changes' role=tab>Changes</a>", "Since 2026-12-06 08:00:00 UTC",
                "<li class=up data-search='service shipping'><b>+</b> service shipping</li>",
                "<li class=down data-search='service legacy (gone)'><b>−</b> service legacy (gone)</li>",
                "<b>+</b> link orders → billing</li>",
                "<b>+</b> orders connects to prod: postgres:pg-main.example.net:5432</li>",
                "<b>−</b> orders connects to prod: postgres:pg-old.example.net:5432 (gone)</li>",
                "<b>−</b> orders: score 70 → 62.5</li>");
        assertThat(samplePage(null)).contains("No earlier report to compare with");
    }

    /** #395: if a service is down, its callers fail and its consumers get nothing, step by step; a server: its users first. */
    @Test
    void whatIsAffectedIfAServiceOrAServerIsDown() {
        String html = samplePage();
        assertThat(html).contains("\"impact\":[{\"name\":\"orders\",\"step\":1,\"via\":\"calls billing: POST /invoices\"},"
                + "{\"name\":\"shipping\",\"step\":1,\"via\":\"consumes topic invoice-created from billing\"}]");
        assertThat(html).as("the Kafka cluster: its users, then who calls them")
                .contains("\"impact\":[{\"name\":\"billing\",\"step\":1,\"via\":\"connects to it\"},{\"name\":\"shipping\",\"step\":1,"
                        + "\"via\":\"connects to it\"},{\"name\":\"orders\",\"step\":2,\"via\":\"calls billing: POST /invoices\"}]");
    }

    /** #396: the state by team, by the owners knowledge.yml gives; services without one in their own group. */
    @Test
    void theStateByTeamComesFromTheOwners() {
        String html = samplePage();
        assertThat(html).contains("<h2>By team</h2>",
                "<td><b>team-payments</b></td><td class=num>1</td><td class=num>0</td><td class=num>0</td><td class=num><span class=good>93</span></td>"
                        + "<td><button type=button class=chip data-open='billing'>Billing</button> </td>",
                "<td><b><span class=muted>no owner</span></b><div class=muted>add <code>owner:</code> to these in kb/knowledge.yml</div></td>"
                        + "<td class=num>2</td><td class=num><span class=down>3</span></td><td class=num><span class=down>1</span></td>");
        assertThat(html.indexOf("<h2>By team</h2>")).isLessThan(html.indexOf("<h2>Services (lowest score first)</h2>"));
    }
}

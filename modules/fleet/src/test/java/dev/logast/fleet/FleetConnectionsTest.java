package dev.logast.fleet;

import dev.logast.fleet.FleetGraph;
import dev.logast.fleet.FleetLinks;
import dev.logast.fleet.FleetReport;
import dev.logast.export.ServiceSurface;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #370: the Connections graph's servers: per environment, with what goes over each line. */
class FleetConnectionsTest {
    @TempDir
    Path tmp;

    /** A server is a tag on its services' boxes and an entry in the list beside the diagram: no box, no line. */
    @Test
    void serversAreTagsOnTheirServicesNotBoxes() {
        FleetReport.Service a = new FleetReport.Service("a", null, 1, 0, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(new ServiceSurface.Call("kafka", null, "t1", null, "KafkaTemplate", "A.send", "A.java", 3, null)), List.of(), List.of(), null));
        FleetReport.Service b = new FleetReport.Service("b", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(new ServiceSurface.Call("kafka", null, "t2", null, "KafkaTemplate", "B.send", "B.java", 3, null)),
                        List.of(new ServiceSurface.Entry("kafka", null, "t1", "t1", "B.on", "B.java", 2, null)), List.of(), null));
        FleetReport.Service c = new FleetReport.Service("c", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(), List.of(new ServiceSurface.Entry("kafka", null, "t2", "t2", "C.on", "C.java", 2, null)), List.of(), null));
        FleetGraph.Connections conns = new FleetGraph.Connections(Map.of("", List.of(new FleetGraph.Connection("a", "postgres:db:5432", "postgres db:5432", "postgres", List.of("database: a")))),
                Map.of());
        String html = FleetGraph.svg(List.of("a", "b", "c"), FleetLinks.of(List.of(a, b, c)), conns);
        java.util.regex.Matcher box = java.util.regex.Pattern.compile("data-name='([^']+)'[^>]*><title>[^<]*</title><rect x=(\\d+)").matcher(html);
        Map<String, Integer> x = new java.util.HashMap<>();
        while (box.find()) {
            x.put(box.group(1), Integer.parseInt(box.group(2)));
        }
        assertThat(x).containsOnlyKeys("a", "b", "c");
        assertThat(x.get("a")).isLessThan(x.get("b"));
        assertThat(html).contains("data-name='a' data-servers='postgres:db:5432'", "<tspan class='tag postgres' data-servers='postgres:db:5432'>postgres<title>",
                        "<li data-servers='postgres:db:5432'", "<b>postgres db:5432</b> <span class=muted>1 service</span>")
                .doesNotContain("class='edge data'", "node server");
    }

    @Test
    void eachEnvironmentShowsTheServersItsDeploymentsName() throws IOException {
        Path kb = Files.createDirectories(tmp.resolve("kb/finance"));
        Files.writeString(kb.resolve("repo.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"finance"}}
                {"node":{"id":"service:finance","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://${DB_HOST:localhost}/finance"},"spring.kafka.bootstrap-servers":{"base":"${KAFKA_BROKERS}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:finance:GET /reports","kind":"reads","to":"table:finance.report","provenance":"extracted","evidence":{"file":"ReportRepository.java","line":3}}}
                {"edge":{"from":"job:finance:Summary#run","kind":"writes","to":"table:finance.summary","provenance":"extracted","evidence":{"file":"SummaryRepository.java","line":5}}}
                """);
        Files.writeString(kb.resolve("repo.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"finance"}}
                {"node":{"id":"deployment:finance","kind":"deployment","env":"prod","attrs":{"env":{"DB_HOST":"pg-prod","KAFKA_BROKERS":"k1:9093,k2:9093","REPORT_TOPIC":"prod.report"}},"evidence":{"file":"helm-values/prod.yml"}}}
                {"node":{"id":"deployment:finance","kind":"deployment","env":"ppe","attrs":{"env":{"DB_HOST":"pg-ppe","KAFKA_BROKERS":"k-ppe:9093","REPORT_TOPIC":"ppe.report"}},"evidence":{"file":"helm-values/ppe.yml"}}}
                """);
        FleetReport.Service finance = new FleetReport.Service("finance", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(new ServiceSurface.Call("kafka", null, "${REPORT_TOPIC:report}", null, "KafkaTemplate", "Publisher.send", "P.java", 9, null)),
                        List.of(new ServiceSurface.Entry("kafka", null, "split(,):${READY_TOPICS:a.ready,b.ready}", "ready", "Consumer.on", "C.java", 4, null)),
                        List.of(), null));
        FleetReport.Service ledger = new FleetReport.Service("ledger", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(), List.of(), List.of(), null));

        FleetGraph.Connections c = FleetConnections.of(tmp, List.of(finance, ledger));
        assertThat(c.byEnv()).containsOnlyKeys("prod", "ppe");
        assertThat(c.byEnv().get("prod")).extracting(x -> x.service() + " -> " + x.server() + ": " + x.lines()).containsExactlyInAnyOrder(
                "finance -> postgres:pg-prod:5432: [database: finance, reads: finance.report, writes: finance.summary, from spring.datasource.url (deployment:finance, prod)]",
                "finance -> kafka:k1:9093,k2:9093: [publishes: prod.report, consumes: a.ready, b.ready, from spring.kafka.bootstrap-servers (deployment:finance, prod)]");
        assertThat(c.byEnv().get("ppe")).extracting(FleetGraph.Connection::server).containsExactlyInAnyOrder("postgres:pg-ppe:5432", "kafka:k-ppe:9093");
        assertThat(c.servers().get("kafka:k1:9093,k2:9093")).containsExactly("kafka k1:9093 +1", "brokers: k1:9093,k2:9093", "prod: finance");

        String html = FleetGraph.svg(List.of("finance", "ledger"), FleetLinks.of(List.of(finance, ledger)), c);
        assertThat(html).contains("<select class=env-pick", "<option value='prod'>prod</option><option value='ppe'>ppe</option>",
                "<div class=env-view data-env='prod'>", "<div class=env-view data-env='ppe' hidden>",
                "data-name='finance' data-servers='kafka:k1:9093,k2:9093|postgres:pg-prod:5432'", ">postgres<title>postgres pg-prod:5432",
                "<b>kafka k1:9093 +1</b>", "<div class=muted>brokers: k1:9093,k2:9093</div>", "publishes: prod.report",
                "No link to or from another service: ledger");
        assertThat(FleetConnections.of(tmp.resolve("none"), List.of(finance))).as("no knowledge base: no servers").isSameAs(FleetGraph.Connections.NONE);
        assertThat(FleetGraph.svg(List.of("finance"), FleetLinks.of(List.of(finance)), FleetGraph.Connections.NONE))
                .as("no servers, no links").contains("nothing to draw");
    }

    /** #388: the notes of knowledge.yml reach the report; the servers not named there yet are put in to name. */
    @Test
    void notesReachTheReportAndNewServersAreAddedToName() throws IOException {
        Path kb = Files.createDirectories(tmp.resolve("kb/finance"));
        Files.writeString(kb.resolve("repo.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"finance"}}
                {"node":{"id":"service:finance","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://pg-main:5432/finance"},"spring.kafka.bootstrap-servers":{"base":"k1:9093,k2:9093"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("kb/knowledge.yml"), """
                services:
                  finance: {name: Finance, owner: team-money, links: {design: https://wiki.example.com/finance}}
                servers:
                  k2: {name: Shared Kafka, external: true}
                """);
        FleetReport.Service finance = new FleetReport.Service("finance", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(), List.of(), List.of(), null));

        FleetGraph.Connections c = FleetConnections.of(tmp, List.of(finance));
        assertThat(c.note("service:finance").name()).isEqualTo("Finance");
        assertThat(c.note("service:finance").links()).containsEntry("design", "https://wiki.example.com/finance");
        assertThat(c.note("kafka:k1:9093,k2:9093").name()).isEqualTo("Shared Kafka");
        assertThat(c.note("postgres:pg-main:5432")).isNull();
        assertThat(Files.readString(tmp.resolve("kb/knowledge.yml"))).as("the database to name; the cluster has a name already")
                .contains("  pg-main:                         # postgres pg-main:5432, used by finance\n    # name:\n")
                .doesNotContain("  k1:");
        assertThat(FleetGraph.svg(List.of("finance"), FleetLinks.of(List.of(finance)), c)).contains("<b>Shared Kafka</b> <span class=ext>external</span>");
    }

    /** #393: what logast could not discover about a member reaches the report: a service with tables and no database. */
    @Test
    void theGapsOfTheMembersReachTheReport() throws IOException {
        Path kb = Files.createDirectories(tmp.resolve("kb/ledger"));
        Files.writeString(kb.resolve("repo.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"ledger"}}
                {"node":{"id":"service:ledger","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:ledger:GET /l","kind":"writes","to":"table:public.entry","provenance":"extracted","evidence":{"file":"L.java","line":3}}}
                """);
        FleetReport.Service ledger = new FleetReport.Service("ledger", null, 1, 1, Map.of(), Map.of(), Map.of(), 100, List.of(), List.of(), null,
                new ServiceSurface(List.of(), List.of(), List.of(), null));
        FleetGraph.Connections c = FleetConnections.of(tmp, List.of(ledger));
        assertThat(c.gaps()).extracting(g -> g.id() + " " + g.member()).containsExactly("database:ledger ledger");
        assertThat(c.gaps().getFirst().evidence()).contains("tables: public.entry");
    }
}

package dev.logast.cli;

import dev.logast.fleet.FleetGraph;
import dev.logast.fleet.FleetLinks;
import dev.logast.fleet.FleetReport;
import dev.logast.fleet.ServiceSurface;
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
                "class='node server' data-name='postgres:pg-prod:5432'", ">postgres pg-prod:5432</text>",
                "class='edge data' data-from='finance' data-to='kafka:k1:9093,k2:9093'", "publishes: prod.report",
                "No link to or from another service: ledger");
        assertThat(FleetConnections.of(tmp.resolve("none"), List.of(finance))).as("no knowledge base: no servers").isSameAs(FleetGraph.Connections.NONE);
        assertThat(FleetGraph.svg(List.of("finance"), FleetLinks.of(List.of(finance)), FleetGraph.Connections.NONE))
                .as("no servers, no links").contains("nothing to draw");
    }
}

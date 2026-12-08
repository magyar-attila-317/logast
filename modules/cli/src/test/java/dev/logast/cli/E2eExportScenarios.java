package dev.logast.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static dev.logast.cli.E2eErrorFixtures.*;
import static dev.logast.cli.E2eTracingFixtures.*;
import static dev.logast.cli.E2eEntrypointFixtures.*;
import static dev.logast.cli.E2eAuditFixtures.*;
import static dev.logast.cli.E2eResilienceFixtures.*;

/** #397: e2e scenarios: logast export: the facts a service writes. */
abstract class E2eExportScenarios extends E2eConfigScenarios {
    /**
     * #153: {@code logast export} writes the service's facts (docs/facts.md): valid, sorted, the same for the same code.
     * Snapshot: the facts without the libraries (their versions move with every dependency bump; checked here by kind)
     * (e2e/expected-export).
     */
    @Test
    void exportWritesTheServicesFacts() throws IOException {
        Path app = tmp.resolve("app");
        copy(BEFORE, app);
        Path out = tmp.resolve("facts.jsonl");
        run(app, "export", app.toString(), "--classpath-file", CLASSPATH, "--out", out.toString(), "--repo", "e2e-shop");
        assertThat(LAST_EXIT).isZero();
        String facts = Files.readString(out);
        dev.logast.facts.FactReader.Result r = dev.logast.facts.FactReader.read(new java.io.StringReader(facts));
        assertThat(r.problems()).as("valid facts").isEmpty();
        assertThat(r.header().repo()).isEqualTo("e2e-shop");

        List<String> ids = r.nodes().stream().map(dev.logast.facts.Node::id).toList();
        assertThat(ids).as("the service, by its folder (no spring.application.name)").contains("service:e2e-shop");
        assertThat(ids).as("the libraries of the classpath").contains("library:org.springframework.boot:spring-boot");
        assertThat(ids).as("a scheduled job, a Kafka listener, an endpoint")
                .contains("job:e2e-shop:PledgeCleanupJob.cleanup", "listener:e2e-shop:kafka orders")
                .anySatisfy(id -> assertThat(id).startsWith("endpoint:e2e-shop:POST "));
        assertThat(r.nodes()).filteredOn(n -> n.id().equals("job:e2e-shop:PledgeCleanupJob.cleanup"))
                .singleElement().satisfies(n -> assertThat(n.attrs()).containsEntry("cron", "0 0 2 * * *"));
        List<String> edges = r.edges().stream().map(e -> e.from() + " -" + e.kind() + "-> " + e.to()).toList();
        assertThat(edges).as("profile → bean → the entrypoint that runs it: the chain an orchestrator's job ends in").contains(
                "bean:e2e-shop:com.example.e2e.job.TallyJob -active-with-> profile:e2e-shop:tally",
                "listener:e2e-shop:event @EventListener SettlementJobExecutor.onReady(ApplicationReadyEvent) -runs-> bean:e2e-shop:com.example.e2e.job.TallyJob",
                "listener:e2e-shop:kafka orders -consumes-> topic:orders");

        String pinned = facts.lines().filter(l -> !l.contains("\"library:"))
                .map(l -> l.replaceAll("\"(extractorVersion|springBoot)\":\"[^\"]*\"", "\"$1\":\"<version>\""))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
        golden(EXPECTED.resolveSibling("expected-export"), Map.of("facts.jsonl", pinned));
    }

    /**
     * #154: which entrypoint reads and writes which table, for each way code reaches a database: a JPA repository's CRUD
     * and derived methods, {@code @Query} native and JPQL ({@code @Modifying}), {@code JdbcTemplate} with constant and
     * cross-schema SQL, {@code JdbcClient}, and SQL built at runtime (where it runs, not which table). Snapshot: the
     * table facts (e2e/expected-export-tables).
     */
    @Test
    void exportListsWhichEntrypointReadsAndWritesWhichTable() throws IOException {
        Path svc = tmp.resolve("billing");
        writeSource(svc, "com/example/billing/Invoice.java", """
                package com.example.billing;

                import jakarta.persistence.Entity;
                import jakarta.persistence.Id;
                import jakarta.persistence.Table;

                @Entity
                @Table(name = "invoice", schema = "billing")
                public class Invoice {
                    @Id
                    Long id;
                    boolean paid;
                }
                """);
        writeSource(svc, "com/example/billing/OrderLine.java", """
                package com.example.billing;

                import jakarta.persistence.Entity;
                import jakarta.persistence.Id;

                @Entity
                public class OrderLine {
                    @Id
                    Long id;
                }
                """);
        writeSource(svc, "com/example/billing/InvoiceRepository.java", """
                package com.example.billing;

                import java.util.List;
                import org.springframework.data.jpa.repository.JpaRepository;
                import org.springframework.data.jpa.repository.Modifying;
                import org.springframework.data.jpa.repository.Query;

                public interface InvoiceRepository extends JpaRepository<Invoice, Long> {
                    @Query(value = "select * from billing.invoice where paid = false", nativeQuery = true)
                    List<Invoice> unpaid();

                    @Modifying
                    @Query("update Invoice i set i.paid = true where i.id = :id")
                    int markPaid(Long id);
                }
                """);
        writeSource(svc, "com/example/billing/OrderLineRepository.java", """
                package com.example.billing;

                import org.springframework.data.repository.CrudRepository;

                public interface OrderLineRepository extends CrudRepository<OrderLine, Long> {
                    long countByIdGreaterThan(Long id);
                }
                """);
        writeSource(svc, "com/example/billing/InvoiceController.java", """
                package com.example.billing;

                import org.springframework.web.bind.annotation.GetMapping;
                import org.springframework.web.bind.annotation.PathVariable;
                import org.springframework.web.bind.annotation.PostMapping;
                import org.springframework.web.bind.annotation.RestController;

                @RestController
                class InvoiceController {
                    private final InvoiceRepository invoices;
                    private final OrderLineRepository lines;

                    InvoiceController(InvoiceRepository invoices, OrderLineRepository lines) {
                        this.invoices = invoices;
                        this.lines = lines;
                    }

                    @PostMapping("/invoices")
                    void create(Invoice invoice) {
                        invoices.save(invoice);
                    }

                    @GetMapping("/invoices/{id}")
                    Object get(@PathVariable Long id) {
                        lines.countByIdGreaterThan(id);
                        return invoices.findById(id);
                    }

                    @PostMapping("/invoices/{id}/paid")
                    void paid(@PathVariable Long id) {
                        invoices.markPaid(id);
                    }

                    @GetMapping("/invoices/unpaid")
                    Object unpaid() {
                        return invoices.unpaid();
                    }
                }
                """);
        writeSource(svc, "com/example/billing/LedgerSync.java", """
                package com.example.billing;

                import java.util.List;
                import java.util.Map;
                import org.springframework.jdbc.core.JdbcTemplate;
                import org.springframework.jdbc.core.simple.JdbcClient;
                import org.springframework.scheduling.annotation.Scheduled;
                import org.springframework.stereotype.Component;

                @Component
                class LedgerSync {
                    private static final String OPEN_ENTRIES = "select id, amount from ledger.entry where open = true";

                    private final JdbcTemplate jdbc;
                    private final JdbcClient client;

                    LedgerSync(JdbcTemplate jdbc, JdbcClient client) {
                        this.jdbc = jdbc;
                        this.client = client;
                    }

                    @Scheduled(cron = "${ledger.sync.cron:0 0 5 * * *}")
                    void sync() {
                        List<Map<String, Object>> open = jdbc.queryForList(OPEN_ENTRIES);
                        jdbc.update("insert into audit.event (kind, ref) select 'synced', id from ledger.entry where open = true");
                        client.sql("select count(*) from shipment").query(Long.class).single();
                        jdbc.queryForObject("select nextval('ledger_seq')", Long.class);
                        jdbc.execute("select pg_advisory_xact_lock(42)");
                        String day = java.time.LocalDate.now().toString();
                        jdbc.queryForList("select * from ledger.archive where day = '" + day + "'");
                        jdbc.execute("SET LOCAL lock_timeout = '2s'");
                        String schema = "tenant_" + day;
                        jdbc.update("delete from " + schema + ".ledger_cache where day = ?", day);
                    }

                    @Scheduled(fixedDelayString = "${ledger.poll-seconds:30}", timeUnit = java.util.concurrent.TimeUnit.SECONDS)
                    void poll() {
                        jdbc.queryForList(OPEN_ENTRIES);
                    }

                    List<Map<String, Object>> any(String table) {
                        return jdbc.queryForList("select * from " + table);
                    }
                }
                """);
        Path out = tmp.resolve("facts.jsonl");
        run(svc, "export", svc.toString(), "--classpath-file", CLASSPATH, "--out", out.toString(), "--repo", "billing");
        assertThat(LAST_EXIT).isZero();
        String facts = Files.readString(out);
        dev.logast.facts.FactReader.Result r = dev.logast.facts.FactReader.read(new java.io.StringReader(facts));
        assertThat(r.problems()).as("valid facts").isEmpty();
        List<String> edges = r.edges().stream().filter(e -> Set.of("reads", "writes", "uses-sql", "maps").contains(e.kind()))
                .map(e -> e.from() + " -" + e.kind() + "-> " + e.to()).toList();
        assertThat(edges).contains(
                "entity:billing:com.example.billing.Invoice -maps-> table:billing.invoice",
                "entity:billing:com.example.billing.OrderLine -maps-> table:order_line",
                "endpoint:billing:POST /invoices -writes-> table:billing.invoice",
                "endpoint:billing:GET /invoices/{id} -reads-> table:billing.invoice",
                "endpoint:billing:GET /invoices/{id} -reads-> table:order_line",
                "endpoint:billing:POST /invoices/{id}/paid -writes-> table:billing.invoice",
                "endpoint:billing:GET /invoices/unpaid -reads-> table:billing.invoice",
                "job:billing:LedgerSync.sync -reads-> table:ledger.entry",
                "job:billing:LedgerSync.sync -writes-> table:audit.event",
                "job:billing:LedgerSync.sync -reads-> table:shipment",
                "job:billing:LedgerSync.sync -reads-> table:ledger.archive",
                "job:billing:LedgerSync.sync -writes-> table:ledger_cache");
        assertThat(r.nodes()).filteredOn(n -> n.id().equals("job:billing:LedgerSync.poll")).singleElement().satisfies(n -> assertThat(n.attrs())
                .as("#178: the placeholder resolved, the unit kept").containsEntry("fixedDelayResolved", "30").containsEntry("timeUnit", "SECONDS"));
        assertThat(edges).as("#177: a lock, nextval and SET touch no table, and are not SQL logast could not read")
                .filteredOn(e -> e.startsWith("job:billing:LedgerSync.sync -uses-sql->")).isEmpty();
        assertThat(edges).as("SQL built at runtime: where it runs, not which table")
                .anySatisfy(e -> assertThat(e).startsWith("service:billing -uses-sql-> sql:billing:src/main/java/com/example/billing/LedgerSync.java:"));
        assertThat(edges).as("a read is not a write").doesNotContain("endpoint:billing:GET /invoices/{id} -writes-> table:billing.invoice");

        String pinned = facts.lines().filter(l -> l.contains("\"kind\":\"reads\"") || l.contains("\"kind\":\"writes\"")
                        || l.contains("\"kind\":\"uses-sql\"") || l.contains("\"kind\":\"maps\"") || l.contains("\"kind\":\"entity\"")
                        || l.contains("\"kind\":\"sql\""))
                .collect(java.util.stream.Collectors.joining("\n", "", "\n"));
        golden(EXPECTED.resolveSibling("expected-export-tables"), Map.of("facts.jsonl", pinned));
    }
}

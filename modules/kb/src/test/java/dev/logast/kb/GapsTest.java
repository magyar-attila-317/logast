package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #383: a service whose facts contradict each other (tables but no database, topics but no broker) is a gap. */
class GapsTest {
    @TempDir
    Path tmp;

    @Test
    void tablesWithoutADatabaseAndTopicsWithoutABrokerAreGaps() throws IOException {
        Files.writeString(tmp.resolve("accrual.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"accrual"}}
                {"node":{"id":"service:accrual","kind":"service","attrs":{"kafkaBootstrap":["${streams.brokers}"]},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:accrual:GET /a","kind":"reads","to":"table:public.accrual","provenance":"extracted","evidence":{"file":"A.java","line":3}}}
                {"edge":{"from":"job:accrual:x","kind":"publishes","to":"topic:accruals","provenance":"extracted","evidence":{"file":"A.java","line":9}}}
                """);
        Files.writeString(tmp.resolve("ledger.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"ledger"}}
                {"node":{"id":"service:ledger","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:ledger:GET /l","kind":"writes","to":"table:public.ledger","provenance":"extracted","evidence":{"file":"L.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("ledger.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"ledger"}}
                {"node":{"id":"deployment:ledger","kind":"deployment","env":"prod","attrs":{"env":{"DB_URL":"jdbc:postgresql://pg.example.net/ledger","LOG_LEVEL":"info"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(Gaps.of(kb)).extracting(Gaps.Gap::id).containsExactly("database:accrual", "kafka:accrual");
        assertThat(Gaps.of(kb).getFirst().evidence()).containsExactly("tables: public.accrual",
                "why: the code and configuration name no datasource URL key");
        assertThat(Gaps.known(kb, Gaps.KAFKA, "accrual")).as("the broker box whose address is not known")
                .anySatisfy(k -> assertThat(k).contains("address not known"));
        assertThat(Gaps.deployedEnv(kb, "ledger")).isEqualTo(Map.of("prod", Map.of("DB_URL", "jdbc:postgresql://pg.example.net/ledger", "LOG_LEVEL", "info")));
        assertThat(Gaps.known(kb, Gaps.DATABASE, "ledger")).contains("prod: postgres pg.example.net:5432 (from spring.datasource.url)",
                "configuration key read: spring.datasource.url");
    }

    /**
     * #390: the gap says why: the key read has only a local default (left out as a server), and no deployment sets it, or
     * none is known at all.
     */
    @Test
    void theGapSaysWhyNoServerIsKnown() throws IOException {
        Files.writeString(tmp.resolve("customer.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"customer"}}
                {"node":{"id":"service:customer","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DATASOURCE_URL:jdbc:postgresql://localhost:5433/customer}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:customer:GET /c","kind":"reads","to":"table:public.customer","provenance":"extracted","evidence":{"file":"C.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("till.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"till"}}
                {"node":{"id":"service:till","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL:jdbc:postgresql://localhost/till}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:till:GET /t","kind":"writes","to":"table:public.till","provenance":"extracted","evidence":{"file":"T.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("till.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"till"}}
                {"node":{"id":"deployment:till","kind":"deployment","env":"prod","attrs":{"env":{"LOG_LEVEL":"info"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        Map<String, List<String>> evidence = new java.util.TreeMap<>();
        Gaps.of(kb).forEach(g -> evidence.put(g.id(), g.evidence()));
        assertThat(evidence.get("database:customer")).containsExactly("tables: public.customer",
                "why: spring.datasource.url has only a local default (jdbc:postgresql://localhost:5433/customer), which names no server of an environment",
                "why: no deployment of customer is known (not deployed, or deployed from files logast does not read)");
        assertThat(evidence.get("database:till")).containsExactly("tables: public.till",
                "why: spring.datasource.url has only a local default (jdbc:postgresql://localhost/till), which names no server of an environment",
                "why: prod: its deployment sets none of these keys");
    }

    /** A library or a test suite (no entry point) uses tables and topics, but runs nowhere: no server to miss. */
    @Test
    void aLibraryHasNoGaps() throws IOException {
        Files.writeString(tmp.resolve("shared.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"shared"}}
                {"node":{"id":"service:shared","kind":"service","attrs":{"library":true},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"service:shared","kind":"reads","to":"table:public.jobs","provenance":"extracted","evidence":{"file":"J.java","line":3}}}
                {"edge":{"from":"service:shared","kind":"publishes","to":"topic:jobs","provenance":"extracted","evidence":{"file":"J.java","line":5}}}
                """);
        assertThat(Gaps.of(KnowledgeBase.load(List.of(tmp)))).isEmpty();
    }

    /** A repository of a library's entity: the library's facts give its table, so the service uses that table. */
    @Test
    void anEntityOfALibraryInTheFleetMapsTheServicesUseToItsTable() throws IOException {
        Files.writeString(tmp.resolve("shared-db.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"shared-db"}}
                {"node":{"id":"entity:shared-db:com.example.shared.entity.InvoiceEntity","kind":"entity","attrs":{"name":"InvoiceEntity","table":"billing.invoice"},"evidence":{"file":"InvoiceEntity.java","line":8}}}
                {"edge":{"from":"entity:shared-db:com.example.shared.entity.InvoiceEntity","kind":"maps","to":"table:billing.invoice","provenance":"extracted","evidence":{"file":"InvoiceEntity.java","line":8}}}
                """);
        Files.writeString(tmp.resolve("billing-jobs.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing-jobs"}}
                {"node":{"id":"service:billing-jobs","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"service:billing-jobs","kind":"writes","to":"entity-class:com.example.shared.entity.InvoiceEntity","provenance":"extracted","evidence":{"file":"InvoiceJob.java","line":12}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.incoming("table:billing.invoice")).extracting(f -> f.fact().from() + " " + f.fact().kind())
                .contains("service:billing-jobs writes");
        assertThat(Gaps.of(kb)).extracting(Gaps.Gap::id).containsExactly("database:billing-jobs");
    }

    /** A service named apart from the workload that runs it: both sides listed, for a knowledge.yml alias. */
    @Test
    void unlinkedServicesAndWorkloadsAreListed() throws IOException {
        Files.writeString(tmp.resolve("coupons.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"coupons"}}
                {"node":{"id":"service:Coupon Service","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:Coupon Service:GET /c","kind":"reads","to":"table:public.coupon","provenance":"extracted","evidence":{"file":"C.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("ledger.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"ledger"}}
                {"node":{"id":"service:ledger","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("deploy.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"deploy"}}
                {"node":{"id":"deployment:cpn-svc","kind":"deployment","env":"prod","attrs":{"env":{"LOG_LEVEL":"info"}},"evidence":{"file":"values-prod.yml"}}}
                {"node":{"id":"deployment:ledger","kind":"deployment","env":"prod","attrs":{"env":{"LOG_LEVEL":"info"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        Gaps.Unlinked u = Gaps.unlinked(KnowledgeBase.load(List.of(tmp)));
        assertThat(u.services()).containsExactly("Coupon Service");
        assertThat(u.workloads()).as("ledger is linked by its name").containsExactly("cpn-svc");

        Files.writeString(tmp.resolve("knowledge.yml"), """
                services:
                  "Coupon Service": [cpn-svc]
                """);
        Gaps.Unlinked after = Gaps.unlinked(KnowledgeBase.load(List.of(tmp)));
        assertThat(after.services()).isEmpty();
        assertThat(after.workloads()).isEmpty();
        assertThat(after.entries()).isEmpty();

        Files.writeString(tmp.resolve("knowledge.yml"), """
                services:
                  "Coupons": [cpn-svc, "Coupon Service"]
                  "Ledger": [ledger-svc]
                """);
        Gaps.Unlinked grouped = Gaps.unlinked(KnowledgeBase.load(List.of(tmp)));
        assertThat(grouped.services()).as("an entry's key and list name one service, in any order").isEmpty();
        assertThat(grouped.workloads()).isEmpty();
        assertThat(grouped.entries()).as("Ledger names nothing logast found, and ledger is linked anyway").isEmpty();

        Files.writeString(tmp.resolve("knowledge.yml"), """
                services:
                  "Coupons": [cpn-svc]
                  "Coupon Service": [coupon-svc]
                  "Ledger": [ledger-svc]
                """);
        assertThat(Gaps.unlinked(KnowledgeBase.load(List.of(tmp))).entries()).containsExactly(
                "\"Coupons\" names the deployment cpn-svc, but no service has any of its names",
                "\"Coupon Service\" names the service Coupon Service, but no deployment has any of its names");
    }

    /** knowledge.yml may name a service by its repo (one service in it): the workload it names runs that service. */
    @Test
    void anEntryNamingTheServicesRepoLinksItsDeployment() throws IOException {
        Files.writeString(tmp.resolve("ledger-jobs.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"acme-ledger-jobs"}}
                {"node":{"id":"service:ledger-jobs","kind":"service","attrs":{"application":"ledger-jobs"},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"service:ledger-jobs","kind":"writes","to":"table:ledger.entry","provenance":"extracted","evidence":{"file":"L.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("deploy.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"deploy"}}
                {"node":{"id":"deployment:acme-ledger-service","kind":"deployment","env":"prod","attrs":{"env":{"SPRING_DATASOURCE_URL":"jdbc:postgresql://pg.example.net:5432/ledger"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        Files.writeString(tmp.resolve("knowledge.yml"), """
                services:
                  "Ledger Jobs": [acme-ledger-jobs, acme-ledger-service]
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.identityLinks()).extracting(l -> l.service() + " " + l.workload())
                .containsExactly("service:ledger-jobs deployment:acme-ledger-service");
        assertThat(Gaps.of(kb)).isEmpty();
        assertThat(Gaps.unlinked(kb).entries()).isEmpty();
    }

    @Test
    void aServiceThatRunsAsACronJobIsDeployed() throws IOException {
        Files.writeString(tmp.resolve("vouchers.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"vouchers"}}
                {"node":{"id":"service:Voucher Service","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:Voucher Service:GET /v","kind":"reads","to":"table:public.voucher","provenance":"extracted","evidence":{"file":"V.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("deploy.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"deploy"}}
                {"node":{"id":"job:services:vchr-svc-nightlyjob","kind":"job","env":"prod","attrs":{"entrypoint":"cronjob","subchart":"vchr-svc","schedule":"0 1 * * *","env":{"DB_URL":"jdbc:postgresql://db.prod:5432/vouchers"}},"evidence":{"file":"values-prod.yml"}}}
                {"node":{"id":"job:services:vchr-svc-preloadjob","kind":"job","env":"prod","attrs":{"entrypoint":"cronjob","subchart":"vchr-svc","schedule":"0 2 * * *","env":{"DB_URL":"jdbc:postgresql://db.prod:5432/vouchers"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        Gaps.Unlinked u = Gaps.unlinked(KnowledgeBase.load(List.of(tmp)));
        assertThat(u.workloads()).as("CronJobs are listed for an alias like a deployment, a subchart's jobs once by the subchart")
                .containsExactly("vchr-svc");
        assertThat(Gaps.of(KnowledgeBase.load(List.of(tmp)))).hasSize(1);

        Files.writeString(tmp.resolve("knowledge.yml"), """
                services:
                  "Voucher Service": [vchr-svc]
                """);
        assertThat(Gaps.of(KnowledgeBase.load(List.of(tmp)))).as("the subchart's name links all its CronJobs; their env names the server")
                .isEmpty();
    }

    @Test
    void aServerNamedInASecretIsNoGap() throws IOException {
        Files.writeString(tmp.resolve("vault.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"vault"}}
                {"node":{"id":"service:vault","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL}"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"endpoint:vault:GET /v","kind":"reads","to":"table:public.vault","provenance":"extracted","evidence":{"file":"V.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("vault.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"vault"}}
                {"node":{"id":"deployment:vault","kind":"deployment","env":"prod","attrs":{"env":{"DB_URL":"secret:vault-db/url"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        assertThat(Gaps.of(KnowledgeBase.load(List.of(tmp)))).isEmpty();
    }
}

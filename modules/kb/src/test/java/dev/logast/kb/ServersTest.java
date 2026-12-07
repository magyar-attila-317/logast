package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #370: the servers a service connects to, per environment, as its deployments run it. */
class ServersTest {
    @TempDir
    Path tmp;

    @Test
    void urlsAndBootstrapListsAreReadAsServers() {
        assertThat(Servers.database("jdbc:postgresql://DB-Prod.example.net:6432/finance?sslmode=require"))
                .containsExactly("postgres", "db-prod.example.net:6432", "finance");
        assertThat(Servers.database("jdbc:postgresql://db/orders")).as("the default port").containsExactly("postgres", "db:5432", "orders");
        assertThat(Servers.database("jdbc:sqlserver://sql.example.net:1433;databaseName=ledger;encrypt=true"))
                .containsExactly("sqlserver", "sql.example.net:1433", "ledger");
        assertThat(Servers.database("r2dbc:pool:postgresql://db.example.net/stock")).containsExactly("postgres", "db.example.net:5432", "stock");
        assertThat(Servers.database("jdbc:oracle:thin:@ora.example.net:1521/SALES")).containsExactly("oracle", "ora.example.net:1521", "SALES");
        assertThat(Servers.database("jdbc:h2:mem:test")).as("embedded: no server").isNull();
        assertThat(Servers.database("jdbc:postgresql://localhost:5432/orders")).as("#375: a local default: no server").isNull();
        assertThat(Servers.kafka("localhost:9092")).as("#375").isNull();
        assertThat(Servers.kafka("localhost:9092,k1.example.net:9093")).isEqualTo("k1.example.net:9093");
        assertThat(Servers.kafka("SASL_SSL://b2.example.net:9093, b1.example.net:9093")).isEqualTo("b1.example.net:9093,b2.example.net:9093");
    }

    @Test
    void eachEnvironmentsDeploymentDecides() throws IOException {
        Files.writeString(tmp.resolve("finance.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"finance"}}
                {"node":{"id":"service:finance","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://${DB_HOST:localhost}:5432/finance"},"spring.kafka.bootstrap-servers":{"base":"${KAFKA_BROKERS:localhost:9092}","eu":"kafka-eu.example.net:9093"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("finance.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"finance"}}
                {"node":{"id":"deployment:finance","kind":"deployment","env":"prod","attrs":{"env":{"DB_HOST":"pg-prod.example.net","KAFKA_BROKERS":"k1.example.net:9093,k2.example.net:9093"}},"evidence":{"file":"helm-values/prod.yml"}}}
                {"node":{"id":"deployment:finance","kind":"deployment","env":"ppe","attrs":{"env":{"SPRING_DATASOURCE_URL":"jdbc:postgresql://pg-ppe.example.net/finance_ppe","SPRING_PROFILES_ACTIVE":"eu"}},"evidence":{"file":"helm-values/ppe.yml"}}}
                """);
        Files.writeString(tmp.resolve("ledger.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"ledger"}}
                {"node":{"id":"service:ledger","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://pg-shared.example.net/ledger"}}},"evidence":{"file":"build.gradle"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.problems()).isEmpty();
        List<Servers.Use> uses = kb.servers();
        assertThat(uses).extracting(u -> u.service() + " " + u.env() + " " + u.id() + " " + u.detail() + " (" + u.key() + ")")
                .containsExactlyInAnyOrder(
                        "finance prod postgres:pg-prod.example.net:5432 finance (spring.datasource.url)",
                        "finance prod kafka:k1.example.net:9093,k2.example.net:9093 null (spring.kafka.bootstrap-servers)",
                        "finance ppe postgres:pg-ppe.example.net:5432 finance_ppe (spring.datasource.url)",
                        "finance ppe kafka:kafka-eu.example.net:9093 null (spring.kafka.bootstrap-servers)",
                        "ledger null postgres:pg-shared.example.net:5432 ledger (spring.datasource.url)");
        assertThat(uses.stream().filter(u -> u.kind().equals("kafka") && "prod".equals(u.env())).findFirst().orElseThrow().label())
                .isEqualTo("kafka k1.example.net:9093 +1");
        assertThat(Servers.environments(uses)).containsExactly("prod", "ppe");
        assertThat(Servers.byEnvironment(uses).get("ppe")).as("a service no deployment runs: in every environment")
                .extracting(Servers.Use::service).containsExactlyInAnyOrder("finance", "finance", "ledger");
    }

    /** A datasource the service binds itself ({@code spring.datasource.primary}), its URL set by the deployment. */
    @Test
    void aDatasourceTheCodeBindsIsResolvedPerEnvironment() throws IOException {
        Files.writeString(tmp.resolve("payroll.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"payroll"}}
                {"node":{"id":"service:payroll","kind":"service","attrs":{"datasourceKeys":["spring.datasource.primary.url"]},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("payroll.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"payroll"}}
                {"node":{"id":"deployment:payroll","kind":"deployment","env":"prod","attrs":{"env":{"SPRING_DATASOURCE_PRIMARY_URL":"jdbc:postgresql://pg-prod.example.net:5432/payroll?sslmode=require"}},"evidence":{"file":"helm-values/prod.yml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.servers()).extracting(u -> u.service() + " " + u.env() + " " + u.id() + " (" + u.key() + ")")
                .containsExactly("payroll prod postgres:pg-prod.example.net:5432 (spring.datasource.primary.url)");
    }

    /** A service binding several datasources connects to each of them, not only to the first one found. */
    @Test
    void everyDatasourceTheServiceBindsIsAServer() throws IOException {
        Files.writeString(tmp.resolve("apportion.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"apportion"}}
                {"node":{"id":"service:apportion","kind":"service","attrs":{"datasourceKeys":["spring.datasource.main.url","spring.datasource.legacy.url","spring.datasource.legacy-archive.url","spring.datasource.legacy-archive.jdbc-url"]},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("apportion.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"apportion"}}
                {"node":{"id":"deployment:apportion","kind":"deployment","env":"prod","attrs":{"env":{"SPRING_DATASOURCE_MAIN_URL":"jdbc:postgresql://pg.example.net:5432/main","SPRING_DATASOURCE_LEGACY_URL":"jdbc:oracle:thin:@//ora.example.net:1521/LEGACY.example.net","SPRING_DATASOURCE_LEGACYARCHIVE_URL":"jdbc:oracle:thin:@//ora.example.net:1521/ARCHIVE.example.net","SPRING_DATASOURCE_LEGACYARCHIVE_JDBCURL":"jdbc:oracle:thin:@//ora.example.net:1521/ARCHIVE.example.net"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        assertThat(KnowledgeBase.load(List.of(tmp)).servers()).extracting(u -> u.env() + " " + u.id() + " " + u.detail())
                .containsExactly("prod postgres:pg.example.net:5432 main", "prod oracle:ora.example.net:1521 LEGACY.example.net",
                        "prod oracle:ora.example.net:1521 ARCHIVE.example.net");
    }

    /** A library (no entry point) runs nowhere: the servers its configuration names are no one's connections. */
    @Test
    void aLibraryConnectsToNoServer() throws IOException {
        Files.writeString(tmp.resolve("shared.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"shared"}}
                {"node":{"id":"service:shared","kind":"service","attrs":{"library":true,"kafkaBootstrap":["${shared.brokers}"],"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://pg.example.net:5432/shared"}}},"evidence":{"file":"build.gradle"}}}
                """);
        assertThat(KnowledgeBase.load(List.of(tmp)).servers()).isEmpty();
    }

    /** The SFTP server the code opens sessions to: its host key, as each deployment (or the profile it runs) sets it. */
    @Test
    void theSftpHostTheCodeConnectsToIsAServerPerEnvironment() throws IOException {
        Files.writeString(tmp.resolve("imports.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"imports"}}
                {"node":{"id":"service:imports","kind":"service","attrs":{"sftpHosts":["${imports.sftp.host}"],"serverConfig":{"imports.sftp.host":{"base":"sftp.dev.example.net","local":"localhost","eu":"sftp.eu.example.net"}}},"evidence":{"file":"build.gradle"}}}
                {"edge":{"from":"service:imports","kind":"writes","to":"table:imports.batch","provenance":"extracted","evidence":{"file":"Batch.java","line":3}}}
                """);
        Files.writeString(tmp.resolve("imports.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"imports"}}
                {"node":{"id":"deployment:imports","kind":"deployment","env":"prod","attrs":{"env":{"IMPORTS_SFTP_HOST":"sftp-gw.files.svc.cluster.local"}},"evidence":{"file":"values-prod.yml"}}}
                {"node":{"id":"deployment:imports","kind":"deployment","env":"ppe","attrs":{"env":{"SPRING_PROFILES_ACTIVE":"eu"}},"evidence":{"file":"values-ppe.yml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.servers()).extracting(u -> u.env() + " " + u.id() + " (" + u.key() + ")").containsExactlyInAnyOrder(
                "prod sftp:sftp-gw.files.svc.cluster.local (imports.sftp.host)", "ppe sftp:sftp.eu.example.net (imports.sftp.host)");
        assertThat(Gaps.of(kb)).extracting(Gaps.Gap::id).containsExactly("database:imports");   // an SFTP server is no database
    }

    /** Kafka properties the code binds under its own prefix: the env var (relaxed binding, dash dropped) names the brokers. */
    @Test
    void brokersOfKafkaPropertiesTheCodeBindsAreResolvedPerEnvironment() throws IOException {
        Files.writeString(tmp.resolve("tickets.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"tickets"}}
                {"node":{"id":"service:tickets","kind":"service","attrs":{"kafkaBootstrap":["${kafka.tickets.bootstrap-servers}","${kafka.tickets.producer.bootstrap-servers}"],"serverConfig":{"kafka.tickets.bootstrap-servers":{"local":"localhost:29092"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("tickets.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"tickets"}}
                {"node":{"id":"deployment:tickets","kind":"deployment","env":"prod","attrs":{"env":{"KAFKA_TICKETS_BOOTSTRAPSERVERS":"kafka-prod.example.net:9092"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        assertThat(KnowledgeBase.load(List.of(tmp)).servers()).extracting(u -> u.env() + " " + u.id())
                .containsExactly("prod kafka:kafka-prod.example.net:9092");
    }

    /** #374: brokers the service's own code configures, from its properties' key, as each deployment sets it. */
    @Test
    void brokersTheCodeConfiguresAreResolvedPerEnvironment() throws IOException {
        Files.writeString(tmp.resolve("gateway.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"gateway"}}
                {"node":{"id":"service:gateway","kind":"service","attrs":{"kafkaBootstrap":["${streams.orders.producer.bootstrapServers}"],"serverConfig":{"streams.orders.producer.bootstrapServers":{"base":"${ORDERS_BROKERS}","eu":"kafka-eu.example.net:9093"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("gateway.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"gateway"}}
                {"node":{"id":"deployment:gateway","kind":"deployment","env":"prod","attrs":{"env":{"ORDERS_BROKERS":"k1.example.net:9093,k2.example.net:9093"}},"evidence":{"file":"values-prod.yml"}}}
                {"node":{"id":"deployment:gateway","kind":"deployment","env":"ppe","attrs":{"env":{"SPRING_PROFILES_ACTIVE":"eu"}},"evidence":{"file":"values-ppe.yml"}}}
                """);
        assertThat(KnowledgeBase.load(List.of(tmp)).servers()).extracting(u -> u.env() + " " + u.id() + " (" + u.key() + ")")
                .containsExactlyInAnyOrder(
                        "prod kafka:k1.example.net:9093,k2.example.net:9093 (streams.orders.producer.bootstrapServers (the code's bootstrap.servers))",
                        "ppe kafka:kafka-eu.example.net:9093 (streams.orders.producer.bootstrapServers (the code's bootstrap.servers))");
    }

    /** #376: brokers the code configures whose value nothing in the facts gives: still an edge, to a box of its own. */
    @Test
    void brokersTheCodeConfiguresWithoutAKnownValueAreStillAConnection() throws IOException {
        Files.writeString(tmp.resolve("hooks.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"hooks"}}
                {"node":{"id":"service:hooks","kind":"service","attrs":{"kafkaBootstrap":["${streams.order.producer.bootstrapServers}"],"serverConfig":{"streams.order.producer.bootstrapServers":{"base":"${PRODUCER_BROKERS}"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("hooks.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"hooks"}}
                {"node":{"id":"deployment:hooks","kind":"deployment","env":"prod","attrs":{"env":{"OTHER":"x"},"envFrom":["configmap:hooks-config","k8s-secret:hooks-kafka"]},"evidence":{"file":"values-prod.yml"}}}
                {"node":{"id":"deployment:hooks","kind":"deployment","env":"ppe","attrs":{"env":{"OTHER":"x"}},"evidence":{"file":"values-ppe.yml"}}}
                """);
        assertThat(KnowledgeBase.load(List.of(tmp)).servers()).extracting(u -> u.env() + " " + u.label())
                .containsExactlyInAnyOrder("prod kafka (address hidden: hooks)", "ppe kafka (address not known: hooks)");
    }

    /** #372: a server the deployment names in a secret (or whose value the facts redacted): its own box, not a default. */
    @Test
    void aServerNamedInASecretIsNoAddress() throws IOException {
        Files.writeString(tmp.resolve("billing.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing"}}
                {"node":{"id":"service:billing","kind":"service","attrs":{"serverConfig":{"spring.kafka.bootstrap-servers":{"base":"kafka-dev.example.net:9092"},"spring.datasource.url":{"base":"jdbc:postgresql://pg-dev/billing"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("billing.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"billing"}}
                {"node":{"id":"deployment:billing","kind":"deployment","env":"prod","attrs":{"env":{"SPRING_KAFKA_BOOTSTRAP_SERVERS":"k8s-secret:kafka/brokers","SPRING_DATASOURCE_URL":"<redacted: looks like a secret>"}},"evidence":{"file":"helm-values/prod.yml"}}}
                """);
        List<Servers.Use> uses = KnowledgeBase.load(List.of(tmp)).servers();
        assertThat(uses).as("not the configuration's dev servers").extracting(u -> u.id() + " | " + u.label())
                .containsExactlyInAnyOrder("database:secret:billing | database (address hidden: billing)",
                        "kafka:secret:billing | kafka (address hidden: billing)");
    }

    /** #392: a Compose service is linked to the service built from its build context, and sets its prod database. */
    @Test
    void aComposeServiceBuiltFromAServicesFolderDeploysIt() throws IOException {
        Files.writeString(tmp.resolve("shop.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"shop"}}
                {"node":{"id":"service:backend","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL:jdbc:postgresql://localhost/shop}"}}},"evidence":{"file":"apps/backend/build.gradle.kts"}}}
                {"node":{"id":"service:storefront","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"${DB_URL:jdbc:postgresql://localhost/store}"}}},"evidence":{"file":"apps/storefront/build.gradle.kts"}}}
                """);
        Files.writeString(tmp.resolve("shop.compose.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"compose","repo":"shop"}}
                {"node":{"id":"deployment:api","kind":"deployment","env":"prod","attrs":{"source":"compose","buildContext":"apps/backend","env":{"DB_URL":"jdbc:postgresql://pg-prod.example.net:5432/shop"}},"evidence":{"file":"infra/compose.prod.yaml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.servers()).extracting(u -> u.service() + " " + u.env() + " " + u.id())
                .contains("backend prod postgres:pg-prod.example.net:5432")
                .noneMatch(x -> x.startsWith("storefront prod"));
    }

    /** #386: a Node service's TypeORM URL (a postgres:// URL, not JDBC) is resolved with its deployment's env. */
    @Test
    void aNodeServicesTypeOrmConnectionIsResolvedPerEnvironment() throws IOException {
        Files.writeString(tmp.resolve("cache.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"typeorm","repo":"cache"}}
                {"node":{"id":"service:cache-service","kind":"service","attrs":{"runtime":"node","datasourceKeys":["typeorm.datasource.url","typeorm.reports.url"],"serverConfig":{"typeorm.datasource.url":{"base":"postgresql://${DB_HOST}:${DB_PORT:5432}/${DB_NAME:cache}"},"typeorm.reports.url":{"base":"${REPORTS_DB_URL}"}}},"evidence":{"file":"package.json"}}}
                """);
        Files.writeString(tmp.resolve("cache.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"cache"}}
                {"node":{"id":"deployment:cache-service","kind":"deployment","env":"prod","attrs":{"env":{"DB_HOST":"pg-cache.example.net","REPORTS_DB_URL":"mysql://reporter@mysql-1.example.net:3306/reports"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(tmp));
        assertThat(kb.servers()).extracting(u -> u.env() + " " + u.id() + " " + u.detail())
                .containsExactlyInAnyOrder("prod postgres:pg-cache.example.net:5432 cache", "prod mysql:mysql-1.example.net:3306 reports");
    }
}

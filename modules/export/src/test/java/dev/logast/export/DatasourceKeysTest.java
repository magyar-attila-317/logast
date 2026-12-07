package dev.logast.export;

import dev.logast.Fixtures;
import dev.logast.Logast;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A datasource the service configures itself (Spring Boot's documented way to a second one): a {@code @Bean} with
 * {@code @ConfigurationProperties("<prefix>")} returning {@code DataSourceProperties} reads {@code <prefix>.url}.
 */
class DatasourceKeysTest {
    @TempDir
    Path tmp;

    @Test
    void aDatasourceBoundUnderItsOwnPrefixNamesItsUrlKey() throws IOException {
        Path root = tmp.resolve("payroll");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/payroll"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("PrimaryDbConfiguration.java"), """
                package com.example.payroll;

                import com.zaxxer.hikari.HikariDataSource;
                import javax.sql.DataSource;
                import org.springframework.boot.context.properties.ConfigurationProperties;
                import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.context.annotation.Primary;

                @Configuration
                public class PrimaryDbConfiguration {
                    @Bean
                    @Primary
                    @ConfigurationProperties("spring.datasource.primary")
                    public DataSourceProperties primaryDataSourceProperties() {
                        return new DataSourceProperties();
                    }

                    @Bean
                    @ConfigurationProperties(prefix = "spring.datasource.primary.configuration")
                    public DataSource primaryDataSource() {
                        return primaryDataSourceProperties().initializeDataSourceBuilder().type(HikariDataSource.class).build();
                    }
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                spring:
                  datasource:
                    primary:
                      maximum-pool-size: 20
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "payroll", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"datasourceKeys\":[\"spring.datasource.primary.url\","
                + "\"spring.datasource.primary.configuration.jdbc-url\",\"spring.datasource.primary.configuration.url\"]");
    }

    @Test
    void aMicronautDatasourceNamesItsUrlKeyEvenWhenOnlyAProfileOrTheEnvGivesTheUrl() throws IOException {
        Path root = tmp.resolve("ledger");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/ledger"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("EntryRepository.java"), """
                package com.example.ledger;

                public interface EntryRepository {
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                datasources:
                  default:
                    username: ledger
                r2dbc:
                  datasources:
                    audit:
                      username: audit
                """);
        Files.writeString(res.resolve("application-test.yml"), """
                datasources:
                  reporting:
                    url: jdbc:postgresql://reports.example.org:5432/reports
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "ledger", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"datasourceKeys\":[\"datasources.default.url\","
                + "\"r2dbc.datasources.audit.url\",\"datasources.reporting.url\"]");
    }

    @Test
    void aDatasourceTheConfigurationGivesAJdbcUrlNamesItsUrlKeyEvenWhenNoCodeOfTheRepoBindsIt() throws IOException {
        Path root = tmp.resolve("billing");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/billing"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("InvoiceRepository.java"), """
                package com.example.billing;

                public interface InvoiceRepository {
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                spring:
                  datasource:
                    hikari:
                      jdbc-url: jdbc:postgresql://pool.example.org:5432/pool
                    reporting:
                      url: ${REPORTING_URL}
                """);
        Files.writeString(res.resolve("application-test.yml"), """
                spring:
                  datasource:
                    legacy:
                      url: jdbc:oracle:thin:@//legacy.example.org:1521/LEGACY
                    legacy-archive:
                      url: jdbc:oracle:thin:@//legacy.example.org:1521/ARCHIVE
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "billing", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"datasourceKeys\":[\"spring.datasource.legacy-archive.url\","
                + "\"spring.datasource.legacy.url\"]");
    }

    /** #391: a URL the code hands to HikariConfig.setJdbcUrl or DataSourceBuilder.url names its key. */
    @Test
    void aUrlTheCodeHandsToHikariOrDataSourceBuilderNamesItsKey() throws IOException {
        Path root = tmp.resolve("quotes");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/quotes"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("DbConfig.java"), """
                package com.example.quotes;

                import com.zaxxer.hikari.HikariConfig;
                import com.zaxxer.hikari.HikariDataSource;
                import javax.sql.DataSource;
                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.boot.jdbc.DataSourceBuilder;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class DbConfig {
                    @Value("${quotes.db.url}")
                    private String url;

                    @Value("${archive.db.url:jdbc:postgresql://localhost/archive}")
                    private String archiveUrl;

                    @Bean
                    public DataSource quotes() {
                        HikariConfig config = new HikariConfig();
                        config.setJdbcUrl(url);
                        return new HikariDataSource(config);
                    }

                    @Bean
                    public DataSource archive() {
                        return DataSourceBuilder.create().url(archiveUrl).build();
                    }
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                quotes:
                  db:
                    url: ${QUOTES_DB_URL}
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "quotes", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"datasourceKeys\":[\"quotes.db.url\",\"archive.db.url\"]")
                .contains("\"quotes.db.url\":{\"base\":\"${QUOTES_DB_URL}\"}");
    }

    @Test
    void kafkaPropertiesBoundUnderTheirOwnPrefixNameTheirBrokerKeys() throws IOException {
        Path root = tmp.resolve("tickets");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/tickets"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("KafkaConfig.java"), """
                package com.example.tickets;

                import org.springframework.boot.context.properties.ConfigurationProperties;
                import org.springframework.boot.kafka.autoconfigure.KafkaProperties;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                public class KafkaConfig {
                    @ConfigurationProperties("kafka.tickets")
                    public static class TicketsKafkaProperties extends KafkaProperties {
                    }
                }
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "tickets", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"kafkaBootstrap\":[\"${kafka.tickets.bootstrap-servers}\","
                + "\"${kafka.tickets.producer.bootstrap-servers}\",\"${kafka.tickets.consumer.bootstrap-servers}\"]");
    }
}

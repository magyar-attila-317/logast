package dev.logast.cli;

import dev.logast.gap.GapBundle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #383: `logast gap` lists a fleet's contradictions, writes an anonymised bundle of the code that sets the connection up
 * (configuration and deployment env named the same way), and `logast gap unpack` rebuilds it and finds the same gap.
 */
class GapCmdTest {
    @TempDir
    Path tmp;

    private record Run(int exit, String out) {
    }

    private static Run run(String... args) {
        PrintStream out = System.out;
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        int rc;
        try {
            System.setOut(new PrintStream(o, true, StandardCharsets.UTF_8));
            rc = new CommandLine(new Main()).execute(args);
        } finally {
            System.setOut(out);
        }
        return new Run(rc, o.toString(StandardCharsets.UTF_8));
    }

    /** A service whose DataSource is built in its own code from its own key (an in-house starter's shape). */
    private Path fleet(String applicationYml) throws IOException {
        Path fleet = tmp.resolve("fleet");
        Path root = fleet.resolve(".cache/repos/accrual");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/quillon/accrual"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("AccrualDbProperties.java"), """
                package com.quillon.accrual;

                import org.springframework.boot.context.properties.ConfigurationProperties;

                @ConfigurationProperties(prefix = "accrual.db")
                public record AccrualDbProperties(String url) {
                }
                """);
        Files.writeString(src.resolve("AccrualDbConfig.java"), """
                package com.quillon.accrual;

                import com.zaxxer.hikari.HikariConfig;
                import com.zaxxer.hikari.HikariDataSource;
                import javax.sql.DataSource;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;

                @Configuration
                class AccrualDbConfig {
                    @Bean
                    DataSource accrualDataSource(AccrualDbProperties properties) {
                        HikariConfig config = new HikariConfig();
                        config.setJdbcUrl(properties.url().strip());   // #391 follows properties.url() itself: this it cannot
                        return new HikariDataSource(config);
                    }
                }
                """);
        Files.writeString(src.resolve("AccrualEntries.java"), """
                package com.quillon.accrual;

                import org.springframework.jdbc.core.JdbcTemplate;

                class AccrualEntries {
                    private final JdbcTemplate jdbc;

                    AccrualEntries(JdbcTemplate jdbc) {
                        this.jdbc = jdbc;
                    }
                }
                """);
        Files.writeString(src.resolve("AccrualLedger.java"), """
                package com.quillon.accrual;

                class AccrualLedger {
                    String unrelated() {
                        return "quillon";
                    }
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), applicationYml);
        Path kb = Files.createDirectories(fleet.resolve("kb"));
        Files.writeString(kb.resolve("accrual.java.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"accrual"}}
                {"node":{"id":"service:accrual-service","kind":"service","attrs":{},"evidence":{"file":"build.gradle.kts"}}}
                {"edge":{"from":"endpoint:accrual-service:GET /a","kind":"reads","to":"table:public.accrual_entry","provenance":"extracted","evidence":{"file":"A.java","line":3}}}
                """);
        Files.writeString(kb.resolve("accrual.helm.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"helm","repo":"accrual"}}
                {"node":{"id":"deployment:accrual","kind":"deployment","env":"prod","attrs":{"env":{"ACCRUAL_DB_URL":"jdbc:postgresql://pg-prod34.quillon.net:5432/accrual","DB_URL":"jdbc:postgresql://pg-prod34.quillon.net:5432/accrual"}},"evidence":{"file":"values-prod.yml"}}}
                """);
        return fleet;
    }

    @Test
    void aContradictionIsListedReportedAnonymisedAndUnpacked() throws IOException {
        Path fleet = fleet("""
                accrual:
                  db:
                    url: ${ACCRUAL_DB_URL:jdbc:postgresql://localhost:5432/accrual}
                """);
        Run list = run("gap", fleet.toString());
        assertThat(list.exit()).isZero();
        assertThat(list.out()).contains("database:accrual-service  reads or writes 1 table(s), but no database server is known for it");

        // the classpath the fleet's export cached for the repo's root
        Path jar = Path.of(CommandLine.class.getProtectionDomain().getCodeSource().getLocation().getPath());
        Path cache = Files.createDirectories(fleet.resolve(".cache/kb-classpath/accrual/repo"));
        Files.writeString(cache.resolve("classpath.txt"), jar + "\n");
        Run report = run("gap", fleet.toString(), "database:accrual-service");
        assertThat(report.exit()).as(report.out()).isZero();
        Path file = fleet.resolve(".cache/gap/database-accrual-service/report.md");
        String text = Files.readString(file);
        assertThat(text.toLowerCase()).as("no name of the service's own leaves").doesNotContain("quillon", "accrual");
        GapBundle b = GapBundle.parse(text);
        assertThat(b.files().keySet()).as("the setup, the properties it binds, the configuration, the deployment; not the rest")
                .hasSize(6).contains("src/main/resources/application.yml", "deploy/prod.env", "libraries.txt");
        assertThat(b.files().values()).noneMatch(c -> c.contains("unrelated"));
        assertThat(b.files().get("libraries.txt")).as("the classpath the fleet cached (a library outside the public ones, its name replaced): " + jar)
                .startsWith("info.").contains(":4.7.7").doesNotContain("picocli");
        assertThat(text).contains("sets up a connection (DataSource, HikariConfig, setJdbcUrl", "binds the configuration", "env var ",
                "uses one (JdbcTemplate): in the slice as an example");
        assertThat(b.files().get("src/main/resources/application.yml")).as("a local default stays local").contains("//localhost:5432/");
        Matcher placeholder = Pattern.compile("\\$\\{(\\w+):").matcher(b.files().get("src/main/resources/application.yml"));
        assertThat(placeholder.find()).isTrue();
        assertThat(b.files().get("deploy/prod.env")).as("the env var the configuration reads keeps its (mapped) name")
                .contains(placeholder.group(1) + "=jdbc:postgresql://");
        assertThat(b.field("selfCheck")).isEqualTo("reproduces");
        assertThat(Files.readString(file.resolveSibling("mapping.txt"))).contains("= quillon", "= accrual");

        Run unpack = run("gap", "unpack", file.toString(), "--to", tmp.resolve("slice").toString());
        assertThat(unpack.exit()).as(unpack.out()).isZero();
        assertThat(unpack.out()).contains("it shows the gap");
        assertThat(tmp.resolve("slice/deploy/prod.env")).exists();

        Files.writeString(tmp.resolve("damaged.md"), text.replace("5432", "5433"));
        assertThat(run("gap", "unpack", tmp.resolve("damaged.md").toString()).exit()).isEqualTo(2);

        // #384: the same bundle as QR codes, carried as phone photos of the screen
        Run qr = run("gap", fleet.toString(), "database:accrual-service", "--qr");
        assertThat(qr.exit()).as(qr.out()).isZero();
        assertThat(qr.out()).contains("QR code(s)");
        List<String> args = new ArrayList<>(List.of("gap", "unpack"));
        try (var files = Files.list(file.getParent())) {
            // photographed last code first
            for (Path code : files.filter(p -> p.getFileName().toString().matches("qr-\\d+\\.png")).sorted(Comparator.reverseOrder()).toList()) {
                args.add(GapQrTest.photo(code, tmp.resolve(code.getFileName() + ".jpg")).toString());
            }
        }
        assertThat(args).as("the bundle needs several codes").hasSizeGreaterThan(3);
        args.addAll(List.of("--to", tmp.resolve("slice-qr").toString()));
        Run fromPhoto = run(args.toArray(String[]::new));
        assertThat(fromPhoto.exit()).as(fromPhoto.out()).isZero();
        assertThat(fromPhoto.out()).contains("it shows the gap");
        Files.copy(file.resolveSibling("qr-01.png"), tmp.resolve("only-first.png"));
        Run partial = run("gap", "unpack", tmp.resolve("only-first.png").toString());
        assertThat(partial.exit()).isEqualTo(2);
    }

    /** The anonymised slice still says what logast reads: a Spring datasource URL from the deployment resolves to a server. */
    @Test
    void theSliceKeepsWhatLogastReads() throws IOException {
        Path fleet = fleet("""
                spring:
                  datasource:
                    url: ${DB_URL}
                """);
        Run report = run("gap", fleet.toString(), "--service", "accrual-service", "--expect", "database");
        assertThat(report.exit()).as(report.out()).isZero();
        GapBundle b = GapBundle.parse(Files.readString(fleet.resolve(".cache/gap/database-accrual-service/report.md")));
        assertThat(b.field("selfCheck")).as(b.prose()).isEqualTo("does not reproduce");
        assertThat(b.prose()).contains("the slice DOES give a database server (prod: postgres ");
    }
}

package dev.logast.export;

import dev.logast.facts.FactWriter;
import dev.logast.facts.Header;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #392: Docker Compose files as deployments, one environment per file. */
class ComposeExtractorTest {
    @TempDir
    Path tmp;

    @Test
    void eachComposeServiceIsADeploymentInTheEnvironmentItsFileNames() throws IOException {
        Path repo = tmp.resolve("shop");
        Path infra = Files.createDirectories(repo.resolve("infra"));
        Files.createDirectories(repo.resolve("apps/backend/src/main/java"));
        Files.writeString(infra.resolve("compose.yaml"), """
                services:
                  backend:
                    build: ../apps/backend
                    environment:
                      SPRING_DATASOURCE_URL: jdbc:postgresql://db:5432/shop
                  db:
                    image: postgres:16
                """);
        Files.writeString(infra.resolve("compose.prod.yaml"), """
                services:
                  backend:
                    image: ghcr.io/example/backend:${TAG:-latest}
                    build:
                      context: ../apps/backend
                    env_file: [prod.env]
                    environment:
                      - SPRING_DATASOURCE_URL=${DB_URL}
                      - DB_PASSWORD=${DB_PASSWORD}
                      - KAFKA_BROKERS
                """);
        Files.writeString(infra.resolve("prod.env"), "# prod\nexport LOG_LEVEL=info\nAPI_TOKEN=\"s3cr3t-value-123\"\n");
        Files.writeString(infra.resolve(".env"), "DB_URL=jdbc:postgresql://pg-prod.example.net:5432/shop\n");

        assertThat(RepoExport.roots(repo)).extracting(RepoExport.Root::kind).contains("compose");
        StringWriter out = new StringWriter();
        try (FactWriter fw = new FactWriter(out, Header.of(ComposeExtractor.ID, "test", "shop", null))) {
            assertThat(ComposeExtractor.extract(repo.toAbsolutePath().normalize(), List.of(repo.toAbsolutePath().normalize().resolve("infra")), fw)).isEmpty();
        }
        List<String> lines = out.toString().lines().toList();
        String prod = lines.stream().filter(l -> l.contains("\"id\":\"deployment:backend\"") && l.contains("\"env\":\"prod\"")).findFirst().orElseThrow();
        assertThat(prod).as(out.toString()).contains("\"source\":\"compose\"", "\"buildContext\":\"apps/backend\"",
                "\"SPRING_DATASOURCE_URL\":\"jdbc:postgresql://pg-prod.example.net:5432/shop\"", "\"LOG_LEVEL\":\"info\"",
                "\"KAFKA_BROKERS\":\"\"", "\"images\":[\"ghcr.io/example/backend:latest\"]", "\"file\":\"infra/compose.prod.yaml\"")
                .as("a secret is never a fact").doesNotContain("s3cr3t");
        assertThat(lines).anySatisfy(l -> assertThat(l).contains("\"id\":\"deployment:backend\"", "\"env\":\"compose\"",
                "\"SPRING_DATASOURCE_URL\":\"jdbc:postgresql://db:5432/shop\""));
        assertThat(lines).anySatisfy(l -> assertThat(l).contains("\"from\":\"deployment:backend\"", "\"kind\":\"deploys\"",
                "\"to\":\"image:ghcr.io/example/backend\""));
        assertThat(lines).anySatisfy(l -> assertThat(l).contains("\"id\":\"deployment:db\"", "\"images\":[\"postgres:16\"]"));
    }
}

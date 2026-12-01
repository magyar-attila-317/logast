package dev.logast.cli;

import dev.logast.fleet.FleetRepos;
import dev.logast.fleet.FleetScaffold;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #357: a fleet repo gets every schema its files use, and `logast fleet sync` keeps them in step after an upgrade. */
class FleetSchemasTest {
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

    @Test
    void everyFleetFileNamesItsSchemaAndASecondSyncChangesNothing() throws IOException {
        Files.writeString(tmp.resolve(FleetRepos.FILE), "repos:\n  - https://github.com/org/orders.git\n");   // existed: kept by init
        FleetScaffold.write(tmp, "shop", "abc1234");
        Path maps = Files.createDirectories(tmp.resolve("kb/mappings"));
        Files.writeString(maps.resolve("jobs.yaml"), "mappings: []\r\n");

        FleetSchemas.Result first = FleetSchemas.sync(tmp, "v9.9.9", true);
        assertThat(first.files()).contains("schemas/logast.schema.json", "schemas/repos.schema.json",
                "schemas/vocabulary-worksheet.schema.json", "kb/schemas/knowledge.schema.json", "kb/schemas/mapping.schema.json",
                "repos.yaml", "kb/knowledge.yml", "kb/mappings/jobs.yaml");
        assertThat(first.ref()).isEqualTo("abc1234 → v9.9.9");
        for (String f : new String[]{"schemas/logast.schema.json", "schemas/repos.schema.json", "kb/schemas/knowledge.schema.json",
                "kb/schemas/mapping.schema.json"}) {
            assertThat(tmp.resolve(f)).isRegularFile();
        }
        assertThat(Files.readString(tmp.resolve("repos.yaml"))).startsWith("# $schema: schemas/repos.schema.json\n"
                + "# yaml-language-server: $schema=schemas/repos.schema.json\nrepos:");
        assertThat(Files.readString(tmp.resolve("kb/knowledge.yml"))).startsWith("# $schema: schemas/knowledge.schema.json\n");
        assertThat(Files.readString(maps.resolve("jobs.yaml"))).as("a CRLF file keeps CRLF")
                .isEqualTo("# $schema: ../schemas/mapping.schema.json\r\n# yaml-language-server: $schema=../schemas/mapping.schema.json\r\nmappings: []\r\n");
        String workflow = Files.readString(tmp.resolve(FleetScaffold.WORKFLOW));
        assertThat(workflow).contains("LOGAST_REF: v9.9.9").doesNotContain("abc1234");
        assertThat(workflow.replace("v9.9.9", "abc1234")).as("only that line changed")
                .isEqualTo(FleetScaffold.files("shop", "abc1234").get(FleetScaffold.WORKFLOW));

        assertThat(FleetSchemas.sync(tmp, "v9.9.9", true).changed()).as("in step: nothing to do").isFalse();

        Files.writeString(tmp.resolve("kb/schemas/mapping.schema.json"), "{}");   // an older logast's copy
        assertThat(run("fleet", "sync", "--dir", tmp.toString(), "--check").exit()).isEqualTo(1);
        assertThat(Files.readString(tmp.resolve("kb/schemas/mapping.schema.json"))).as("--check writes nothing").isEqualTo("{}");
        Run synced = run("fleet", "sync", "--dir", tmp.toString());
        assertThat(synced.exit()).isZero();
        assertThat(synced.out()).contains("updated: kb/schemas/mapping.schema.json");
        assertThat(run("fleet", "sync", "--dir", tmp.toString(), "--check").exit()).isZero();
        assertThat(run("fleet", "sync", "--dir", tmp.resolve("kb").toString()).exit()).as("not a fleet repo").isEqualTo(2);
    }

    @Test
    void theWorkflowBuildsTheReleaseOrCommitOfThisLogast() {
        assertThat(FleetCommands.Init.ref("logast 0.7.3 (v0.7.3)")).isEqualTo("v0.7.3");
        assertThat(FleetCommands.Init.ref("logast 0.7.3 (v0.7.3-2-gabc1234-dirty)")).isEqualTo("abc1234");
        assertThat(FleetCommands.Init.ref("logast dev (5f56714f)")).isEqualTo("5f56714f");
        assertThat(FleetCommands.Init.ref("logast dev (unknown)")).isEqualTo("main");
    }
}

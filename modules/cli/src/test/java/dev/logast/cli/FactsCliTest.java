package dev.logast.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** #152: `logast facts validate` reports each broken line as file:line and exits 1. */
class FactsCliTest {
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

    /** #352: a mapping file to start from: the explained layout, or filled from facts; an existing file is kept. */
    @Test
    void newMappingWritesAStub() throws IOException {
        Run plain = run("facts", "new-mapping", "pipelines");
        assertThat(plain.exit()).isZero();
        assertThat(plain.out()).contains("- name: pipelines", "match:", "--explain");
        Path kb = Files.createDirectories(tmp.resolve("kb"));
        Files.writeString(kb.resolve("s.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"flyway","repo":"scheduler"}}
                {"node":{"id":"row:sched.pipeline:1","kind":"row","attrs":{"name":"monday"},"evidence":{"file":"V1.sql"}}}
                """);
        Path out = tmp.resolve("m/pipelines.yaml");
        assertThat(run("facts", "new-mapping", "pipelines", "--kb", kb.toString(), "--from", "row:sched.pipeline:", "--out", out.toString()).exit()).isZero();
        assertThat(Files.readString(out)).contains("match: {kind: row, idPrefix: \"row:sched.pipeline:\"}", "#   name: monday");
        assertThat(run("facts", "new-mapping", "pipelines", "--kb", kb.toString(), "--from", "row", "--out", out.toString()).exit())
                .as("kept").isEqualTo(1);
        assertThat(run("facts", "new-mapping", "pipelines", "--kb", kb.toString(), "--from", "nothing").exit()).isEqualTo(1);
    }

    /** #330: logast's docs by name: a page, a rule, a setting, the mappings guide; an unknown name gets null. */
    @Test
    void logastDocsByName() {
        Path docs = Path.of("").toAbsolutePath().getParent().getParent().resolve("docs");   // the test runs in modules/cli
        LogastDocs d = new LogastDocs(docs);
        assertThat(d.get("configuration")).contains("logast.yaml");
        assertThat(d.get("docs/fleet.md")).contains("What a repo deploys");
        String rule = dev.logast.catalog.RuleCatalog.all().iterator().next();
        assertThat(d.get(rule.toLowerCase(java.util.Locale.ROOT))).startsWith("Rule " + rule + " (packs: ");
        assertThat(d.get("metrics.amounts")).startsWith("Setting metrics.amounts (logast.yaml)").contains("default: ");
        assertThat(d.get("mappings")).contains("### How a rule works", "## A stub to start from", "mappings:\n  - name: example");
        assertThat(d.get("no-such-thing")).isNull();
        assertThat(d.names()).anyMatch(n -> n.startsWith("pages: ") && n.contains("configuration"))
                .anyMatch(n -> n.startsWith("settings: ") && n.contains("metrics.amounts"));
        assertThat(d.summary()).contains("Pages: ", "mappings");
    }

    /** #156: the server entry for any MCP client's configuration; (#201) in code mode unless --tools. */
    @Test
    void mcpConfigPrintsTheServerEntry() throws IOException {
        Run r = run("mcp", "config", "--kb", tmp.toString());
        assertThat(r.exit()).isZero();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.out());
        assertThat(json.at("/mcpServers/logast-kb/command").asText()).isEqualTo("logast");
        assertThat(json.at("/mcpServers/logast-kb/args").toString())
                .isEqualTo("[\"mcp\",\"--kb\",\"" + tmp.toAbsolutePath().normalize() + "\",\"--code-mode\"]");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(run("mcp", "config", "--kb", tmp.toString(), "--tools").out())
                .at("/mcpServers/logast-kb/args").toString())
                .isEqualTo("[\"mcp\",\"--kb\",\"" + tmp.toAbsolutePath().normalize() + "\"]");
    }

    /** #358: a github: knowledge base is written into the entry as given, not as a local path. */
    @Test
    void mcpConfigKeepsAGithubKnowledgeBaseAsWritten() throws IOException {
        Run r = run("mcp", "config", "--kb", "github:org/fleet@kb");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.out()).at("/mcpServers/logast-kb/args").toString())
                .isEqualTo("[\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--code-mode\"]");
    }

    /** #361: the entry passes the refresh interval; `mcp refresh` with only local folders has nothing to do. */
    @Test
    void mcpRefreshInterval() throws IOException {
        Run r = run("mcp", "config", "--kb", "github:org/fleet@kb", "--refresh", "5");
        assertThat(new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.out()).at("/mcpServers/logast-kb/args").toString())
                .isEqualTo("[\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--refresh\",\"5\",\"--code-mode\"]");
        Run refresh = run("mcp", "refresh", "--kb", tmp.toString());
        assertThat(refresh.exit()).isZero();
        assertThat(refresh.out()).contains("no remote knowledge base in --kb: nothing to refresh");
    }

    /** OpenCode reads its own shape (mcp.servers, type local, one command array) and ignores the mcpServers entry. */
    @Test
    void mcpConfigForOpenCode() throws IOException {
        Run r = run("mcp", "config", "--client", "opencode2", "--kb", tmp.toString(), "--code-mode");
        assertThat(r.exit()).isZero();
        var json = new com.fasterxml.jackson.databind.ObjectMapper().readTree(r.out());
        assertThat(json.has("mcpServers")).isFalse();
        assertThat(json.at("/mcp/servers/logast-kb/type").asText()).isEqualTo("local");
        assertThat(json.at("/mcp/servers/logast-kb/args").isMissingNode()).isTrue();
        assertThat(json.at("/mcp/servers/logast-kb/command").toString())
                .isEqualTo("[\"logast\",\"mcp\",\"--kb\",\"" + tmp.toAbsolutePath().normalize() + "\",\"--code-mode\"]");
        assertThat(run("mcp", "config", "--client", "cursor-ish").exit()).isEqualTo(2);
        var one = new com.fasterxml.jackson.databind.ObjectMapper().readTree(run("mcp", "config", "--client", "opencode1").out());
        assertThat(one.at("/mcp/logast-kb/type").asText()).isEqualTo("local");
        assertThat(one.at("/mcp/logast-kb/enabled").asBoolean()).isTrue();
        assertThat(one.at("/mcp/servers").isMissingNode()).isTrue();
    }

    /** #210: clients start the server without a shell, so the entry asks the server itself to log its stderr. */
    @Test
    void mcpConfigLogsWithoutAShell() throws IOException {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        String tmpdir = Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize().toString();
        assertThat(json.readTree(run("mcp", "config", "--kb", tmp.toString(), "--code-mode", "--log").out())
                .at("/mcpServers/logast-kb/args").toString())
                .endsWith("\"--code-mode\",\"--log\",\"" + Path.of(tmpdir, "logast-mcp-code.log") + "\"]");
        Path f = tmp.resolve("mine.log");
        assertThat(json.readTree(run("mcp", "config", "--log", f.toString(), "--kb", tmp.toString(), "--tools").out())
                .at("/mcpServers/logast-kb/args").toString())
                .isEqualTo("[\"mcp\",\"--kb\",\"" + tmp.toAbsolutePath().normalize() + "\",\"--log\",\"" + f.toAbsolutePath() + "\"]");
    }

    /** #210: the server's stderr and its messages in and out go to the --log file too, and a --kb path that does not exist is named there. */
    @Test
    void mcpLogsToItsFileAndNamesAMissingKb() throws IOException {
        Path missing = tmp.resolve("kb 2>>err.log");
        Path log = tmp.resolve("logs/mcp.log");
        var in = System.in;
        var err = System.err;
        try {
            System.setIn(new java.io.ByteArrayInputStream(
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n".getBytes(StandardCharsets.UTF_8)));
            System.setErr(new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
            assertThat(run("mcp", "--kb", missing.toString(), "--log", log.toString()).exit()).isZero();
        } finally {
            System.setIn(in);
            System.setErr(err);
        }
        String logged = Files.readString(log);
        assertThat(logged).contains("facts from --kb").contains(missing + " does not exist: no facts from it")
                .contains("> {\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}\n");
        assertThat(logged.lines().filter(l -> l.startsWith("< {")).toList()).singleElement().asString().contains("\"id\":1");
    }

    @Test
    void validFilesPassAndBrokenLinesAreNamed() throws IOException {
        String header = "{\"header\":{\"schema\":\"kb-facts/0\",\"extractor\":\"java\",\"repo\":\"shipping\"}}\n";
        Path good = Files.writeString(tmp.resolve("good.jsonl"), header
                + "{\"node\":{\"id\":\"service:shipping\",\"kind\":\"service\",\"evidence\":{\"file\":\"build.gradle.kts\"}}}\n");
        Path bad = Files.writeString(tmp.resolve("bad.jsonl"), header
                + "{\"node\":{\"id\":\"shipping\",\"kind\":\"service\",\"evidence\":{\"file\":\"build.gradle.kts\"}}}\n");

        Run ok = run("facts", "validate", good.toString());
        assertThat(ok.exit()).isZero();
        assertThat(ok.out()).contains("good.jsonl: 1 nodes, 0 edges, valid");

        Run failed = run("facts", "validate", good.toString(), bad.toString());
        assertThat(failed.exit()).isEqualTo(1);
        assertThat(failed.out()).contains(bad + ":2: id 'shipping' is not <kind>:<name>");
    }

    /** #213: golden tests for mappings (--test, --update) and --explain for one node. */
    @Test
    void mappingsHaveGoldenTestsAndExplain() throws IOException {
        Path maps = Files.createDirectories(tmp.resolve("mappings/tests"));
        Path mapping = tmp.resolve("mappings/teams.yaml");
        Files.writeString(mapping, """
                mappings:
                  - name: teams
                    match: {kind: row, idPrefix: "row:owners:"}
                    nodes:
                      - {id: "team:{owner | lower}", kind: team}
                """);
        Files.writeString(maps.resolve("teams.input.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"test","repo":"test"}}
                {"node":{"id":"row:owners:1","kind":"row","attrs":{"owner":"Billing"},"evidence":{"file":"V1.sql"}}}
                {"node":{"id":"row:owners:2","kind":"row","attrs":{"team":"Orders"},"evidence":{"file":"V1.sql"}}}
                """);
        Run first = run("facts", "map", "--test", tmp.resolve("mappings").toString());
        assertThat(first.exit()).as(first.out()).isEqualTo(1);
        assertThat(first.out()).contains("✗ teams: no tests/teams.expected.jsonl (--update writes it)", "+ {\"node\":{\"id\":\"team:billing\"");
        assertThat(run("facts", "map", "--test", tmp.resolve("mappings").toString(), "--update").exit()).isZero();
        Run pass = run("facts", "map", "--test", tmp.resolve("mappings").toString());
        assertThat(pass.exit()).as(pass.out()).isZero();
        assertThat(pass.out()).contains("✓ teams: 1 facts as expected");
        Files.writeString(mapping, Files.readString(mapping).replace("{owner | lower}", "{owner | upper}"));
        Run fail = run("facts", "map", "--test", tmp.resolve("mappings").toString());
        assertThat(fail.exit()).isEqualTo(1);
        assertThat(fail.out()).contains("- {\"node\":{\"id\":\"team:billing\"", "+ {\"node\":{\"id\":\"team:BILLING\"");

        var err = System.err;
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        try {
            System.setErr(new PrintStream(e, true, StandardCharsets.UTF_8));
            run("facts", "map", "--mapping", mapping.toString(), maps.resolve("teams.input.jsonl").toString(), "--explain", "row:owners:2");
        } finally {
            System.setErr(err);
        }
        assertThat(e.toString(StandardCharsets.UTF_8)).contains("explain row:owners:2:", "rule teams: matched",
                "skipped: {owner | upper} has no value; there are: _id, _kind, team");
    }
}

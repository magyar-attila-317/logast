package dev.logast.kb;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #156: the knowledge base's questions, and the MCP server that asks them over stdio. */
class McpServerTest {
    @TempDir
    Path tmp;

    private static final String BILLING = """
            {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing","commit":"abc1234def"}}
            {"node":{"id":"endpoint:billing:POST /invoices","kind":"endpoint","attrs":{"method":"POST","path":"/invoices"},"evidence":{"file":"src/main/java/InvoiceController.java","line":20}}}
            {"node":{"id":"job:billing:LedgerSync.sync","kind":"job","attrs":{"cron":"0 0 5 * * *"},"evidence":{"file":"src/main/java/LedgerSync.java","line":12}}}
            {"node":{"id":"bean:billing:com.example.SyncJob","kind":"bean","attrs":{"profiles":["sync"]},"evidence":{"file":"src/main/java/SyncJob.java","line":8}}}
            {"edge":{"from":"endpoint:billing:POST /invoices","kind":"writes","to":"table:billing.invoice","attrs":{"via":"InvoiceRepository.save"},"provenance":"extracted","evidence":{"file":"src/main/java/InvoiceController.java","line":21}}}
            {"edge":{"from":"job:billing:LedgerSync.sync","kind":"reads","to":"table:billing.invoice","provenance":"extracted","evidence":{"file":"src/main/java/LedgerSync.java","line":14}}}
            {"edge":{"from":"job:billing:LedgerSync.sync","kind":"writes","to":"table:audit.event","provenance":"extracted","evidence":{"file":"src/main/java/LedgerSync.java","line":15}}}
            {"edge":{"from":"bean:billing:com.example.SyncJob","kind":"active-with","to":"profile:billing:sync","provenance":"extracted","evidence":{"file":"src/main/java/SyncJob.java","line":7}}}
            {"edge":{"from":"job:billing:LedgerSync.sync","kind":"runs","to":"bean:billing:com.example.SyncJob","provenance":"extracted","evidence":{"file":"src/main/java/SyncJob.java","line":8}}}
            """;
    private static final String AUDIT = """
            {"header":{"schema":"kb-facts/0","extractor":"java","repo":"audit"}}
            {"edge":{"from":"listener:audit:kafka audit-events","kind":"writes","to":"table:audit.event","provenance":"extracted","evidence":{"file":"src/main/java/AuditListener.java","line":30}}}
            {"node":{"id":"bad","kind":"service","evidence":{"file":"x"}}}
            """;

    private List<Path> files() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("kb/nested"));
        Files.writeString(tmp.resolve("kb/billing.jsonl"), BILLING);
        Files.writeString(dir.resolve("audit.jsonl"), AUDIT);
        Files.writeString(dir.resolve("notes.txt"), "not facts");
        return KnowledgeBase.factFiles(List.of(tmp.resolve("kb")));
    }

    @Test
    void questionsAreAnsweredWithTheirSources() throws IOException {
        KnowledgeBase kb = KnowledgeBase.load(files());
        assertThat(kb.files()).as("every *.jsonl below the folder").hasSize(2);
        assertThat(kb.problems()).singleElement().asString().contains("audit.jsonl:3: id 'bad' is not <kind>:<name>");

        assertThat(kb.tableAccess("event", true, 100)).as("a bare name matches any schema; writers from every repo, cited")
                .contains("table:audit.event: 2 places writes it",
                        "- job:billing:LedgerSync.sync  (billing/src/main/java/LedgerSync.java:15@abc1234)",
                        "- listener:audit:kafka audit-events  (audit/src/main/java/AuditListener.java:30)");
        assertThat(kb.tableAccess("billing.invoice", false, 100)).contains("1 place reads it", "job:billing:LedgerSync.sync");
        assertThat(kb.tableAccess("nothing", true, 100)).startsWith("No table nothing");

        assertThat(kb.find("ledger", null, 30)).contains("job:billing:LedgerSync.sync");
        assertThat(kb.find("0 0 5", "job", 30)).as("attributes are searched too").contains("job:billing:LedgerSync.sync");
        assertThat(kb.describe("job:billing:LedgerSync.sync", 50)).contains("cron=0 0 5 * * *", "-writes-> table:audit.event",
                "-runs-> bean:billing:com.example.SyncJob");
        assertThat(kb.neighbors("table:audit.event", "in", List.of("writes"), 50)).contains("listener:audit:kafka audit-events -writes->");

        assertThat(kb.path("job:billing:LedgerSync.sync", "profile:billing:sync", 8)).as("job → bean → profile")
                .contains("-runs-> bean:billing:com.example.SyncJob", "-active-with-> profile:billing:sync");
        assertThat(kb.path("profile:billing:sync", "job:billing:LedgerSync.sync", 8)).as("against the edges' direction")
                .startsWith("No forward chain");
        assertThat(kb.summary()).contains("2 facts files, 2 repos: audit, billing", "1 lines left out");
    }

    /**
     * Every tool tools/list declares has a handler: a declared tool without its case in the dispatch would compile and
     * fail only when a client calls it ("unknown tool").
     */
    @Test
    void everyListedToolIsHandled() throws IOException {
        List<Path> files = files();
        McpServer server = new McpServer(() -> files, "1.2.3", new PrintStream(new ByteArrayOutputStream(), true));
        JsonNode tools = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").get("result").get("tools");
        assertThat(tools.size()).isGreaterThan(10);
        for (JsonNode t : tools) {
            com.fasterxml.jackson.databind.node.ObjectNode args = McpServer.JSON.createObjectNode();
            t.path("inputSchema").path("required").forEach(r -> args.put(r.asText(), "x"));
            com.fasterxml.jackson.databind.node.ObjectNode req = McpServer.JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 2)
                    .put("method", "tools/call");
            req.putObject("params").put("name", t.get("name").asText()).set("arguments", args);
            JsonNode reply = server.handle(req.toString());
            assertThat(reply.toString()).as(t.get("name").asText() + " is handled").doesNotContain("unknown tool");
        }
    }

    /**
     * #330: logast_docs answers about logast itself, by name, in both tool sets and without facts; an unknown name lists
     * every name.
     */
    @Test
    void logastDocsAnswersByName() {
        Docs docs = new Docs() {
            @Override
            public List<String> names() {
                return List.of("pages: configuration", "rules: LOG_IN_LOOP");
            }

            @Override
            public String get(String name) {
                return name.equals("configuration") ? "# Configuration\nlogast.yaml" : null;
            }

            @Override
            public String summary() {
                return "Pages: configuration.";
            }
        };
        for (boolean codeMode : List.of(false, true)) {
            McpServer server = new McpServer(List::of, "1.2.3", new PrintStream(new ByteArrayOutputStream(), true), null, codeMode).withDocs(docs);
            JsonNode tools = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}").get("result").get("tools");
            assertThat(tools.findValuesAsText("name")).contains("logast_docs");
            assertThat(tools.toString()).contains("Pages: configuration.");
            JsonNode page = server.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"logast_docs\","
                    + "\"arguments\":{\"name\":\"configuration\"}}}");
            assertThat(page.at("/result/content/0/text").asText()).as("no facts needed").isEqualTo("# Configuration\nlogast.yaml");
            JsonNode unknown = server.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"logast_docs\","
                    + "\"arguments\":{\"name\":\"nope\"}}}");
            assertThat(unknown.at("/result/content/0/text").asText()).contains("No 'nope'.", "rules: LOG_IN_LOOP");
        }
    }

    /** #354: an answer that touches what an export could not read says so; the summary lists every such repo. */
    @Test
    void whatTheExportCouldNotReadIsSaid() throws IOException {
        Path kb = Files.createDirectories(tmp.resolve("kb354/deploys"));
        Files.writeString(kb.resolve("export-problems.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"export","repo":"deploys"}}
                {"node":{"id":"export-problem:deploys:1","kind":"export-problem","attrs":{"area":"helm","repo":"deploys","text":"prod: helmfile name=demo failed: values file matching \\"shop-services/values-default.yaml\\" does not exist"},"evidence":{"file":"deploy/helmfile-prod.yaml"}}}
                """);
        Files.writeString(kb.resolve("other.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing"}}
                {"node":{"id":"service:billing","kind":"service","attrs":{"name":"billing"},"evidence":{"file":"build.gradle"}}}
                """);
        List<Path> files = KnowledgeBase.factFiles(List.of(tmp.resolve("kb354")));
        for (boolean codeMode : List.of(false, true)) {
            McpServer server = new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream(), true), null, codeMode);
            String tool = codeMode ? "query" : "find";
            String touching = codeMode ? "{\"code\":\"return 'shop-services'\"}" : "{\"text\":\"shop-services\"}";
            String elsewhere = codeMode ? "{\"code\":\"return 'billing'\"}" : "{\"text\":\"billing\"}";
            assertThat(answer(server, tool, touching)).as(tool).contains("facts may be missing, not absent",
                    "deploys (helm): prod: helmfile name=demo failed");
            assertThat(answer(server, tool, elsewhere)).as(tool).doesNotContain("missing, not absent");
        }
        assertThat(answer(new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream(), true)), "summary", "{}"))
                .contains("NOT READ by the export", "deploys: 1 problem(s)");
    }

    /** #358: where a remote knowledge base stands ends the summary and code mode's api. */
    @Test
    void theSummarySaysWhereARemoteKnowledgeBaseStands() throws IOException {
        List<Path> files = files();
        for (boolean codeMode : List.of(false, true)) {
            McpServer server = new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream(), true), null, codeMode)
                    .withNotes(() -> List.of("github:org/fleet@kb: commit aaaaaaa, checked 3 min ago"));
            assertThat(answer(server, codeMode ? "api" : "summary", "{}")).as(codeMode ? "api" : "summary")
                    .contains("github:org/fleet@kb: commit aaaaaaa, checked 3 min ago");
        }
    }

    /** #361: facts from a newer logast than the server: the summary says so (kinds it does not know are missing). */
    @Test
    void theSummarySaysWhenTheFactsComeFromANewerLogast() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("newer"));
        Files.writeString(dir.resolve("orders.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"export","extractorVersion":"0.8.0 (abc1234)","repo":"orders"}}
                {"node":{"id":"service:orders","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
                """);
        List<Path> fs = KnowledgeBase.factFiles(List.of(dir));
        PrintStream quiet = new PrintStream(new ByteArrayOutputStream(), true);
        for (boolean codeMode : List.of(false, true)) {
            assertThat(answer(new McpServer(() -> fs, "0.7.6 (def5678)", quiet, null, codeMode), codeMode ? "api" : "summary", "{}"))
                    .contains("these facts were written by logast 0.8.0, newer than this server (0.7.6 (def5678))", "logast update");
        }
        for (String same : List.of("0.8.0 (abc1234)", "0.10.0 (x)", "dev")) {
            assertThat(answer(new McpServer(() -> fs, same, quiet), "summary", "{}")).as(same).doesNotContain("newer than this server");
        }
    }

    private static String answer(McpServer server, String tool, String args) {
        return server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
                + "\",\"arguments\":" + args + "}}").at("/result/content/0/text").asText();
    }

    /** #244: what the team tells an assistant first comes with the server's instructions, after when to use it. */
    @Test
    void theTeamsAboutIsInTheInstructions() throws IOException {
        files();
        Files.writeString(tmp.resolve("kb/knowledge.yml"), "about: |\n  Jobs run from the scheduler's tables, not from cron.\n");
        List<Path> withKnowledge = KnowledgeBase.factFiles(List.of(tmp.resolve("kb")));
        McpServer server = new McpServer(() -> withKnowledge, "1.2.3", new PrintStream(new ByteArrayOutputStream(), true));
        JsonNode init = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{}}}");
        assertThat(init.at("/result/instructions").asText()).as(init.toString())
                .contains("Repos: audit, billing.", "\nFrom the team: Jobs run from the scheduler's tables, not from cron.");
    }

    @Test
    void theServerSpeaksMcpOverStdio() throws IOException {
        List<Path> files = files();
        ByteArrayOutputStream log = new ByteArrayOutputStream();
        McpServer server = new McpServer(() -> files, "1.2.3", new PrintStream(log, true));
        String in = String.join("\n",
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-03-26\",\"capabilities\":{}}}",
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}",
                "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"writers_of\",\"arguments\":{\"table\":\"audit.event\"}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"writers_of\",\"arguments\":{}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"nope\",\"arguments\":{}}}",
                "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"resources/list\"}",
                "not json",
                "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"ping\"}") + "\n";
        StringWriter out = new StringWriter();
        server.run(new BufferedReader(new StringReader(in)), out);
        List<JsonNode> replies = new ArrayList<>();
        for (String line : out.toString().split("\n")) {
            replies.add(McpServer.JSON.readTree(line));
        }

        assertThat(replies).as("a reply per request, none for the notification").hasSize(8);
        JsonNode init = replies.get(0).get("result");
        assertThat(init.get("protocolVersion").asText()).as("the client's version").isEqualTo("2025-03-26");
        assertThat(init.at("/serverInfo/version").asText()).isEqualTo("1.2.3");
        assertThat(init.has("capabilities")).isTrue();
        assertThat(init.get("instructions").asText()).as("#200: what is loaded and where to look, before the client guesses")
                .contains("Loaded now: 2 repos; ", "Where to look:", "- job (1): scheduled work", "- endpoint (1): ");
        assertThat(init.get("instructions").asText()).as("#244: when to come here, first, with the repos by name")
                .startsWith("When to use: for any question that reaches beyond the repo you are working in")
                .containsPattern("\\nRepos: \\S+, \\S+\\.");
        List<String> tools = new ArrayList<>();
        replies.get(1).at("/result/tools").forEach(t -> tools.add(t.get("name").asText()));
        assertThat(tools).containsExactly("summary", "find", "describe", "neighbors", "path", "runs_on", "next_runs", "lineage", "risks",
                "secrets", "workflow_refs", "flows", "propose_flow", "propose_summary", "unknown_terms", "runners", "term", "read_name",
                "writers_of", "readers_of", "logast_docs");
        replies.get(1).at("/result/tools").forEach(t -> assertThat(t.at("/inputSchema/properties").size())
                .as("#186: model APIs that refuse an object schema without properties: " + t.get("name")).isPositive());
        replies.get(1).at("/result/tools").forEach(t -> assertThat(t.at("/inputSchema/required").isMissingNode() || !t.at("/inputSchema/required").isEmpty())
                .as("#186: no empty required list: " + t.get("name")).isTrue());
        assertThat(replies.get(1).at("/result/tools/18/inputSchema/required/0").asText()).isEqualTo("table");
        assertThat(replies.get(2).at("/result/isError").asBoolean()).isFalse();
        assertThat(replies.get(2).at("/result/content/0/text").asText()).contains("table:audit.event: 2 places writes it");
        assertThat(replies.get(3).at("/result/isError").asBoolean()).as("a missing argument is the tool's error").isTrue();
        assertThat(replies.get(4).at("/error/code").asInt()).as("an unknown tool").isEqualTo(-32602);
        assertThat(replies.get(5).at("/error/code").asInt()).as("an unknown method").isEqualTo(-32601);
        assertThat(replies.get(6).at("/error/code").asInt()).as("a line that is not JSON").isEqualTo(-32700);
        assertThat(replies.get(7).get("id").asInt()).isEqualTo(7);
        assertThat(log.toString()).as("diagnostics on the log, never on stdout").contains("2 facts files");
    }

    /** #202: a 2026-07-28 client (no initialize; server/discover, _meta on every request) and an older one, same process. */
    @Test
    void bothProtocolEras() throws IOException {
        List<Path> files = files();
        McpServer server = new McpServer(() -> files, "1.2.3", new PrintStream(new ByteArrayOutputStream()));
        String meta = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{},\"io.modelcontextprotocol/clientInfo\":{\"name\":\"t\",\"version\":\"1\"}}";
        JsonNode discover = server.handle("{\"jsonrpc\":\"2.0\",\"id\":\"d\",\"method\":\"server/discover\",\"params\":{" + meta + "}}");
        JsonNode d = discover.get("result");
        assertThat(d.get("resultType").asText()).isEqualTo("complete");
        assertThat(d.get("supportedVersions").get(0).asText()).isEqualTo("2026-07-28");
        assertThat(d.has("capabilities") && d.get("capabilities").has("tools")).isTrue();
        assertThat(d.get("instructions").asText()).contains("Loaded now: ");
        assertThat(d.get("ttlMs").asLong()).isPositive();
        assertThat(d.get("cacheScope").asText()).isEqualTo("private");
        assertThat(d.at("/_meta/io.modelcontextprotocol~1serverInfo/version").asText()).isEqualTo("1.2.3");

        JsonNode list = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + meta + "}}").get("result");
        assertThat(list.get("resultType").asText()).isEqualTo("complete");
        assertThat(list.get("tools").size()).isEqualTo(21);
        assertThat(list.has("ttlMs") && list.has("cacheScope")).isTrue();
        JsonNode call = server.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{" + meta
                + ",\"name\":\"writers_of\",\"arguments\":{\"table\":\"audit.event\"}}}").get("result");
        assertThat(call.get("resultType").asText()).isEqualTo("complete");
        assertThat(call.at("/content/0/text").asText()).contains("table:audit.event: 2 places writes it");

        JsonNode old = server.handle("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"server/discover\",\"params\":{\"_meta\":{"
                + "\"io.modelcontextprotocol/protocolVersion\":\"1900-01-01\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
        assertThat(old.at("/error/code").asInt()).as("an unsupported version").isEqualTo(-32022);
        assertThat(old.at("/error/data/supported/0").asText()).isEqualTo("2026-07-28");
        assertThat(old.at("/error/data/requested").asText()).isEqualTo("1900-01-01");
        JsonNode noCaps = server.handle("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\",\"params\":{\"_meta\":{"
                + "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}");
        assertThat(noCaps.at("/error/code").asInt()).as("required _meta missing").isEqualTo(-32602);

        // a legacy client in the same process: initialize, then requests without _meta, answered as before
        JsonNode init = server.handle("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-11-25\",\"capabilities\":{}}}");
        assertThat(init.at("/result/protocolVersion").asText()).isEqualTo("2025-11-25");
        assertThat(init.at("/result/resultType").isMissingNode()).isTrue();
        JsonNode legacyList = server.handle("{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/list\"}").get("result");
        assertThat(legacyList.has("resultType") || legacyList.has("ttlMs")).isFalse();
    }

    /** #195: a server whose logast was installed again says so (it runs the old code until the client restarts it). */
    @Test
    void aServerRunningAnOldInstallationSaysSo() throws IOException {
        List<Path> files = files();
        var probe = McpServer.installProbe;
        try {
            McpServer.installProbe = () -> "100:1";
            McpServer server = new McpServer(() -> files, "0.2.0 (old)", new PrintStream(new ByteArrayOutputStream()));
            String ask = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"summary\",\"arguments\":{}}}";
            assertThat(server.handle(ask).at("/result/content/0/text").asText()).doesNotContain("logast was updated")
                    .as("which logast wrote the facts").contains("written by: logast ");
            McpServer.installProbe = () -> "200:2";
            assertThat(server.handle(ask).at("/result/content/0/text").asText())
                    .contains("logast was updated since this MCP server started (it runs logast 0.2.0 (old) still). Restart the MCP client");
        } finally {
            McpServer.installProbe = probe;
        }
    }

    @Test
    void changedFactsAreReloaded() throws IOException {
        List<Path> files = files();
        McpServer server = new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream()));
        String ask = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"readers_of\",\"arguments\":{\"table\":\"audit.event\"}}}";
        assertThat(server.handle(ask).at("/result/content/0/text").asText()).contains("0 places reads it");
        Files.writeString(tmp.resolve("kb/billing.jsonl"), BILLING
                + "{\"edge\":{\"from\":\"job:billing:Report.run\",\"kind\":\"reads\",\"to\":\"table:audit.event\",\"provenance\":\"extracted\",\"evidence\":{\"file\":\"R.java\",\"line\":3}}}\n");
        assertThat(server.handle(ask).at("/result/content/0/text").asText()).contains("1 place reads it", "job:billing:Report.run");
    }

    @Test
    void noFactsSaysWhereToPutThem() {
        McpServer server = new McpServer(List::of, "1", new PrintStream(new ByteArrayOutputStream()));
        JsonNode r = server.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"summary\",\"arguments\":{}}}");
        assertThat(r.at("/result/isError").asBoolean()).isTrue();
        assertThat(r.at("/result/content/0/text").asText()).contains("--kb", "LOGAST_KB", "kb.paths", "logast export");
    }
}

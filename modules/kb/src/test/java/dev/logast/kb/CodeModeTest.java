package dev.logast.kb;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #201: code mode: two tools (api, query) instead of twenty; programs run read-only in a sandbox. */
class CodeModeTest {
    @TempDir
    Path tmp;

    private KnowledgeBase kb() throws IOException {
        Files.writeString(tmp.resolve("shop.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"orders"}}
                {"node":{"id":"service:orders","kind":"service","attrs":{},"evidence":{"file":"build.gradle.kts"}}}
                {"node":{"id":"job:orders:com.example.ExportJob","kind":"job","attrs":{"entrypoint":"quartz","cron":"0 0 2 ? * MON-FRI","zone":"UTC"},"evidence":{"file":"ExportJob.java","line":9}}}
                {"node":{"id":"table:kiosk.order_export","kind":"table","attrs":{"columns":["id"]},"evidence":{"file":"V1__export.sql","line":1}}}
                {"edge":{"from":"job:orders:com.example.ExportJob","kind":"writes","to":"table:kiosk.order_export","provenance":"extracted","evidence":{"file":"ExportJob.java","line":20}}}
                """);
        Files.writeString(tmp.resolve("billing.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing"}}
                {"node":{"id":"job:billing:com.example.InvoiceJob","kind":"job","attrs":{"cron":"0 0 3 * * *"},"evidence":{"file":"InvoiceJob.java","line":4}}}
                {"edge":{"from":"job:billing:com.example.InvoiceJob","kind":"reads","to":"table:kiosk.order_export","provenance":"extracted","evidence":{"file":"InvoiceJob.java","line":12}}}
                """);
        return KnowledgeBase.load(List.of(tmp));
    }

    @Test
    void theApiSaysWhatIsLoadedAndHowToAsk() throws IOException {
        String api = CodeMode.api(kb(), null);
        assertThat(api).contains("declare function nodes(kind: string", "declare function runs(", "Loaded now: 2 repos; ",
                "2 job", "Edge kinds: reads, writes", "job: cron, entrypoint, zone", "// Examples");
        assertThat(api).as("#215: which kinds run, which are raw values").contains("startup = one per profile",
                "Raw values to join on: property", "Filter and count in the program");
    }

    /** #255: the examples over the code's structure run as the api shows them, on facts of export --code-level. */
    @Test
    void theCodeLevelExamplesRunAsWritten() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("code"));
        Files.writeString(dir.resolve("shop.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"shop"}}
                {"node":{"id":"class:shop:com.example.ShopError","kind":"class","attrs":{"kind":"class","superChain":["java.lang.RuntimeException","java.lang.Exception","java.lang.Throwable","java.lang.Object"],"interfaces":["java.io.Serializable"],"methodCount":0,"reachedByCount":0},"evidence":{"file":"ShopError.java","line":3}}}
                {"node":{"id":"class:shop:com.example.Catalog","kind":"class","attrs":{"kind":"interface","superChain":[],"interfaces":["org.springframework.data.repository.CrudRepository"],"methodCount":2,"inheritedMethodCount":12,"reachedByCount":0},"evidence":{"file":"Catalog.java","line":5}}}
                {"node":{"id":"class:shop:com.example.StockController","kind":"class","attrs":{"kind":"class","superChain":["java.lang.Object"],"interfaces":[],"methodCount":1,"reachedByCount":1},"evidence":{"file":"StockController.java","line":8}}}
                {"node":{"id":"class:shop:com.example.StockClient","kind":"class","attrs":{"kind":"class","superChain":["java.lang.Object"],"interfaces":[],"methodCount":1,"reachedByCount":3},"evidence":{"file":"StockClient.java","line":8}}}
                {"node":{"id":"method:shop:com.example.StockController#stock(java.lang.String)","kind":"method","attrs":{"line":18,"endLine":23},"evidence":{"file":"StockController.java","line":18}}}
                {"node":{"id":"method:shop:com.example.StockClient#find(java.lang.String)","kind":"method","attrs":{"line":12,"endLine":14},"evidence":{"file":"StockClient.java","line":12}}}
                {"node":{"id":"call:shop:http GET http://stock/stock/{id}","kind":"call","attrs":{"timeout":"no","timeoutFrom":"StockClient.java:9","retry":"not known","circuitBreaker":"not known","bulkhead":"not known"},"evidence":{"file":"StockClient.java","line":13}}}
                {"edge":{"from":"method:shop:com.example.StockController#stock(java.lang.String)","kind":"calls","to":"method:shop:com.example.StockClient#find(java.lang.String)","provenance":"extracted","evidence":{"file":"StockController.java","line":22}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(dir));
        assertThat(CodeMode.api(kb, null)).contains("The code's structure (export --code-level)", "Deep inheritance", "without a timeout");
        java.util.Map<String, String> wanted = java.util.Map.of(
                "Deep inheritance", "class:shop:com.example.ShopError",
                "Large interfaces", "\"methods\":14",
                "really dispatch", "method:shop:com.example.StockClient#find(java.lang.String)",
                "without a timeout", "\"reachedBy\":3");
        for (String[] e : CodeMode.CODE_EXAMPLES) {
            CodeMode.Result r = CodeMode.run(kb, e[1]);
            assertThat(r.error()).as(e[0] + "\n" + e[1]).isNull();
            String key = wanted.keySet().stream().filter(e[0]::contains).findFirst().orElseThrow();
            assertThat(r.json()).as(e[0]).contains(wanted.get(key));
        }
    }

    @Test
    void oneProgramAnswersAQuestionOfSeveralSteps() throws IOException {
        CodeMode.Result r = CodeMode.run(kb(), """
                const svc = id => id.split(":")[1];
                return nodes("job").filter(j => runs(j.id, "2026-11-23").length).flatMap(j => out(j.id, "writes").map(w => ({
                  job: j.id, at: runs(j.id, "2026-11-23")[0], table: w.to, source: w.source,
                  readBy: into(w.to, "reads").map(e => e.from).filter(f => svc(f) !== svc(j.id)) })));
                """);
        assertThat(r.error()).isNull();
        JsonNode out = McpServer.JSON.readTree(r.json());
        assertThat(out).hasSize(1);
        assertThat(out.get(0).get("job").asText()).isEqualTo("job:orders:com.example.ExportJob");
        assertThat(out.get(0).get("at").asText()).isEqualTo("02:00");
        assertThat(out.get(0).get("readBy").get(0).asText()).isEqualTo("job:billing:com.example.InvoiceJob");
        assertThat(out.get(0).get("source").asText()).contains("ExportJob.java:20");
    }

    @Test
    void mistakesComeBackWithAHint() throws IOException {
        KnowledgeBase kb = kb();
        assertThat(CodeMode.run(kb, "return nodes('jobs').length").error()).contains("no kind 'jobs'; did you mean 'job'?", "kinds: ");
        assertThat(CodeMode.run(kb, "return nodes('job'").error()).startsWith("syntax error");
        assertThat(CodeMode.run(kb, "return 'x'.repeat(50000)").error()).contains("more than " + CodeMode.MAX_RESULT);
    }

    @Test
    void aLargeResultSaysWhatMakesItLarge() throws IOException {   // #229
        String err = CodeMode.run(kb(), """
                return Array.from({ length: 300 }, (_, i) => ({ id: "job:" + i, attrs: { text: "x".repeat(100) } }));
                """).error();
        assertThat(err).contains("more than " + CodeMode.MAX_RESULT, "a list of 300 items", "attrs ≈ 1", "return only the fields");
        assertThat(CodeMode.run(kb(), "return { jobs: Array(5000).fill('job'), n: 1 }").error()).contains("an object; jobs ≈", "(5000 items)");
    }

    @Test
    void anAnswerNamesTheSchedulesItDoesNotKnow() throws IOException {   // #228
        Files.writeString(tmp.resolve("ops.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"ops"}}
                {"node":{"id":"job:ops:com.example.CleanupJob","kind":"job","attrs":{"entrypoint":"quartz"},"evidence":{"file":"CleanupJob.java","line":3}}}
                """);
        CodeMode.Result r = CodeMode.run(kb(), "return nodes('job').filter(j => runs(j.id, '2026-11-23').length).map(j => j.id)");
        assertThat(r.json()).contains("ExportJob").doesNotContain("CleanupJob");
        assertThat(r.notes()).containsExactly("job:ops:com.example.CleanupJob: schedule not known (no schedule in the facts and nothing that runs it)");
        assertThat(r.notesText()).startsWith("Not known (say so in the answer");
        assertThat(CodeMode.run(kb(), "return runs('job:none', 'monday')").notes()).containsExactly("job:none: not in the facts");
        assertThat(CodeMode.run(kb(), "return nodes('job').length").notes()).as("nothing asked, nothing noted").isEmpty();
    }

    @Test
    void theSandboxStaysClosed() throws IOException {
        KnowledgeBase kb = kb();
        assertThat(CodeMode.run(kb, "return [typeof Java, typeof Packages, typeof java, typeof print, typeof load, typeof Polyglot].join()").json())
                .isEqualTo("\"undefined,undefined,undefined,undefined,undefined,undefined\"");
        assertThat(CodeMode.run(kb, "return Polyglot.eval('js', '1')").error()).isNotNull();
        long t0 = System.nanoTime();
        assertThat(CodeMode.run(kb, "while (true) {}").error()).startsWith("stopped: ");
        assertThat((System.nanoTime() - t0) / 1_000_000).as("stopped by its limits").isLessThan(CodeMode.TIMEOUT_MS + 3_000);
    }

    @Test
    void theFlagChoosesTheTools() throws IOException {
        KnowledgeBase kb = kb();
        List<Path> files = KnowledgeBase.factFiles(List.of(tmp));
        String list = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
        McpServer plain = new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream()), null, false);
        McpServer code = new McpServer(() -> files, "1", new PrintStream(new ByteArrayOutputStream()), null, true);
        assertThat(plain.handle(list).at("/result/tools").size()).isEqualTo(21);
        List<String> names = new ArrayList<>();
        code.handle(list).at("/result/tools").forEach(t -> names.add(t.get("name").asText()));
        assertThat(names).containsExactly("api", "query", "logast_docs");
        JsonNode answer = code.handle("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"query\","
                + "\"arguments\":{\"code\":\"return into('table:kiosk.order_export', 'reads').map(e => e.from)\"}}}");
        assertThat(answer.at("/result/isError").asBoolean()).isFalse();
        assertThat(answer.at("/result/content/0/text").asText()).isEqualTo("[\"job:billing:com.example.InvoiceJob\"]");
        assertThat(kb.nodeCount()).isPositive();
    }

    /** #204: at fleet size (about 29k nodes, 3,000 jobs) the per-job lookups of a program stay well inside its limits. */
    @Test
    void aFleetSizedQueryStaysInsideItsLimits() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("fleet"));
        for (int r = 0; r < 150; r++) {
            StringBuilder sb = new StringBuilder("{\"header\":{\"schema\":\"kb-facts/0\",\"extractor\":\"java\",\"repo\":\"s" + r + "\"}}\n");
            for (int t = 0; t < 50; t++) {
                sb.append("{\"node\":{\"id\":\"table:s").append(r).append(".t").append(t).append("\",\"kind\":\"table\",\"attrs\":{},\"evidence\":{\"file\":\"V1.sql\"}}}\n");
            }
            for (int e = 0; e < 120; e++) {
                sb.append("{\"node\":{\"id\":\"endpoint:s").append(r).append(":GET /r").append(e).append("\",\"kind\":\"endpoint\",\"attrs\":{},\"evidence\":{\"file\":\"C.java\"}}}\n");
            }
            for (int j = 0; j < 20; j++) {
                String id = "job:s" + r + ":Job" + j;
                sb.append("{\"node\":{\"id\":\"").append(id).append("\",\"kind\":\"job\",\"attrs\":{\"cron\":\"0 ").append(j)
                        .append(" 2 * * *\"},\"evidence\":{\"file\":\"Job.java\"}}}\n");
                sb.append("{\"edge\":{\"from\":\"").append(id).append("\",\"kind\":\"writes\",\"to\":\"table:s").append(r).append(".t").append(j)
                        .append("\",\"provenance\":\"extracted\",\"evidence\":{\"file\":\"Job.java\"}}}\n");
            }
            Files.writeString(dir.resolve("s" + r + ".jsonl"), sb);
        }
        KnowledgeBase kb = KnowledgeBase.load(List.of(dir));
        assertThat(kb.nodeCount()).isGreaterThan(28_000);
        CodeMode.Result r = CodeMode.run(kb, """
                return nodes("job").filter(j => runs(j.id, "2026-11-23").length && node(j.id).length)
                  .flatMap(j => out(j.id, "writes").map(w => w.to)).length;
                """);
        assertThat(r.error()).isNull();
        assertThat(r.json()).isEqualTo("3000");
    }

    /** #218: schedule() says how a job is scheduled or that it is not known; runs() follows what runs a job. */
    @Test
    void anEmptyRunsIsNotNeverScheduleSays() throws IOException {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("sched");
        java.nio.file.Files.writeString(dir.resolve("f.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"calc"}}
                {"node":{"id":"job:calc:Cron","kind":"job","attrs":{"entrypoint":"scheduled","cron":"0 0 2 * * MON"},"evidence":{"file":"A.java"}}}
                {"node":{"id":"job:calc:Unknown","kind":"job","attrs":{"entrypoint":"quartz"},"evidence":{"file":"B.java"}}}
                {"node":{"id":"job:calc:Chained","kind":"job","attrs":{"entrypoint":"startup"},"evidence":{"file":"C.java"}}}
                {"node":{"id":"job:orch:Pipe","kind":"job","attrs":{"schedule":"0 0 1 * * WED","scheduleFormat":"spring"},"evidence":{"file":"V1.sql"}}}
                {"edge":{"from":"job:orch:Pipe","kind":"runs","to":"job:calc:Chained","provenance":"extracted","evidence":{"file":"V1.sql"}}}
                {"node":{"id":"job:calc:OnDemand","kind":"job","attrs":{"entrypoint":"quartz"},"evidence":{"file":"D.java"}}}
                {"node":{"id":"job:calc:Enrich","kind":"job","attrs":{"entrypoint":"quartz","cron":"0 0 10 ? * * *"},"evidence":{"file":"E.java"}}}
                {"node":{"id":"job:calc:Import","kind":"job","attrs":{"entrypoint":"quartz"},"evidence":{"file":"F.java"}}}
                {"node":{"id":"job:calc:Ratio","kind":"job","attrs":{"entrypoint":"quartz"},"evidence":{"file":"G.java"}}}
                {"edge":{"from":"job:calc:Import","kind":"runs","to":"job:calc:Enrich","provenance":"extracted","evidence":{"file":"F.java"}}}
                {"edge":{"from":"job:calc:Enrich","kind":"runs","to":"job:calc:Ratio","provenance":"extracted","evidence":{"file":"E.java"}}}
                {"node":{"id":"job:orch:Tuesday","kind":"job","env":"ppe","attrs":{"schedule":"0 30 4 * * 2","scheduleFormat":"spring"},"evidence":{"file":"V11.sql"}}}
                {"node":{"id":"job:orch:Tuesday","kind":"job","env":"prod","attrs":{"schedule":"0 30 3 * * 2","scheduleFormat":"spring"},"evidence":{"file":"V12.sql"}}}
                {"node":{"id":"job:calc:Posting","kind":"job","attrs":{"entrypoint":"startup"},"evidence":{"file":"P.java"}}}
                {"node":{"id":"endpoint:calc:POST /ratio","kind":"endpoint","attrs":{"entrypoint":"http"},"evidence":{"file":"R.java"}}}
                {"edge":{"from":"job:orch:Tuesday","kind":"runs","to":"job:calc:Posting","env":"ppe","provenance":"extracted","evidence":{"file":"V11.sql"}}}
                {"edge":{"from":"job:orch:Tuesday","kind":"runs","to":"job:calc:Posting","env":"prod","provenance":"extracted","evidence":{"file":"V12.sql"}}}
                {"node":{"id":"trigger:calc:weekly-a","kind":"trigger","attrs":{"cron":"0 45 1 ? * 2","job":"not known: its JobDetail's job class: field jobClass not set (JobType)"},"evidence":{"file":"T.java"}}}
                {"edge":{"from":"endpoint:calc:POST /ratio","kind":"runs","to":"job:calc:OnDemand","provenance":"extracted","evidence":{"file":"S.java"}}}
                """);
        KnowledgeBase kb = KnowledgeBase.load(List.of(dir));
        CodeMode.Result r = CodeMode.run(kb, """
                return ["Cron", "Unknown", "Chained", "OnDemand", "Ratio", "Posting"].map(j => ({ j, schedule: schedule("job:calc:" + j), wed: runs("job:calc:" + j, "2026-11-25") }));
                """);
        assertThat(r.error()).isNull();
        assertThat(r.json()).contains("cron 0 0 2 * * MON", "not known: no schedule in the facts", "(run by job:orch:Pipe)", "01:00",
                "no schedule of its own: started by endpoint:calc:POST /ratio",   // #341
                "cron 0 0 10 ? * * * (run by job:calc:Enrich)",   // #345: its runner's own cron, though an unscheduled job also starts it
                "cron 0 30 4 * * 2 [ppe] (run by job:orch:Tuesday)", "cron 0 30 3 * * 2 [prod] (run by job:orch:Tuesday)",   // #346
                "calc has triggers whose job logast could not resolve, one may be its: weekly-a (cron 0 45 1 ? * 2, not known: its JobDetail's job class: field jobClass not set (JobType))");   // #340
        CodeMode.Result endpoint = CodeMode.run(kb, "return schedule('endpoint:calc:POST /ratio')");
        assertThat(endpoint.json()).contains("not a job: an endpoint, it runs on each request");
        assertThat(endpoint.notes()).as("not a gap in the facts").isEmpty();
        assertThat(CodeMode.run(kb, "return runs('endpoint:calc:POST /ratio', '2026-11-25')").notes()).isEmpty();
        assertThat(CodeMode.api(kb, null)).contains("declare function schedule(", "An empty runs() is not");
    }
}

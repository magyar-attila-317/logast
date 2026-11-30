package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #352: a mapping file to start from: a valid mapping, explained, and filled from the facts it starts from. */
class MappingStubTest {
    @TempDir
    Path tmp;

    @Test
    void theStubIsAValidMapping() throws IOException {
        Path f = tmp.resolve("pipelines.yaml");
        Files.writeString(f, MappingStub.template("pipelines"));
        assertThat(FactMapping.load(f)).isNotNull();
        assertThat(Files.readString(f)).contains("match:", "lookup:", "each:", "nodes:", "--explain", "--test");
    }

    @Test
    void filledFromTheFactsItStartsFrom() throws IOException {
        Path kb = Files.createDirectories(tmp.resolve("kb"));
        Files.writeString(kb.resolve("sched.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"flyway","repo":"scheduler"}}
                {"node":{"id":"row:sched.pipeline:1","kind":"row","attrs":{"name":"monday-fulfilment","job_class":"FulfilmentJob","cron":"0 0 6 ? * MON","steps":[{"jobName":"a"}]},"evidence":{"file":"V1__seed.sql"}}}
                {"node":{"id":"row:sched.pipeline:2","kind":"row","attrs":{"name":"tuesday-posting","job_class":"PostingJob","cron":"0 0 7 ? * TUE"},"evidence":{"file":"V1__seed.sql"}}}
                {"node":{"id":"row:sched.other:1","kind":"row","attrs":{"x":"y"},"evidence":{"file":"V1__seed.sql"}}}
                """);
        Files.writeString(kb.resolve("orders.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"orders"}}
                {"node":{"id":"job:orders:com.example.FulfilmentJob","kind":"job","attrs":{},"evidence":{"file":"FulfilmentJob.java"}}}
                """);
        KnowledgeBase k = KnowledgeBase.load(KnowledgeBase.factFiles(List.of(kb)));
        String stub = MappingStub.from("pipelines", k, "row:sched.pipeline:1");
        assertThat(stub).contains("match: {kind: row, idPrefix: \"row:sched.pipeline:\"}", "#   job_class: FulfilmentJob",
                "#   steps: a list of 1", "{as: job_class, kind: job, idSuffix: \".{job_class}\", ignoreCase: true}   # e.g. job:orders:com.example.FulfilmentJob");
        assertThat(MappingStub.from("x", k, "nothing")).isNull();
        assertThat(MappingStub.from("x", k, "row")).as("an id prefix that only repeats the kind is left out").contains("match: {kind: row}\n");

        Path f = tmp.resolve("pipelines.yaml");
        Files.writeString(f, stub);
        List<dev.logast.facts.Node> written = new ArrayList<>();
        FactMapping.load(f).apply(k, new dev.logast.facts.FactSink() {
            @Override
            public void node(dev.logast.facts.Node n) {
                written.add(n);
            }

            @Override
            public void edge(dev.logast.facts.Edge e) {
            }
        });
        assertThat(written).as("it runs as written").hasSize(2);
    }
}

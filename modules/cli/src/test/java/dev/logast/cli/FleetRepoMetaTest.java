package dev.logast.cli;

import dev.logast.fleet.FleetRepos;
import dev.logast.fleet.RepoMeta;
import dev.logast.kb.KnowledgeBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #356: every repos.yaml member gets a repo node, and the knowledge base's summary says what each repo is. */
class FleetRepoMetaTest {
    @TempDir
    Path tmp;

    @Test
    void theSummarySaysWhatEachRepoIs() throws IOException {
        Files.writeString(tmp.resolve(FleetRepos.FILE), """
                repos:
                  - url: https://github.com/org/orders.git
                    title: Order Service
                    description: Takes the shop's orders
                  - https://github.com/org/billing.git
                  - https://gitlab.example/org/docs.git
                  - https://github.com/org/gone.git
                """);
        Path orders = Files.createDirectories(tmp.resolve(".cache/repos/orders"));
        Path billing = Files.createDirectories(tmp.resolve(".cache/repos/billing"));
        Path docs = Files.createDirectories(tmp.resolve(".cache/repos/docs"));
        Files.writeString(docs.resolve("README.md"), "# Docs\n\nThe shop's handbook.\n");
        Fleet f = new Fleet();
        f.kbExport.githubFetch = u -> u.getPath().endsWith("/billing")
                ? "{\"description\": \"Bills customers\", \"topics\": [], \"archived\": true}" : null;
        Path kb = tmp.resolve("kb");
        f.kbExport.repoMeta(tmp, kb, Map.of("orders", orders, "billing", billing, "docs", docs));

        assertThat(kb.resolve("orders").resolve(RepoMeta.FILE)).isRegularFile();
        assertThat(kb.resolve("gone")).as("not on this machine: no node").doesNotExist();
        String summary = KnowledgeBase.load(List.of(kb)).summary();
        assertThat(summary).contains("what the repos are", "  orders (Order Service): Takes the shop's orders", "  billing: Bills customers [archived]",
                "  docs: The shop's handbook.");
    }
}

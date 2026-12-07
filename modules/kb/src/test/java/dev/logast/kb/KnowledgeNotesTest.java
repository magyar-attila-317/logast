package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #388: names, owners, descriptions and links for services and servers in knowledge.yml; servers put there to name. */
class KnowledgeNotesTest {
    @TempDir
    Path tmp;

    private KnowledgeBase kb(String knowledge) throws IOException {
        Files.writeString(tmp.resolve("facts.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"billing"}}
                {"node":{"id":"service:billing","kind":"service","attrs":{"serverConfig":{"spring.datasource.url":{"base":"jdbc:postgresql://pg-main.example.net:5432/billing"},"spring.kafka.bootstrap-servers":{"base":"k1.example.net:9092,k2.example.net:9092"}}},"evidence":{"file":"build.gradle"}}}
                """);
        Files.writeString(tmp.resolve("knowledge.yml"), knowledge);
        return KnowledgeBase.load(List.of(tmp));
    }

    @Test
    void aServiceEntryCarriesItsAliasesAndANote() throws IOException {
        KnowledgeBase k = kb("""
                services:
                  orders: [order-service]
                  billing:
                    aliases: [billing-svc]
                    name: Billing
                    owner: team-payments
                    description: Bills orders at month end.
                    links:
                      design: https://wiki.example.com/billing
                servers:
                  k2.example.net:
                    name: Shared Kafka
                    external: true
                  pg-main.example.net:5432: {name: Main Postgres}
                  unnamed.example.net:
                """);
        assertThat(k.knowledge().problems()).isEmpty();
        Knowledge.Note billing = k.knowledge().serviceNote("billing");
        assertThat(billing.name()).isEqualTo("Billing");
        assertThat(billing.links()).containsEntry("design", "https://wiki.example.com/billing");
        assertThat(k.knowledge().serviceNote("billing-svc")).as("by another name of the entry").isEqualTo(billing);
        assertThat(k.knowledge().serviceGroups().get("billing")).as("the note's fields are no other names")
                .containsExactly("billing", "billing-svc");
        assertThat(k.knowledge().serviceGroups().get("orders")).containsExactly("orders", "order-service");
        assertThat(k.knowledge().serviceNote("orders")).isNull();

        assertThat(k.knowledge().serverNote("k1.example.net:9092,k2.example.net:9092").name()).as("any broker's host").isEqualTo("Shared Kafka");
        assertThat(k.knowledge().serverNote("k1.example.net:9092,k2.example.net:9092").external()).isTrue();
        assertThat(k.knowledge().serverNote("pg-main.example.net:5432").name()).as("by host:port").isEqualTo("Main Postgres");
        assertThat(k.knowledge().serverNote("pg-main.example.net:6432")).as("another port of the host").isNull();
        assertThat(k.knowledge().serverNote("unnamed.example.net:22")).as("an entry not filled in").isNull();

        assertThat(k.describe("service:billing", 10)).contains("  name: Billing\n", "  owner: team-payments\n",
                "  link design: https://wiki.example.com/billing\n");
    }

    @Test
    void theServersTheFactsKnowArePutInToName() throws IOException {
        String people = """
                # what we know
                services:
                  billing: [billing-svc]

                servers:   # ours
                  other.example.net:
                    name: Other

                # decisions below
                decisions: []
                """;
        KnowledgeBase k = kb(people);
        Path file = tmp.resolve("knowledge.yml");
        List<String> added = KnowledgeSeed.servers(file, k.servers(), k.knowledge());
        assertThat(added).containsExactlyInAnyOrder("pg-main.example.net", "k1.example.net");
        String text = Files.readString(file);
        assertThat(text).as("what people wrote stays, the entries go at the end of servers:").startsWith("""
                # what we know
                services:
                  billing: [billing-svc]

                servers:   # ours
                  other.example.net:
                    name: Other
                  """);
        assertThat(text).contains("  pg-main.example.net:             # postgres pg-main.example.net:5432, used by billing\n    # name:\n",
                        "  k1.example.net:                  # kafka 2 broker(s) from k1.example.net:9092, used by billing\n")
                .endsWith("""

                        # decisions below
                        decisions: []
                        """);
        KnowledgeBase again = KnowledgeBase.load(List.of(tmp));
        assertThat(again.knowledge().problems()).isEmpty();
        assertThat(KnowledgeSeed.servers(file, again.servers(), again.knowledge())).as("named once: an empty entry counts").isEmpty();
        assertThat(Files.readString(file)).isEqualTo(text);
    }

    @Test
    void aFileWithoutServersGetsTheBlockAtItsEnd() {
        assertThat(KnowledgeSeed.insert("about: x\n", "  a.example.net:   # postgres\n")).isEqualTo("""
                about: x

                servers:                          # #388: added by logast fleet; name them, the report and the MCP show it
                  a.example.net:   # postgres
                """);
        assertThat(KnowledgeSeed.insert("servers: {}\nabout: x\n", "  a.example.net:\n")).isEqualTo("servers:\n  a.example.net:\nabout: x\n");
    }
}

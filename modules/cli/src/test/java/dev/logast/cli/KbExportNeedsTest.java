package dev.logast.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #205: a member whose migrations need another member's table is exported again once that table is known (or changes). */
class KbExportNeedsTest {
    @TempDir
    Path tmp;

    @Test
    void aMemberIsExportedAgainWhenWhatItNeedsResolvesDifferently() throws IOException {
        Path kb = tmp.resolve("kb");
        Path accounting = Files.createDirectories(kb.resolve("accounting"));
        Files.writeString(accounting.resolve("facts.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java+flyway","repo":"accounting"}}
                {"edge":{"from":"service:accounting","kind":"reads","to":"table:catalog.items","attrs":{"via":"migration V2__shared.sql","leftOut":true,"madeElsewhere":true,"objectKind":"relation","asked":"catalog.items","searchSchema":"public","lost":["ledger_line"]},"provenance":"extracted","evidence":{"file":"V2__shared.sql"}}}
                {"edge":{"from":"service:accounting","kind":"reads","to":"table:public.orders_seq","attrs":{"via":"migration V4__seq.sql","standIn":true,"madeElsewhere":true,"objectKind":"sequence","asked":"orders_seq","searchSchema":"public"},"provenance":"extracted","evidence":{"file":"V4__seq.sql"}}}
                """);
        List<KbExport.Need> needs = KbExport.needs(accounting);
        assertThat(needs).extracting(KbExport.Need::asked).containsExactly("catalog.items");   // a sequence needs no columns
        KbExport.stamp(accounting, "abc", "opts", KbExport.resolved(needs, KbExport.tablesMade(kb)));
        assertThat(KbExport.needsChanged(accounting, KbExport.tablesMade(kb))).isFalse();

        Path catalog = Files.createDirectories(kb.resolve("catalog"));   // another member makes it now
        Files.writeString(catalog.resolve("facts.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java+flyway","repo":"catalog"}}
                {"node":{"id":"table:catalog.items","kind":"table","attrs":{"columns":["id bigint","name text"]},"evidence":{"file":"V1__items.sql"}}}
                """);
        Map<String, List<String>> tables = KbExport.tablesMade(kb);
        assertThat(tables).containsEntry("catalog.items", List.of("id bigint", "name text"));
        assertThat(KbExport.needsChanged(accounting, tables)).isTrue();

        KbExport.stamp(accounting, "abc", "opts", KbExport.resolved(needs, tables));   // exported against it
        assertThat(KbExport.needsChanged(accounting, tables)).isFalse();
        Files.writeString(catalog.resolve("facts.jsonl"), Files.readString(catalog.resolve("facts.jsonl")).replace("\"name text\"", "\"title text\""));
        assertThat(KbExport.needsChanged(accounting, KbExport.tablesMade(kb))).isTrue();   // its columns changed
    }

    /** #367: facts another logast wrote are not up to date, though the commit and options are the same. */
    @Test
    void anotherLogastsExportIsDoneAgain() throws IOException {
        Path out = tmp.resolve("kb/orders");
        KbExport.stamp(out, "abc", "opts");
        assertThat(KbExport.upToDate(out, "abc", "opts")).isTrue();
        assertThat(KbExport.upToDate(out, "abd", "opts")).isFalse();
        Path stamp = Files.list(out).filter(Files::isRegularFile).findFirst().orElseThrow();
        Files.writeString(stamp, Files.readString(stamp).replace(dev.logast.Build.id(), "0.7.8 (v0.7.8)"));
        assertThat(KbExport.upToDate(out, "abc", "opts")).as("written by 0.7.8").isFalse();
        Files.writeString(stamp, "{\"commit\":\"abc\",\"options\":\"opts\"}\n");
        assertThat(KbExport.upToDate(out, "abc", "opts")).as("a stamp from before the version was kept").isFalse();
    }

    /** #227: the fleet line says whose tables a member's migrations ran against. */
    @Test
    void theTablesRanAgainstNameTheirRepo() throws IOException {
        Path kb = tmp.resolve("kb");
        Path cache = Files.createDirectories(kb.resolve("cache-svc"));
        Files.writeString(cache.resolve("repo.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"typeorm+flyway","repo":"cache-svc"}}
                {"node":{"id":"table:cache.products","kind":"table","attrs":{"columns":["unique_key text","gtin text"]},"evidence":{"file":"V1.ts"}}}
                """);
        var tables = KbExport.tablesMade(kb);
        var owners = KbExport.tableOwners(kb);
        assertThat(owners).containsEntry("cache.products", "cache-svc");
        List<KbExport.Need> needs = List.of(new KbExport.Need("cache.products", "public", "migration V3__x.sql", false, List.of()),
                new KbExport.Need("cache.missing", "public", "migration V4__y.sql", true, List.of()));
        assertThat(KbExport.ranAgainst(needs, tables, owners)).containsExactly("cache.products (cache-svc)");
    }
}

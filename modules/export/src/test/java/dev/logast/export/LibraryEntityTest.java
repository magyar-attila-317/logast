package dev.logast.export;

import dev.logast.Fixtures;
import dev.logast.Logast;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A Spring Data repository whose entity class comes from a library (its source in another repository of the fleet):
 * the table is not known here, so the use names the entity class, for the knowledge base to map to its table.
 */
class LibraryEntityTest {
    @TempDir
    Path tmp;

    @Test
    void aRepositoryOfALibrarysEntityNamesTheEntityClass() throws IOException {
        Path root = tmp.resolve("billing-jobs");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/billing"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("InvoiceRepository.java"), """
                package com.example.billing;

                import com.example.shared.entity.InvoiceEntity;
                import org.springframework.data.jpa.repository.JpaRepository;

                public interface InvoiceRepository extends JpaRepository<InvoiceEntity, String> {
                }
                """);
        Files.writeString(src.resolve("InvoiceJob.java"), """
                package com.example.billing;

                import com.example.shared.entity.InvoiceEntity;

                public class InvoiceJob {
                    private final InvoiceRepository invoices;

                    public InvoiceJob(InvoiceRepository invoices) {
                        this.invoices = invoices;
                    }

                    public void close(InvoiceEntity invoice) {
                        invoices.save(invoice);
                    }
                }
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "billing-jobs", "test", out);
        assertThat(out.toString()).as(out.toString())
                .containsPattern("\"kind\":\"writes\",\"to\":\"entity-class:com.example.shared.entity.InvoiceEntity\"");
    }
}

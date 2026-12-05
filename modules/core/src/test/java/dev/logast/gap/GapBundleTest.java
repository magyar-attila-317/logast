package dev.logast.gap;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #383: a gap bundle is read back from pasted text; a damaged paste is named, not unpacked into a broken slice. */
class GapBundleTest {
    private static GapBundle bundle() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put("src/main/java/qa/QaConfig.java", """
                package qa;

                /** ```not a fence``` */
                class QaConfig {
                    String text = \"\"\"
                            ```
                            \"\"\";
                }
                """);
        files.put("src/main/resources/application.yml", "qa:\n  db:\n    url: jdbc:postgresql://qb:5432/qc\n");
        files.put("deploy/prod.env", "QA_DB_URL=jdbc:postgresql://qd.qe:5432/qc\n");
        files.put("libraries.txt", "org.springframework:spring-jdbc:7.0.1\n");
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("kind", "database");
        fields.put("service", "qa-service");
        return new GapBundle(fields, "# logast gap: database of qa-service\n\nSome prose.", files);
    }

    @Test
    void aBundleReadsBackAsItWasWritten() {
        GapBundle b = bundle();
        GapBundle back = GapBundle.parse(b.render());
        assertThat(back.files()).isEqualTo(b.files());
        assertThat(back.field("kind")).isEqualTo("database");
        assertThat(back.field("service")).isEqualTo("qa-service");
        assertThat(back.prose()).contains("Some prose.");
        assertThat(b.render()).as("a fence longer than the backticks in a file").contains("````java");
    }

    @Test
    void whatAPasteChangesDoesNotCount() {
        String pasted = "Here it is:\r\n\r\n" + bundle().render().replace("\n", "  \r\n") + "\r\nthanks";
        assertThat(GapBundle.parse(pasted).files()).isEqualTo(bundle().files());
    }

    @Test
    void aDamagedPasteIsNamed() {
        String text = bundle().render();
        assertThatThrownBy(() -> GapBundle.parse(text.substring(0, text.indexOf("jdbc:postgresql://qb"))))
                .isInstanceOf(GapBundle.Damaged.class).hasMessageContaining("cut off");
        assertThatThrownBy(() -> GapBundle.parse(text.replace("qb:5432", "qb:5433")))
                .isInstanceOf(GapBundle.Damaged.class).hasMessageContaining("checksum");
        assertThatThrownBy(() -> GapBundle.parse(text.substring(0, text.indexOf("**file** `deploy/prod.env`"))))
                .isInstanceOf(GapBundle.Damaged.class).hasMessageContaining("part of it is missing");
        assertThatThrownBy(() -> GapBundle.parse("just some text")).isInstanceOf(GapBundle.Damaged.class)
                .hasMessageContaining("no logast gap bundle");
    }
}

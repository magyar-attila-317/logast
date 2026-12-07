package dev.logast.cli;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code logast gap … --issue}: the new-issue link fills the "Discovery gap" form with the bundle, while it fits a link. */
class GapIssueTest {
    @Test
    void aBundleThatFitsGoesIntoTheFormsBundleField() {
        String bundle = "# logast gap: database of qb-service\n\n```java\nclass Qa {}\n```\n";
        GapIssue.Link link = GapIssue.link("gap: database of qb-service", bundle);
        assertThat(link.withBundle()).isTrue();
        assertThat(link.url()).startsWith("https://github.com/magyar-attila-317/logast/issues/new?template=gap.yml&title=gap%3A%20database");
        String field = link.url().substring(link.url().indexOf("&bundle=") + "&bundle=".length());
        assertThat(URLDecoder.decode(field, StandardCharsets.UTF_8)).isEqualTo(bundle);
    }

    @Test
    void aBundleTooLongForALinkStaysOutOfIt() {
        GapIssue.Link link = GapIssue.link("gap: kafka of qb-service", "x".repeat(GapIssue.MAX_URL));
        assertThat(link.withBundle()).isFalse();
        assertThat(link.url()).doesNotContain("&bundle=").contains("template=gap.yml").hasSizeLessThan(GapIssue.MAX_URL);
    }

    /** The form the link names exists, with the field it fills. */
    @Test
    void theIssueFormHasTheBundleField() throws IOException {
        Path form = Path.of("../../.github/ISSUE_TEMPLATE/gap.yml");
        assertThat(Files.readString(form)).contains("id: bundle", "labels: [gap]");
    }
}

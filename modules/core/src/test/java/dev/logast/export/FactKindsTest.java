package dev.logast.export;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Every kind an extractor writes as a literal is one the facts format accepts (lower case, digits, dashes): a camelCase
 * edge kind ({@code leftOut}) was dropped with a warning by every reader of the knowledge base.
 */
class FactKindsTest {
    private static final Pattern EDGE = Pattern.compile("Edge\\.extracted\\(\\s*[^;]*?,\\s*\"([^\"]+)\"\\s*,", Pattern.DOTALL);
    private static final Pattern NODE = Pattern.compile("Node\\.of\\(\\s*\"([^\"]+)\"");
    private static final Pattern KIND = Pattern.compile("[a-z][a-z0-9-]*");

    @Test
    void literalKindsAreValid() throws IOException {
        Path modules = Path.of("").toAbsolutePath().getParent();   // the test runs in modules/core
        List<String> bad = new ArrayList<>();
        try (Stream<Path> files = Files.walk(modules)) {
            for (Path f : files.filter(p -> p.toString().endsWith(".java") && p.toString().contains("/src/main/")).toList()) {
                String text = Files.readString(f);
                for (Pattern p : List.of(EDGE, NODE)) {
                    Matcher m = p.matcher(text);
                    while (m.find()) {
                        if (!KIND.matcher(m.group(1)).matches()) {
                            bad.add(modules.relativize(f) + ": " + m.group(1));
                        }
                    }
                }
            }
        }
        assertThat(bad).isEmpty();
    }
}

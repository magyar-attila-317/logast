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

/** A repo without an application entry point (shared code, a test suite) is marked a library: no deployment runs it. */
class LibraryRepoTest {
    @TempDir
    Path tmp;

    @Test
    void aRepoWithoutAnEntryPointIsALibraryAndOneWithAMainIsNot() throws IOException {
        assertThat(service("shared", "public class Jobs {\n}\n")).contains("\"library\":true");
        assertThat(service("worker", "public class Jobs {\n    public static void main(String[] args) {\n    }\n}\n"))
                .doesNotContain("\"library\"");
    }

    private String service(String name, String body) throws IOException {
        Path root = tmp.resolve(name);
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/" + name));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("Jobs.java"), "package com.example." + name + ";\n\n" + body);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), name, "test", out);
        return out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
    }
}

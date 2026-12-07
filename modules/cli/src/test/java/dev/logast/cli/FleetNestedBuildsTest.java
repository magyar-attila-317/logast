package dev.logast.cli;

import dev.logast.fleet.NamedFleet;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #385: a repo whose Gradle builds sit in subfolders (apps/billing, apps/ledger, a JS frontend next to them, no build at
 * the root) is scanned build by build, each with the classpath its own Gradle gives; a repo with a build at its root is
 * one service, as before.
 */
@DisabledOnOs(OS.WINDOWS)   // the stand-in gradlew is a shell script
class FleetNestedBuildsTest {
    @TempDir
    Path tmp;

    @Test
    void eachBuildInASubfolderIsScannedWithItsOwnClasspath() throws IOException {
        List<String> jars = Arrays.stream(System.getProperty("java.class.path").split(java.io.File.pathSeparator))
                .filter(j -> j.endsWith(".jar")).distinct().limit(2).toList();
        Path repo = tmp.resolve("mono");
        build(repo.resolve("apps/billing"), "billing", jars.get(0));
        build(repo.resolve("apps/ledger"), "ledger", jars.get(1));
        Files.createDirectories(repo.resolve("web/src"));
        Files.writeString(repo.resolve("web/package.json"), "{\"name\":\"web\"}\n");
        Files.writeString(repo.resolve("web/src/index.js"), "console.log('hi');\n");
        Path fleet = Files.createDirectories(tmp.resolve("fleet"));
        NamedFleet.write(fleet, new NamedFleet.Snapshot("mono", repo.toString(), "2026-01-01T00:00:00Z", null, null,
                null, null, null, null, null));   // the earlier scan of the whole repo as one service

        String err = stderr(() -> FleetScans.scanAndWrite(fleet, "mono", repo, null, false));

        assertThat(err).doesNotContain("has no Gradle build");
        assertThat(NamedFleet.snapshots(fleet)).as("one service per build; the whole-repo snapshot is gone")
                .containsOnlyKeys("mono/apps/billing", "mono/apps/ledger");
        assertThat(Files.readString(NamedFleet.outputDir(fleet, "mono/apps/billing").resolve("classpath.txt"))).isEqualTo(jars.get(0) + "\n");
        assertThat(Files.readString(NamedFleet.outputDir(fleet, "mono/apps/ledger").resolve("classpath.txt"))).isEqualTo(jars.get(1) + "\n");
        assertThat(FleetScans.scanned()).as("the export reuses each build's analysis")
                .containsOnlyKeys(repo.resolve("apps/billing").toAbsolutePath().normalize(), repo.resolve("apps/ledger").toAbsolutePath().normalize());
        assertThat(NamedFleet.rows(java.util.Map.of("mono", repo), NamedFleet.snapshots(fleet)))
                .as("the overview lists the builds, not the repo").containsExactly("mono/apps/billing", "mono/apps/ledger");
        java.util.Map<String, Path> members = java.util.Map.of("mono", repo);
        FleetOverview.Overview ov = FleetOverview.overview("f", fleet, members, tmp.resolve("report"), false);
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        PrintStream before = System.out;
        System.setOut(new PrintStream(text, true, StandardCharsets.UTF_8));
        try {
            FleetOverview.printOverview("f", fleet, members, members, ov, false, false);
        } finally {
            System.setOut(before);
        }
        assertThat(text.toString(StandardCharsets.UTF_8)).as("a build of a member is still a member")
                .contains("mono/apps/billing", "mono/apps/ledger").doesNotContain("not a member any more");
        FleetScans.scanned().clear();
    }

    @Test
    void aRepoWithItsBuildAtTheRootIsOneServiceAsBefore() throws IOException {
        Path repo = tmp.resolve("single");
        source(repo, "single");
        Files.writeString(repo.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path fleet = Files.createDirectories(tmp.resolve("fleet"));

        String err = stderr(() -> FleetScans.scanAndWrite(fleet, "single", repo, null, true));

        assertThat(err).doesNotContain("has no Gradle build");
        assertThat(NamedFleet.snapshots(fleet)).containsOnlyKeys("single");
        FleetScans.scanned().clear();
    }

    /** A Gradle build with its own settings and a stand-in gradlew that writes the classpath it is given. */
    private static void build(Path dir, String name, String jar) throws IOException {
        source(dir, name);
        Files.writeString(dir.resolve("settings.gradle"), "rootProject.name = '" + name + "'\n");
        Files.writeString(dir.resolve("build.gradle"), "plugins { id 'java' }\n");
        Path gradlew = dir.resolve("gradlew");
        Files.writeString(gradlew, """
                #!/bin/sh
                for a in "$@"; do
                  case "$a" in -Plogast.outputDir=*) out="${a#-Plogast.outputDir=}";; esac
                done
                mkdir -p "$out" && printf '%s\\n' '""" + jar + """
                ' > "$out/classpath.txt"
                """);
        gradlew.toFile().setExecutable(true);
    }

    private static void source(Path dir, String name) throws IOException {
        Path src = Files.createDirectories(dir.resolve("src/main/java/com/example/" + name));
        Files.writeString(src.resolve("App.java"), "package com.example." + name + ";\n\npublic class App {\n"
                + "    public static void main(String[] args) {\n    }\n}\n");
    }

    private interface Body {
        void run() throws IOException;
    }

    private static String stderr(Body body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream before = System.err;
        System.setErr(new PrintStream(bytes, true, StandardCharsets.UTF_8));
        try {
            body.run();
        } finally {
            System.setErr(before);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }
}

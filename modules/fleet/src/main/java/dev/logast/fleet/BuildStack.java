package dev.logast.fleet;

import dev.logast.JavaTarget;
import dev.logast.rules.BootVersions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a service builds with, as its build files state it, for the fleet report's service panel: the Java version
 * (toolchain, release or compatibility), Spring Boot (the plugin's version in the build, settings or version catalog),
 * Gradle (the wrapper's distribution) and Kotlin (the plugin's version). Empty when the root is not on this machine.
 */
public final class BuildStack {
    private static final Pattern WRAPPER = Pattern.compile("(?m)^distributionUrl\\s*=.*gradle-([0-9][^-/]*?)-(?:bin|all)\\.zip");
    private static final Pattern KOTLIN = Pattern.compile(
            "(?:kotlin\\(\\s*\"jvm\"\\s*\\)|id\\s*\\(?\\s*[\"']org\\.jetbrains\\.kotlin\\.jvm[\"']\\s*\\)?)\\s*version\\s*[\"']([^\"']+)[\"']");
    private static final Pattern MAVEN_BOOT = Pattern.compile(
            "<parent>\\s*<groupId>org\\.springframework\\.boot</groupId>\\s*<artifactId>spring-boot-starter-parent</artifactId>\\s*<version>([^<]+)</version>");
    private static final Pattern MAVEN_JAVA = Pattern.compile("<(?:java\\.version|maven\\.compiler\\.release|maven\\.compiler\\.source)>(\\d+)<");

    private BuildStack() {
    }

    /** Name → version, in the order Java, Spring Boot, Gradle, Maven, Kotlin; only those the build files name. */
    public static Map<String, String> of(Path root) {
        Map<String, String> out = new LinkedHashMap<>();
        if (root == null || !Files.isDirectory(root)) {
            return out;
        }
        String build = read(root.resolve("build.gradle.kts")) + "\n" + read(root.resolve("build.gradle"));
        String settings = read(root.resolve("settings.gradle.kts")) + "\n" + read(root.resolve("settings.gradle"));
        String pom = read(root.resolve("pom.xml"));
        OptionalInt java = JavaTarget.of(root);
        Matcher mj = MAVEN_JAVA.matcher(pom);
        if (java.isPresent()) {
            out.put("Java", String.valueOf(java.getAsInt()));
        } else if (mj.find()) {
            out.put("Java", mj.group(1));
        }
        String boot = BootVersions.bootVersionFromBuild(build);
        if (boot == null) {
            boot = BootVersions.bootVersionFromBuild(settings);
        }
        if (boot == null) {
            boot = BootVersions.bootVersionFromCatalog(read(root.resolve("gradle/libs.versions.toml")));
        }
        Matcher mb = MAVEN_BOOT.matcher(pom);
        if (boot == null && mb.find()) {
            boot = mb.group(1).strip();
        }
        if (boot != null) {
            out.put("Spring Boot", boot);
        }
        Matcher w = WRAPPER.matcher(read(root.resolve("gradle/wrapper/gradle-wrapper.properties")));
        if (w.find()) {
            out.put("Gradle", w.group(1));
        } else if (!pom.isBlank()) {
            out.put("Maven", "");
        }
        Matcher k = KOTLIN.matcher(build + "\n" + settings);
        if (k.find()) {
            out.put("Kotlin", k.group(1));
        }
        out.values().removeIf(v -> v == null);
        return out;
    }

    private static String read(Path p) {
        try {
            return Files.isRegularFile(p) ? Files.readString(p) : "";
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }
}

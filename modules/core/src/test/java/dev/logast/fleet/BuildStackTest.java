package dev.logast.fleet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** The service panel's build line: Java, Spring Boot, Gradle and Kotlin versions as the build files state them. */
class BuildStackTest {
    @TempDir
    Path tmp;

    @Test
    void theBuildFilesNameJavaBootGradleAndKotlin() throws IOException {
        Files.writeString(tmp.resolve("build.gradle.kts"), """
                plugins {
                    kotlin("jvm") version "2.1.0"
                    id("org.springframework.boot") version "3.4.2"
                }
                java { toolchain { languageVersion = JavaLanguageVersion.of(21) } }
                """);
        Files.createDirectories(tmp.resolve("gradle/wrapper"));
        Files.writeString(tmp.resolve("gradle/wrapper/gradle-wrapper.properties"),
                "distributionUrl=https\\://services.gradle.org/distributions/gradle-8.12.1-bin.zip\n");
        assertThat(BuildStack.of(tmp)).containsExactly(java.util.Map.entry("Java", "21"), java.util.Map.entry("Spring Boot", "3.4.2"),
                java.util.Map.entry("Gradle", "8.12.1"), java.util.Map.entry("Kotlin", "2.1.0"));
    }

    @Test
    void aMavenBuildNamesItsParentAndJavaVersion() throws IOException {
        Files.writeString(tmp.resolve("pom.xml"), """
                <project>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>3.5.0</version>
                  </parent>
                  <properties><java.version>17</java.version></properties>
                </project>
                """);
        assertThat(BuildStack.of(tmp)).containsExactly(java.util.Map.entry("Java", "17"), java.util.Map.entry("Spring Boot", "3.5.0"),
                java.util.Map.entry("Maven", ""));
        assertThat(BuildStack.of(tmp.resolve("absent"))).isEmpty();
    }
}

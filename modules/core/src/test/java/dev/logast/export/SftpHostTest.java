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
 * The SFTP server a service connects to: the host Spring Integration's {@code DefaultSftpSessionFactory} gets, followed to
 * its configuration key, is the service's {@code sftpHosts}, a template the deployment fills per environment.
 */
class SftpHostTest {
    @TempDir
    Path tmp;

    @Test
    void theHostASftpSessionFactoryGetsIsTheServicesSftpServer() throws IOException {
        Path root = tmp.resolve("imports");
        Path src = Files.createDirectories(root.resolve("src/main/java/com/example/imports"));
        Files.writeString(root.resolve("build.gradle.kts"), "plugins { java }\n");
        Files.writeString(src.resolve("SftpConfig.java"), """
                package com.example.imports;

                import org.springframework.beans.factory.annotation.Value;
                import org.springframework.context.annotation.Bean;
                import org.springframework.context.annotation.Configuration;
                import org.springframework.integration.file.remote.session.CachingSessionFactory;
                import org.springframework.integration.file.remote.session.SessionFactory;
                import org.springframework.integration.sftp.session.DefaultSftpSessionFactory;

                @Configuration
                public class SftpConfig {
                    @Value("${imports.sftp.host}")
                    private String host;

                    @Value("${imports.sftp.port}")
                    private int port;

                    @Bean
                    public SessionFactory<?> sftpSessionFactory() {
                        DefaultSftpSessionFactory factory = new DefaultSftpSessionFactory(true);
                        factory.setHost(host);
                        factory.setPort(port);
                        return new CachingSessionFactory<>(factory);
                    }
                }
                """);
        Path res = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(res.resolve("application.yml"), """
                imports:
                  sftp:
                    host: sftp.dev.example.net
                    port: 22
                """);
        StringWriter out = new StringWriter();
        Export.java(root, Fixtures.classpath(), Logast.policy(root, null), "imports", "test", out);
        String service = out.toString().lines().filter(l -> l.contains("\"kind\":\"service\"")).findFirst().orElseThrow();
        assertThat(service).as(out.toString()).contains("\"sftpHosts\":[\"${imports.sftp.host}\"]")
                .contains("\"imports.sftp.host\":{\"base\":\"sftp.dev.example.net\"}");
    }
}

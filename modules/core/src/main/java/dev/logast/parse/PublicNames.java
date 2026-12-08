package dev.logast.parse;

import java.util.Collection;
import java.util.List;

/** Which names belong to public libraries (kept as they are in a shape export, framework advice scoped to them). */
public final class PublicNames {
    private PublicNames() {
    }

    /**
     * Groups and packages of public libraries (#59): their names stay in the export. Everything else on the classpath
     * or in an import is treated as the company's own and replaced like the code, so a company library under a group
     * of its own does not leave in clear. More with {@code --public-group}. A prefix ends at a dot: "org.slf4j" covers
     * "org.slf4j.spi" but not "org.slf4jx".
     */
    public static final List<String> PUBLIC_GROUPS = List.of(
            // the JDK
            "java", "javax", "jdk", "sun", "com.sun", "org.w3c", "org.xml", "org.ietf", "org.omg",
            // frameworks, logging, observability
            "jakarta", "org.springframework", "org.springdoc", "org.slf4j", "ch.qos.logback", "org.apache", "commons-io",
            "commons-codec", "commons-logging", "commons-lang", "commons-collections", "commons-beanutils",
            "commons-fileupload", "org.jboss", "org.hibernate", "org.glassfish", "org.eclipse", "io.micrometer",
            "io.opentelemetry", "io.prometheus", "io.zipkin", "net.logstash", "co.elastic", "org.reactivestreams", "reactor",
            "io.projectreactor", "io.netty", "io.undertow", "io.grpc", "io.vertx", "io.quarkus", "io.smallrye", "io.dropwizard",
            "com.codahale", "lombok", "org.projectlombok", "org.mapstruct", "org.immutables", "org.aspectj", "kotlin",
            "kotlinx", "org.jetbrains", "org.jspecify", "org.checkerframework", "org.osgi", "biz.aQute", "org.ow2",
            "net.bytebuddy", "org.objenesis", "org.yaml", "org.json", "net.minidev", "com.jayway", "tools.jackson",
            "com.fasterxml", "com.google", "com.github.benmanes", "io.vavr",
            // clients, data, messaging, cloud
            "com.squareup", "okhttp3", "retrofit2", "feign", "io.github.openfeign", "io.github.resilience4j",
            "net.javacrumbs.shedlock", "com.zaxxer", "org.flywaydb", "org.liquibase", "liquibase", "org.postgresql",
            "com.mysql", "org.mariadb", "com.h2database", "org.h2", "com.mongodb", "org.mongodb", "org.bson", "io.lettuce",
            "redis.clients", "org.redisson", "org.elasticsearch", "org.opensearch", "org.jooq", "org.mybatis", "io.r2dbc",
            "com.querydsl", "io.confluent", "org.quartz", "org.quartz-scheduler", "software.amazon", "com.amazonaws",
            "com.azure", "com.microsoft", "io.fabric8", "io.kubernetes", "io.swagger", "org.openapitools", "com.nimbusds",
            "io.jsonwebtoken", "com.auth0", "org.keycloak", "org.bouncycastle", "org.thymeleaf", "org.freemarker",
            "org.attoparser", "org.unbescape", "org.latencyutils", "org.hdrhistogram",
            // tests
            "org.junit", "org.opentest4j", "org.apiguardian", "org.mockito", "org.assertj", "org.hamcrest",
            "org.testcontainers", "org.awaitility", "org.wiremock", "com.github.tomakehurst", "org.skyscreamer",
            "org.xmlunit",
            "dev.logast");

    /** A group, package or class name under one of the public groups (or one the person named public). */
    public static boolean publicName(String name, Collection<String> extra) {
        for (String g : PUBLIC_GROUPS) {
            if (name.equals(g) || name.startsWith(g + ".")) {
                return true;
            }
        }
        for (String g : extra) {
            if (name.equals(g) || name.startsWith(g + ".")) {
                return true;
            }
        }
        return false;
    }
}

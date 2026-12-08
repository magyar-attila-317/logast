package dev.logast.rules;

import dev.logast.catalog.RuleCatalog;
import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;
import dev.logast.model.MethodInfo;
import dev.logast.parse.Pos;
import org.openrewrite.java.tree.TypeUtils;

import java.util.*;

final class CacheRules extends ResilienceSupport {
    CacheRules(RuleContext ctx) {
        super(ctx);
    }

    // ---- caches (#90 item 7) ---------------------------------------------------------------------

    /** Cache libraries in Spring Boot's detection order (Spring Boot reference, "Caching", Supported Cache Providers). */
    private static final List<String[]> CACHE_PROVIDERS = List.of(
            new String[]{"jcache", "javax.cache.Caching", "javax.cache"},
            new String[]{"hazelcast", "com.hazelcast.core.HazelcastInstance", "hazelcast"},
            new String[]{"infinispan", "org.infinispan.spring.embedded.provider.SpringEmbeddedCacheManager", "infinispan"},
            new String[]{"couchbase", "com.couchbase.client.java.Cluster", "couchbase"},
            new String[]{"redis", "org.springframework.data.redis.connection.RedisConnectionFactory", "redis"},
            new String[]{"caffeine", "com.github.benmanes.caffeine.cache.Caffeine", "caffeine"},
            new String[]{"cache2k", "org.cache2k.Cache2kBuilder", "cache2k"});

    /**
     * CACHE_UNBOUNDED (#90 item 7). With @EnableCaching and no CacheManager bean, Spring Boot picks the first cache
     * library it finds; with none, "a simple implementation using a ConcurrentHashMap as the cache store is configured.
     * This is the default if no caching library is present", "not really recommended for production usage" (Spring
     * Boot reference, "Caching", docs.spring.io/spring-boot/reference/io/caching.html, 3.5 and 4.x); that cache "does
     * not provide any management, persistence capabilities, or eviction contracts" (Spring Framework reference, "Cache
     * Store Configuration"). Caffeine is bounded only by maximumSize / maximumWeight in its spec or bean. Reported: every
     * distinct key stays in memory. Library detection: logast's classpath, or the library named in the build file.
     */
    void caches() {
        ClassInfo enabling = ctx.methodsOwners().stream()
                .filter(c -> c.decl().getLeadingAnnotations().stream().anyMatch(a -> Annotations.is(a, "org.springframework.cache.annotation.EnableCaching")))
                .min(Comparator.comparing(c -> c.file().relPath())).orElse(null);
        if (enabling == null) {
            return;
        }
        int line = Pos.line(enabling.decl().getName());
        String why = unboundedCache(enabling);
        if (why == null || ctx.ignored(enabling.file(), line, RuleCatalog.CACHE_UNBOUNDED)) {
            return;
        }
        ctx.order(RuleCatalog.CACHE_UNBOUNDED, "cache-unbounded").at(enabling.file().relPath(), line)
                .title("Caches without a size bound (" + why + "): every distinct key stays in memory until the heap runs out")
                .suggestion("Bound the caches: Caffeine (com.github.ben-manes.caffeine:caffeine) with spring.cache.caffeine.spec: "
                        + "maximumSize=..,expireAfterWrite=.., or a CacheManager bean whose caches have a maximum size; "
                        + "Spring Boot's simple ConcurrentHashMap provider never evicts.")
                .basis("@EnableCaching on " + enabling.simpleName() + "; " + why)
                .doneWhen("the caches have a size bound: a cache library other than the ConcurrentHashMap one is used "
                        + "(classpath, build file, spring.cache.type or a CacheManager bean), and a Caffeine spec or bean sets "
                        + "maximumSize or maximumWeight");
    }

    /** Why the service's caches are unbounded, or null when they are bounded (or logast cannot tell). */
    private String unboundedCache(ClassInfo enabling) {
        List<MethodInfo> managers = ctx.methods().stream().filter(m -> m.decl().getBody() != null
                && (beanReturning(m, "CacheManager") || m.decl().getSimpleName().equals("cacheManager")
                && m.owner().type() != null && TypeUtils.isAssignableTo("org.springframework.cache.annotation.CachingConfigurer", m.owner().type())))
                .toList();
        if (!managers.isEmpty()) {
            String text = String.join("\n", managers.stream().map(m -> m.file().slice(Pos.start(m.decl()), Pos.end(m.decl()))).toList());
            if (text.contains("ConcurrentMapCacheManager") || text.contains("ConcurrentMapCacheFactoryBean")
                    || text.contains("ConcurrentMapCache(")) {
                return "the CacheManager bean keeps them in ConcurrentHashMaps (no eviction)";
            }
            if (text.contains("CaffeineCacheManager") && !bounded(text) && !caffeineBounded()) {
                return "the CaffeineCacheManager bean sets no maximumSize";
            }
            return null;
        }
        String type = value("spring.cache.type");
        if (type != null) {
            return switch (type.strip().toLowerCase(Locale.ROOT)) {
                case "simple" -> "spring.cache.type: simple keeps them in ConcurrentHashMaps (no eviction)";
                case "caffeine" -> caffeineBounded() ? null : "the Caffeine spec sets no maximumSize";
                default -> null;
            };
        }
        if (ctx.methods().stream().anyMatch(m -> beanReturning(m, "Cache") && !beanReturning(m, "CacheManager"))) {
            return null;   // Generic: Cache beans of the service's own
        }
        String build = buildText(enabling);
        for (String[] provider : CACHE_PROVIDERS) {
            if (ctx.a.project.probe().hasClass(provider[1]) || build.contains(provider[2])) {
                return provider[0].equals("caffeine") && !caffeineBounded() ? "the Caffeine spec sets no maximumSize" : null;
            }
        }
        return "no cache library is on the classpath, so Spring Boot falls back to its simple provider (a ConcurrentHashMap "
                + "per cache, no eviction)";
    }

    /** A @Bean method whose declared return type is named {@code simpleName} or ends with it (CaffeineCacheManager). */
    private static boolean beanReturning(MethodInfo m, String simpleName) {
        if (m.decl().getReturnTypeExpression() == null || m.decl().getLeadingAnnotations().stream()
                .noneMatch(a -> Annotations.is(a, "org.springframework.context.annotation.Bean"))) {
            return false;
        }
        String written = m.decl().getReturnTypeExpression().printTrimmed().replaceAll("<.*", "");
        return written.equals(simpleName) || written.endsWith(simpleName) && simpleName.equals("CacheManager");
    }

    /** spring.cache.caffeine.spec, or a Caffeine / CaffeineSpec bean, sets a maximum size. */
    private boolean caffeineBounded() {
        String spec = value("spring.cache.caffeine.spec");
        if (spec != null && bounded(spec)) {
            return true;
        }
        return ctx.methods().stream().filter(m -> beanReturning(m, "Caffeine") || beanReturning(m, "CaffeineSpec"))
                .anyMatch(m -> bounded(m.file().slice(Pos.start(m.decl()), Pos.end(m.decl()))));
    }

    /** The Gradle or Maven build of the class's module (with the scripts it applies), or "". */
    private String buildText(ClassInfo c) {
        java.nio.file.Path root = ctx.a.project.root();
        for (java.nio.file.Path dir = c.file().absPath().getParent(); dir != null && dir.startsWith(root); dir = dir.getParent()) {
            for (String n : List.of("build.gradle.kts", "build.gradle", "pom.xml")) {
                java.nio.file.Path f = dir.resolve(n);
                if (java.nio.file.Files.exists(f)) {
                    return n.equals("pom.xml") ? SetupSupport.read(f) : BuildScripts.of(root, f).text();
                }
            }
        }
        return "";
    }
}

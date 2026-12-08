package dev.logast;

import dev.logast.policy.Policy;
import dev.logast.rules.LifecyclePlan;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A scan returns the plans its rules made (lifecycle, MDC decisions) with its findings: a later scan, or one running in
 * parallel in a fleet refresh (#226), does not replace them (they were process-wide fields before).
 */
class ScanPlansTest {
    @Test
    void eachScanKeepsItsOwnLifecyclePlan(@TempDir Path dir) throws Exception {
        Path alpha = service(dir.resolve("alpha"), "AlphaStep");
        Path beta = service(dir.resolve("beta"), "BetaStep");

        Logast.Scan first = Logast.run(alpha, Fixtures.classpath(), Policy.resolve(alpha, null), null);
        Logast.Scan second = Logast.run(beta, Fixtures.classpath(), Policy.resolve(beta, null), null);
        assertThat(bases(first.lifecycle())).containsExactly("x.AlphaStep#handle(java.lang.String)");
        assertThat(bases(second.lifecycle())).containsExactly("x.BetaStep#handle(java.lang.String)");

        // in parallel, as a fleet refresh scans its members
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Callable<Logast.Scan>> jobs = List.of(
                    () -> Logast.run(alpha, Fixtures.classpath(), Policy.resolve(alpha, null), null),
                    () -> Logast.run(beta, Fixtures.classpath(), Policy.resolve(beta, null), null));
            var done = pool.invokeAll(jobs);
            assertThat(bases(done.get(0).get().lifecycle())).containsExactly("x.AlphaStep#handle(java.lang.String)");
            assertThat(bases(done.get(1).get().lifecycle())).containsExactly("x.BetaStep#handle(java.lang.String)");
        } finally {
            pool.shutdown();
        }
    }

    private static List<String> bases(LifecyclePlan plan) {
        return plan.families().stream().map(LifecyclePlan.Family::base).toList();
    }

    /** A service with one implementation family whose members log their lifecycle unevenly. */
    private static Path service(Path root, String step) throws Exception {
        Path src = Files.createDirectories(root.resolve("src/main/java/x"));
        Files.writeString(src.resolve(step + ".java"), """
                package x;

                public interface %s {
                    void handle(String id);
                }
                """.formatted(step));
        Files.writeString(src.resolve(step + "Logged.java"), """
                package x;

                import org.slf4j.Logger;
                import org.slf4j.LoggerFactory;

                public class %1$sLogged implements %1$s {
                    private static final Logger log = LoggerFactory.getLogger(%1$sLogged.class);

                    public void handle(String id) {
                        log.info("Step started [id={}]", id);
                        log.info("Step completed [id={}]", id);
                    }
                }
                """.formatted(step));
        Files.writeString(src.resolve(step + "Silent.java"), """
                package x;

                public class %1$sSilent implements %1$s {
                    public void handle(String id) {
                    }
                }
                """.formatted(step));
        return root;
    }
}

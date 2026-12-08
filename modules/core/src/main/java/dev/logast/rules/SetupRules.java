package dev.logast.rules;

import dev.logast.model.Annotations;
import dev.logast.model.ClassInfo;

import java.nio.file.Path;
import java.util.*;

/**
 * Project-level checks: build dependencies, logback configuration, structured logging properties. Each part is a class of
 * its own ({@link BuildDependencyRules}, {@link VendorRules}, {@link LogbackRules}, {@link StructuredLoggingRules},
 * {@link ServiceIdentityRules}); they run in this order (the findings' order).
 */
public final class SetupRules extends SetupSupport {
    SetupRules(RuleContext ctx) {
        super(ctx);
    }

    void run() {
        Optional<ClassInfo> app = ctx.a.index.classes().stream()
                .filter(c -> c.decl().getLeadingAnnotations().stream()
                        .anyMatch(an -> Annotations.is(an, "org.springframework.boot.autoconfigure.SpringBootApplication")))
                .findFirst();
        Path start = app.map(c -> c.file().absPath().getParent()).orElse(root);
        Path buildFile = findBuildFile(start);
        if (buildFile != null) {
            new BuildDependencyRules(ctx).dependencies(buildFile);
        } else {
            ctx.noBuildFile = true;   // #123: vendor mode copies the support classes once a fix needs them (dependOnStarter)
        }
        Path resources = app.map(c -> resourcesDir(c.file().absPath())).orElse(root.resolve("src/main/resources"));
        new LogbackRules(ctx).logback(resources);
        new StructuredLoggingRules(ctx).structuredLogging(resources);
        if (app.isPresent()) {
            new ServiceIdentityRules(ctx).serviceIdentity();
        }
    }

    /**
     * #257: a GitHub Packages repository's name, after its owner and repository (https://maven.pkg.github.com/acme/
     * platform-libs → githubAcmePlatformLibs): its credentials are the Gradle properties of that name with Username /
     * Password, as Gradle names a repository's credentials.
     */
    public static String githubRepositoryName(String url) {
        StringBuilder sb = new StringBuilder("github");
        for (String part : url.replaceFirst("^https://maven\\.pkg\\.github\\.com/", "").split("[^A-Za-z0-9]+")) {
            if (!part.isEmpty()) {
                sb.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
        }
        return sb.toString();
    }
}

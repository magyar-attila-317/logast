package dev.logast.fleet;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #350: a repo entry's {@code deploy:} and {@code ignore:}; #351: the fleet's {@code defaults:} declare one layout for
 * many repos, by name pattern or tag; a repo's own declaration of a family wins over the default's.
 */
class FleetReposDeploysTest {
    @TempDir
    Path tmp;

    @Test
    void defaultsApplyByNameOrTagAndARepoOwnWins() throws IOException {
        Files.writeString(tmp.resolve(FleetRepos.FILE), """
                fleet: shop
                defaults:
                  - match: {name: "*-service"}
                    deploy:
                      - helm: helm
                        values: [values.yaml, "values-{env}.yaml"]
                        envs: [prod, ppe]
                    ignore: ["docs/**"]
                  - match: {tag: alerts}
                    deploy:
                      - terraform: alerts/terraform
                  - deploy:
                      - helmfile: helmfile.yaml
                repos:
                  - git@example.com:org/orders-service.git
                  - url: git@example.com:org/billing-service.git
                    deploy:
                      - helmfile: deploy/helmfile.yaml
                        envs: [prod]
                    ignore: ["examples/**"]
                  - url: git@example.com:org/monitoring.git
                    tags: [alerts]
                  - git@example.com:org/tools.git
                """);
        Map<String, FleetRepos.Repo> repos = FleetRepos.list(tmp).stream().collect(Collectors.toMap(FleetRepos.Repo::name, Function.identity()));
        assertThat(repos.get("orders-service").deploys().entries()).extracting(e -> e.tool() + " " + e.path() + " " + e.envs() + " " + e.files())
                .containsExactly("helm helm [prod, ppe] [values.yaml, values-{env}.yaml]");
        assertThat(repos.get("orders-service").deploys().ignore()).containsExactly("docs/**");
        assertThat(repos.get("billing-service").deploys().entries()).as("its own helm declaration wins")
                .extracting(e -> e.tool() + " " + e.path()).containsExactly("helmfile deploy/helmfile.yaml");
        assertThat(repos.get("billing-service").deploys().ignore()).containsExactly("examples/**", "docs/**");
        assertThat(repos.get("monitoring").tags()).containsExactly("alerts");
        assertThat(repos.get("monitoring").deploys().entries()).extracting(e -> e.tool() + " " + e.path())
                .containsExactly("terraform alerts/terraform");
        assertThat(repos.get("tools").deploys().isEmpty()).as("a default without match: matches nothing").isTrue();
        assertThat(List.copyOf(repos.keySet())).hasSize(4);
    }
}

package dev.logast.export;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #350: what a repo deploys, declared (repos.yaml's {@code deploy:}) or shown by its workflows, never by a file's name. */
class DeploysTest {
    @TempDir
    Path tmp;

    private static void write(Path f, String text) throws IOException {
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    @Test
    void aRepoEntryDeclaresWhatItDeploys() throws IOException {
        List<String> problems = new ArrayList<>();
        Deploys d = Deploys.parse(new ObjectMapper(new YAMLFactory()).readTree("""
                url: git@example.com:org/k8s.git
                deploy:
                  - helmfile: helmfile.yaml
                    envs: [prod, ppe]
                  - helm: charts/orders
                    values: [values.yaml, "values-{env}.yaml"]
                    env: prod
                  - terragrunt: live/{env}/**
                  - kustomize: overlays/prod
                ignore: ["docs/**", "**/*-example.y*ml"]
                """), problems);
        assertThat(d.entries()).extracting(e -> e.tool() + " " + e.path() + " " + e.envs() + " " + e.files()).containsExactly(
                "helmfile helmfile.yaml [prod, ppe] []",
                "helm charts/orders [prod] [values.yaml, values-{env}.yaml]",
                "terragrunt live/{env}/** [] []");
        assertThat(problems).singleElement().asString().contains("names none of [helmfile, helm, terraform, terragrunt]");
        assertThat(d.declares("helm")).isTrue();
        assertThat(d.ignored("docs/helmfile.yaml")).isTrue();
        assertThat(d.ignored("team/helmfile-example.yml")).isTrue();
        assertThat(d.ignored("helmfile-example.yml")).as("** matches no folder too").isTrue();
        assertThat(d.ignored("helmfile.yaml")).isFalse();
        assertThat(d.key()).contains("deploy=").contains("ignore=");
        assertThat(Deploys.NONE.key()).isEmpty();
    }

    /** #364: a chart in another fleet member: helm: {repo, path}, with the release's name and namespace. */
    @Test
    void aChartInAnotherRepoIsDeclaredByRepoAndPath() throws IOException {
        List<String> problems = new ArrayList<>();
        Deploys d = Deploys.parse(new ObjectMapper(new YAMLFactory()).readTree("""
                deploy:
                  - helm: {repo: shared, path: helm-chart}
                    values: ["helm-values/common.yml", "helm-values/{env}.yml"]
                    envs: [dev, prod]
                    release: "{repo}"
                    namespace: "{repo}-{env}"
                  - helm: {path: helm-chart}
                  - terraform: {repo: shared, path: tf}
                """), problems);
        assertThat(d.entries()).singleElement().satisfies(e -> {
            assertThat(e.repo()).isEqualTo("shared");
            assertThat(e.path()).isEqualTo("helm-chart");
            assertThat(e.release()).isEqualTo("{repo}");
            assertThat(e.namespace()).isEqualTo("{repo}-{env}");
        });
        assertThat(problems).hasSize(2).anyMatch(p -> p.contains("repo: is missing")).anyMatch(p -> p.contains("only helm: takes it"));
        assertThat(d.chartRepos()).containsExactly("shared");
    }

    @Test
    void globs() {
        assertThat(Deploys.glob("splunk/alerts/*/terraform", false).matcher("splunk/alerts/app_a/terraform").matches()).isTrue();
        assertThat(Deploys.glob("splunk/alerts/*/terraform", false).matcher("splunk/alerts/a/b/terraform").matches()).isFalse();
        assertThat(Deploys.glob("live/**", false).matcher("live").matches()).isTrue();
        assertThat(Deploys.glob("live/**", false).matcher("live/prod/app").matches()).isTrue();
        assertThat(Deploys.glob("helmfile-?.yaml", false).matcher("helmfile-a.yaml").matches()).isTrue();
        var m = Deploys.glob("live/{env}/**", true).matcher("live/prod/app");
        assertThat(m.matches()).isTrue();
        assertThat(m.group(1)).isEqualTo("prod");
    }

    /** {@code {env}} in a Terragrunt path: the folder it matches is the environment; each folder once, with every unit under it. */
    @Test
    void terragruntEnvironmentsFromTheDeclaredPath() throws IOException {
        Path root = tmp.resolve("infra");
        for (String env : List.of("prod", "ppe")) {
            for (String app : List.of("orders", "billing")) {
                write(root.resolve("live/" + env + "/" + app + "/terragrunt.hcl"), "terraform {\n  source = \"../../../modules/app\"\n}\n");
            }
        }
        write(root.resolve("modules/app/main.tf"), "resource \"null_resource\" \"x\" {}\n");
        List<String> problems = new ArrayList<>();
        List<Deploys.Target> t = new Deploys(List.of(new Deploys.Entry("terragrunt", "live/{env}/**", List.of(), List.of())), List.of())
                .declared(root, "terraform", problems);
        assertThat(problems).isEmpty();
        assertThat(t).extracting(x -> x.path() + " " + x.env()).containsExactly("live/ppe ppe", "live/prod prod");
    }

    /**
     * A workflow's helmfile step, over its choice input: each environment's helmfile, {@code -e} as given; a path made
     * at run time is said, not guessed; a remote chart is not the repo's.
     */
    @Test
    void whatAWorkflowDeploys() throws IOException {
        Path root = tmp.resolve("k8s");
        write(root.resolve("deploy/helmfile.yaml"), "environments:\n  prod: {}\n  ppe: {}\nreleases: []\n");
        write(root.resolve("docs/helmfile-example.yml"), "releases: []\n");
        write(root.resolve(".github/workflows/deploy.yml"), """
                on:
                  workflow_dispatch:
                    inputs:
                      target:
                        type: choice
                        options: [ppe, prod]
                jobs:
                  deploy:
                    runs-on: ubuntu-latest
                    environment: ${{ inputs.target }}
                    defaults:
                      run:
                        working-directory: deploy
                    steps:
                      - run: helmfile -e ${{ inputs.target }} apply --suppress-secrets
                      - run: helm upgrade --install redis bitnami/redis -f redis.yaml
                      - run: helmfile -f "$(ls ../generated/*.yaml)" apply
                """);
        List<String> problems = new ArrayList<>();
        List<Deploys.Target> t = Deploys.NONE.deployed(root, "helm", problems);
        assertThat(t).extracting(x -> x.tool() + " " + x.path() + " " + x.env() + " " + x.helmfileEnv() + " " + x.source())
                .containsExactly("helmfile deploy/helmfile.yaml ppe ppe deployed", "helmfile deploy/helmfile.yaml prod prod deployed");
        assertThat(t.getFirst().via()).isEqualTo(".github/workflows/deploy.yml job deploy line 1");
        assertThat(problems).singleElement().asString().startsWith("helmfile in .github/workflows/deploy.yml job deploy line 1: the path ")
                .contains("is not known before the run");

        List<RepoExport.Root> roots = RepoExport.roots(root, Deploys.NONE, problems);
        assertThat(roots).filteredOn(r -> r.kind().equals("helm")).singleElement().satisfies(r -> assertThat(r.targets()).hasSize(2));
        assertThat(problems).as("#400: what a workflow deploys is read, the other helmfiles are listed")
                .anyMatch(p -> p.equals("docs/helmfile-example.yml: helmfile not declared or deployed by a workflow: not read "
                        + "(the workflows deploy deploy/helmfile.yaml) (declare it under deploy: in repos.yaml, or ignore: it)"))
                .noneMatch(p -> p.startsWith("deploy/helmfile.yaml:"));
    }

    /** #400: a helmfile per environment, the workflow deploying some: the one it leaves out is said, not silently missing. */
    @Test
    void aHelmfileNoWorkflowDeploysIsListed() throws IOException {
        Path root = tmp.resolve("per-env");
        write(root.resolve("environments.yaml"), "environments:\n  dev: {}\n  ppe: {}\n  prod: {}\n");
        for (String env : List.of("dev", "ppe", "prod")) {
            write(root.resolve("helmfile-" + env + ".yaml"), "bases:\n  - environments.yaml\n---\nreleases: []\n");
        }
        write(root.resolve(".github/workflows/deploy.yml"), """
                on:
                  workflow_dispatch:
                    inputs:
                      target:
                        type: choice
                        options: [ppe, prod]
                jobs:
                  deploy:
                    runs-on: ubuntu-latest
                    steps:
                      - run: helmfile -f helmfile-${{ inputs.target }}.yaml -e ${{ inputs.target }} apply
                """);
        List<String> problems = new ArrayList<>();
        List<RepoExport.Root> roots = RepoExport.roots(root, Deploys.NONE, problems);
        assertThat(roots).filteredOn(r -> r.kind().equals("helm")).singleElement()
                .satisfies(r -> assertThat(r.targets()).extracting(Deploys.Target::path).containsExactly("helmfile-ppe.yaml", "helmfile-prod.yaml"));
        assertThat(problems).filteredOn(p -> p.contains("helmfile not declared")).singleElement().asString()
                .startsWith("helmfile-dev.yaml: helmfile not declared or deployed by a workflow: not read "
                        + "(the workflows deploy helmfile-ppe.yaml, helmfile-prod.yaml)");

        problems.clear();
        Deploys declared = new Deploys(List.of(new Deploys.Entry("helmfile", "helmfile-{env}.yaml", List.of("dev", "ppe", "prod"), List.of())), List.of());
        RepoExport.roots(root, declared, problems);
        assertThat(problems).as("declared: all three read, nothing listed").noneMatch(p -> p.contains("helmfile not declared"));
    }

    @Test
    void shellCommands() {
        assertThat(ShellCommands.deploys("""
                cd infra/live
                terragrunt run-all apply --terragrunt-working-dir ../stacks/prod --terragrunt-non-interactive
                terraform -chdir=../../tf/core plan -var-file prod.tfvars
                helm upgrade --install orders ./charts/orders -f ./charts/orders/values.yaml --values ./charts/orders/values-prod.yaml -n shop
                helmfile --file ../../k8s/helmfile.yaml --environment prod sync
                helmfile lint
                """, "")).extracting(d -> d.tool() + " " + d.path() + " " + d.env() + " " + d.files()).containsExactly(
                "terragrunt infra/stacks/prod null []",
                "terraform tf/core null [tf/core/prod.tfvars]",
                "helm infra/live/charts/orders null [infra/live/charts/orders/values.yaml, infra/live/charts/orders/values-prod.yaml]",
                "helmfile k8s/helmfile.yaml prod []");
    }
}

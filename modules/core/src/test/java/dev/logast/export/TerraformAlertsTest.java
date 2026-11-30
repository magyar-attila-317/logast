package dev.logast.export;

import dev.logast.facts.Edge;
import dev.logast.facts.FactSink;
import dev.logast.facts.FactWriter;
import dev.logast.facts.Header;
import dev.logast.facts.Node;
import dev.logast.kb.CodeMode;
import dev.logast.kb.KnowledgeBase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #348: a plain Terraform root module (no Terragrunt) is read too: its local modules followed (a module per alert,
 * calling a shared alert module). A Splunk saved search is an {@code alert} with its schedule, search and actions; the
 * service its search names is linked in the KB. #350: a root module is read when declared in repos.yaml or deployed by a
 * workflow, its environment from that, never from a file's name; found alone it is only listed.
 */
class TerraformAlertsTest {
    @TempDir
    Path tmp;

    private static void write(Path f, String text) throws IOException {
        Files.createDirectories(f.getParent());
        Files.writeString(f, text);
    }

    static Path repo(Path tmp) throws IOException {
        Path root = tmp.resolve("monitoring");
        Path tf = root.resolve("splunk/alerts/app_a/terraform");
        write(tf.resolve("providers.tf"), """
                provider "splunk" {
                  url        = var.splunk_base_url
                  auth_token = var.splunk_api_token
                }
                """);
        write(tf.resolve("versions.tf"), """
                terraform {
                  required_providers {
                    splunk = {
                      source = "splunk/splunk"
                    }
                  }
                }
                """);
        write(tf.resolve("variables.tf"), """
                variable "splunk_app" {
                  default = "app_a"
                }
                variable "splunk_base_url" {
                }
                variable "splunk_api_token" {
                  sensitive = true
                }
                variable "pager_key" {
                  sensitive = true
                }
                """);
        write(tf.resolve("alerts.tf"), """
                module "team_alerts" {
                  source = "./alerts"

                  splunk_app = var.splunk_app
                  pager_key  = var.pager_key
                }
                """);
        write(tf.resolve("alerts/variables.tf"), """
                variable "splunk_app" {
                }
                variable "pager_key" {
                }
                """);
        write(tf.resolve("alerts/orders_no_feed_prod.tf"), """
                module "orders_no_feed_prod" {
                  source = "../modules/alert"

                  name       = "[TEAM] - Orders - No feed - PROD"
                  disabled   = false
                  splunk_app = var.splunk_app

                  search = <<-SPL
                index=orders_index service="orders-service" level=INFO
                "Feed message received"
                | stats count
                | where count < 1
                SPL

                  description   = "No feed message from Monday to Saturday."
                  cron_schedule = "20 18 * * 1-6"
                  actions       = ["pager", "email"]

                  email = {
                    to = "team-orders@example.com"
                  }
                  pager_key = var.pager_key
                }
                """);
        write(tf.resolve("alerts/orders_errors_ppe.tf"), """
                module "orders_errors_ppe" {
                  source = "../modules/alert"

                  name       = "[TEAM] - Orders - Errors - PPE"
                  disabled   = true
                  splunk_app = var.splunk_app
                  search     = "index=orders_index service=\\"orders-service\\" level=ERROR | stats count | where count > 10"

                  description   = "Too many errors."
                  cron_schedule = "*/15 * * * *"
                  actions       = ["email"]
                }
                """);
        write(tf.resolve("modules/alert/variables.tf"), """
                variable "name" {
                }
                variable "disabled" {
                  default = false
                }
                variable "splunk_app" {
                }
                variable "search" {
                }
                variable "description" {
                  default = ""
                }
                variable "cron_schedule" {
                }
                variable "actions" {
                  default = []
                }
                variable "email" {
                  default = {}
                }
                variable "pager_key" {
                  default = ""
                }
                """);
        write(tf.resolve("modules/alert/main.tf"), """
                resource "splunk_saved_searches" "this" {
                  name          = var.name
                  search        = var.search
                  description   = var.description
                  cron_schedule = var.cron_schedule
                  disabled      = var.disabled
                  is_scheduled  = true
                  actions       = join(",", var.actions)

                  acl {
                    app = var.splunk_app
                  }
                }
                """);
        write(root.resolve("README.md"), "monitoring\n");
        return root;
    }

    static List<Deploys.Target> declared(Path root, List<String> envs, List<String> varFiles) {
        List<String> problems = new ArrayList<>();
        List<Deploys.Target> t = new Deploys(List.of(new Deploys.Entry("terraform", "splunk/alerts/*/terraform", envs, varFiles)), List.of())
                .declared(root, "terraform", problems);
        assertThat(problems).isEmpty();
        return t;
    }

    private static List<Node> extract(Path root, List<Deploys.Target> targets, List<Edge> edges, List<String> problems) {
        List<Node> nodes = new ArrayList<>();
        TerraformExtractor tx = new TerraformExtractor(false).withTargets(targets);
        tx.extract(root, new FactSink() {
            @Override
            public void node(Node n) {
                nodes.add(n);
            }

            @Override
            public void edge(Edge e) {
                edges.add(e);
            }
        });
        problems.addAll(tx.problems());
        return nodes;
    }

    @Test
    void aPlainRootModulesAlertsAreFacts() throws IOException {
        Path root = repo(tmp);
        assertThat(TerraformExtractor.applies(root)).as("a root module without Terragrunt").isTrue();
        List<Edge> edges = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        assertThat(extract(root, null, edges, problems)).as("found, not declared or deployed: not read").isEmpty();
        assertThat(problems).containsExactly("splunk/alerts/app_a/terraform: Terraform root module not declared or deployed by a workflow: "
                + "not read (declare it under deploy: in repos.yaml, or ignore: it)");
        problems.clear();
        List<Node> nodes = extract(root, declared(root, List.of(), List.of()), edges, problems);
        assertThat(problems).isEmpty();
        Node prod = nodes.stream().filter(n -> n.id().equals("alert:splunk:[TEAM] - Orders - No feed - PROD")).findFirst().orElseThrow();
        assertThat(prod.env()).as("none declared: not guessed from the file's name").isNull();
        assertThat(prod.attrs()).containsEntry("schedule", "20 18 * * 1-6").containsEntry("scheduleFormat", "unix")
                .containsEntry("disabled", false).containsEntry("app", "app_a")
                .containsEntry("fields", Map.of("index", "orders_index", "service", "orders-service", "level", "INFO"))
                .containsEntry("description", "No feed message from Monday to Saturday.");
        assertThat(String.valueOf(prod.attrs().get("search"))).contains("| where count < 1");
        assertThat(prod.evidence().file()).isEqualTo("splunk/alerts/app_a/terraform/modules/alert/main.tf");
        Node ppe = nodes.stream().filter(n -> n.id().equals("alert:splunk:[TEAM] - Orders - Errors - PPE")).findFirst().orElseThrow();
        assertThat(ppe.attrs()).containsEntry("disabled", true).containsEntry("schedule", "*/15 * * * *");
        assertThat(nodes).filteredOn(n -> n.kind().equals("alert")).hasSize(2);
        assertThat(edges).extracting(e -> e.from() + " -" + e.kind() + "-> " + e.to())
                .contains("tf-unit:splunk/alerts/app_a/terraform -defines-> alert:splunk:[TEAM] - Orders - No feed - PROD");
    }

    /** The KB links an alert to the service its search names (its application name), and its schedule answers. */
    @Test
    void anAlertWatchesTheServiceItsSearchNames() throws IOException {
        Path root = repo(tmp);
        Path kb = Files.createDirectories(tmp.resolve("kb"));
        StringWriter tf = new StringWriter();
        try (FactWriter w = new FactWriter(tf, Header.of("terraform", null, "monitoring", null))) {
            new TerraformExtractor(false).withTargets(declared(root, List.of("prod"), List.of())).extract(root, w);
        }
        Files.writeString(kb.resolve("monitoring.jsonl"), tf.toString());
        Files.writeString(kb.resolve("orders.jsonl"), """
                {"header":{"schema":"kb-facts/0","extractor":"java","repo":"orders-service"}}
                {"node":{"id":"service:Orders Service","kind":"service","attrs":{"application":"orders-service"},"evidence":{"file":"build.gradle.kts"}}}
                """);
        KnowledgeBase k = KnowledgeBase.load(List.of(kb));
        assertThat(k.outgoing("alert:splunk:[TEAM] - Orders - No feed - PROD")).extracting(e -> e.fact().kind() + " " + e.fact().to())
                .contains("watches service:Orders Service");
        CodeMode.Result r = CodeMode.run(k, "return schedule('alert:splunk:[TEAM] - Orders - No feed - PROD')");
        assertThat(r.error()).isNull();
        assertThat(r.json()).contains("cron 20 18 * * 1-6");
        assertThat(r.notes()).isEmpty();
    }
    /**
     * #350: a workflow that applies the root module, per environment of its matrix, with that environment's var file
     * after the shared one: deployed, each environment its own unit, inputs cascading in the order given.
     */
    @Test
    void aRootAWorkflowAppliesIsReadPerEnvironment() throws IOException {
        Path root = repo(tmp);
        Path tf = root.resolve("splunk/alerts/app_a/terraform");
        write(tf.resolve("common.tfvars"), "splunk_app = \"common_app\"\npager_key = \"x\"\n");
        write(tf.resolve("prod.tfvars"), "splunk_app = \"app_prod\"\n");
        write(tf.resolve("ppe.tfvars"), "");
        write(root.resolve(".github/workflows/alerts.yml"), """
                on:
                  workflow_dispatch:
                jobs:
                  apply:
                    runs-on: ubuntu-latest
                    strategy:
                      matrix:
                        env: [ppe, prod]
                    environment: ${{ matrix.env }}
                    steps:
                      - uses: actions/checkout@v4
                      - run: terraform init
                        working-directory: splunk/alerts/app_a/terraform
                      - run: |
                          cd splunk/alerts/app_a/terraform
                          terraform apply -auto-approve -var-file=common.tfvars -var-file=${{ matrix.env }}.tfvars
                """);
        List<String> problems = new ArrayList<>();
        List<Deploys.Target> targets = Deploys.NONE.deployed(root, "terraform", problems);
        assertThat(problems).isEmpty();
        assertThat(targets).extracting(t -> t.path() + " " + t.env() + " " + t.files() + " " + t.source()).containsExactly(
                "splunk/alerts/app_a/terraform ppe [splunk/alerts/app_a/terraform/common.tfvars, splunk/alerts/app_a/terraform/ppe.tfvars] deployed",
                "splunk/alerts/app_a/terraform prod [splunk/alerts/app_a/terraform/common.tfvars, splunk/alerts/app_a/terraform/prod.tfvars] deployed");
        List<Edge> edges = new ArrayList<>();
        List<Node> nodes = extract(root, targets, edges, problems);
        assertThat(problems).isEmpty();
        assertThat(nodes).filteredOn(n -> n.kind().equals("tf-unit")).extracting(Node::id)
                .containsExactly("tf-unit:splunk/alerts/app_a/terraform@ppe", "tf-unit:splunk/alerts/app_a/terraform@prod");
        assertThat(nodes).filteredOn(n -> n.id().startsWith("alert:") && "prod".equals(n.env()))
                .allSatisfy(n -> assertThat(n.attrs()).containsEntry("app", "app_prod"));
        assertThat(nodes).filteredOn(n -> n.id().startsWith("alert:") && "ppe".equals(n.env()))
                .allSatisfy(n -> assertThat(n.attrs()).containsEntry("app", "common_app"));
        assertThat(nodes).filteredOn(n -> n.kind().equals("tf-unit")).first().extracting(n -> n.attrs().get("via"))
                .asString().startsWith(".github/workflows/alerts.yml job apply");
    }

    /** #350: an ignored path is not listed either; a declaration of something that is not there says so. */
    @Test
    void ignoredAndUnmatched() throws IOException {
        Path root = repo(tmp);
        List<String> problems = new ArrayList<>();
        Deploys ignore = new Deploys(List.of(), List.of("splunk/**"));
        RepoExport.roots(root, ignore, problems);
        TerraformExtractor tx = new TerraformExtractor(false).ignoring(ignore::ignored);
        tx.extract(root, new FactSink() {
            @Override
            public void node(Node n) {
            }

            @Override
            public void edge(Edge e) {
            }
        });
        assertThat(tx.problems()).as("ignored: not listed").isEmpty();
        assertThat(problems).isEmpty();
        Deploys wrong = new Deploys(List.of(new Deploys.Entry("terraform", "infra/*", List.of(), List.of())), List.of());
        assertThat(wrong.declared(root, "terraform", problems)).isEmpty();
        assertThat(problems).containsExactly("terraform: infra/* (declared in repos.yaml) matches no folder with .tf files in the repo");
    }
}

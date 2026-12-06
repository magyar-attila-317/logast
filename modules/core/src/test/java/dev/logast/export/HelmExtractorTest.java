package dev.logast.export;

import dev.logast.facts.Edge;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.assertj.core.api.Assertions.assertThat;

/** #160: a Helm repo's rendered manifests per environment as facts. */
class HelmExtractorTest {
    @TempDir
    Path tmp;

    private static final class Collect implements FactSink {
        final List<Node> nodes = new ArrayList<>();
        final List<Edge> edges = new ArrayList<>();

        @Override
        public void node(Node n) {
            nodes.add(n);
        }

        @Override
        public void edge(Edge e) {
            edges.add(e);
        }

        Node node(String id, String env) {
            return nodes.stream().filter(n -> n.id().equals(id) && Objects.equals(n.env(), env)).findFirst().orElseThrow(
                    () -> new AssertionError("no " + id + " in " + env + ": " + nodes.stream().map(Node::id).toList()));
        }

        List<String> edges(String env) {
            return edges.stream().filter(e -> Objects.equals(e.env(), env)).map(e -> e.from() + " -" + e.kind() + "-> " + e.to()).toList();
        }
    }

    private static String manifests(String env, String tag, String host, String cron) {
        return """
                ---
                # Source: platform/charts/orders/templates/secretproviderclass.yaml
                apiVersion: secrets-store.csi.x-k8s.io/v1
                kind: SecretProviderClass
                metadata:
                  name: orders-kv
                spec:
                  provider: azure
                  parameters:
                    keyvaultName: kv-orders-ENV
                    objects: |
                      array:
                        - |
                          objectName: db-password
                          objectType: secret
                        - |
                          objectName: api-key
                          objectType: secret
                          objectAlias: partner-key
                  secretObjects:
                    - secretName: orders-secrets
                      type: Opaque
                      data:
                        - objectName: db-password
                          key: db-password
                        - objectName: partner-key
                          key: partner-key
                ---
                # Source: platform/charts/orders/templates/configmap.yaml
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: orders-config
                data:
                  SUMMARY_SCHEDULE: "0 0 3 * * WED-SAT"
                  SPRING_PROFILES_ACTIVE: ENV,azure
                  SHIPPING_URL: http://overridden-by-env:8080
                  SPRING_DATASOURCE_URL: jdbc:postgresql://db/orders
                  REPORT_KEY: report-cron
                ---
                # Source: platform/charts/orders/templates/deployment.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: orders
                  labels:
                    app.kubernetes.io/instance: platform
                    helm.sh/chart: orders-1.0.0
                spec:
                  replicas: 2
                  template:
                    metadata:
                      labels:
                        app: orders
                        tier: backend
                    spec:
                      containers:
                        - name: orders
                          image: registry.example.com/shop/orders:TAG
                          env:
                            - name: SHIPPING_URL
                              value: http://shipping:8080
                            - name: LEGACY_DB_PASSWORD
                              value: Pr0d-Pa55-2024
                            - name: E2E_PASSWORD
                              value: test
                            - name: SPRING_DATASOURCE_PASSWORD
                              valueFrom:
                                secretKeyRef:
                                  name: orders-secrets
                                  key: db-password
                            - name: PARTNER_KEY
                              valueFrom:
                                secretKeyRef:
                                  name: orders-secrets
                                  key: partner-key
                            - name: REPORT_SCHEDULE_KEY
                              valueFrom:
                                configMapKeyRef:
                                  name: orders-config
                                  key: REPORT_KEY
                          envFrom:
                            - configMapRef:
                                name: orders-config
                            - configMapRef:
                                name: orders-config
                              prefix: CFG_
                      volumes:
                        - name: kv
                          csi:
                            driver: secrets-store.csi.k8s.io
                            volumeAttributes:
                              secretProviderClass: orders-kv
                ---
                # Source: platform/charts/orders/templates/service.yaml
                apiVersion: v1
                kind: Service
                metadata:
                  name: orders
                spec:
                  selector:
                    app: orders
                  ports:
                    - name: http
                      port: 8080
                ---
                # Source: platform/charts/orders/templates/ingress.yaml
                apiVersion: networking.k8s.io/v1
                kind: Ingress
                metadata:
                  name: orders
                spec:
                  rules:
                    - host: HOST
                      http:
                        paths:
                          - path: /api
                            backend:
                              service:
                                name: orders
                                port:
                                  number: 8080
                ---
                # Source: platform/charts/orders/templates/cronjob.yaml
                apiVersion: batch/v1
                kind: CronJob
                metadata:
                  name: orders-cleanup
                  labels:
                    app.kubernetes.io/instance: platform
                spec:
                  schedule: "CRON"
                  timeZone: Europe/Berlin
                  jobTemplate:
                    spec:
                      template:
                        spec:
                          containers:
                            - name: cleanup
                              image: registry.example.com/shop/orders:TAG
                ---
                # Source: kafka-topics/templates/topics.yaml
                apiVersion: kafka.strimzi.io/v1beta2
                kind: KafkaTopic
                metadata:
                  name: orders-placed
                  labels:
                    strimzi.io/cluster: main
                spec:
                  topicName: orders.placed
                  partitions: 6
                  replicas: 3
                  config:
                    retention.ms: 604800000
                ---
                # Source: kafka-topics/templates/users.yaml
                apiVersion: kafka.strimzi.io/v1beta2
                kind: KafkaUser
                metadata:
                  name: billing
                spec:
                  authorization:
                    type: simple
                    acls:
                      - resource: {type: topic, name: orders.placed, patternType: literal}
                        operations: [Read, Describe]
                      - resource: {type: group, name: billing}
                        operations: [Read]
                ---
                # Source: platform/templates/dashboards.yaml
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: orders-dashboards
                  labels:
                    grafana_dashboard: "1"
                  annotations:
                    grafana_folder: Shop
                data:
                  orders.json: |
                    {"title": "Orders", "panels": [{"targets": [{"expr": "sum(rate(orders_placed_total{env=\\"ENV\\"}[5m])) by (status)"}, {"expr": "histogram_quantile(0.95, sum(rate(http_server_requests_seconds_bucket[5m])) by (le))"}]}]}
                """.replace("ENV", env).replace("TAG", tag).replace("HOST", host).replace("CRON", cron);
    }

    private Path repo() throws IOException {
        Path root = tmp.resolve("deploy");
        Files.createDirectories(root.resolve("charts/platform/charts/orders/templates"));
        Files.createDirectories(root.resolve("charts/kafka-topics/templates"));
        Files.createDirectories(root.resolve("values/prod"));
        Files.writeString(root.resolve("helmfile.yaml"), """
                environments:
                  dev:
                    values: [values/dev/common.yaml]
                  prod:
                    values: [values/prod/common.yaml]

                releases:
                  - name: platform
                    chart: ./charts/platform
                """);
        Files.writeString(root.resolve("charts/platform/Chart.yaml"), "apiVersion: v2\nname: platform\nversion: 1.0.0\n");
        Files.writeString(root.resolve("charts/platform/charts/orders/Chart.yaml"), "apiVersion: v2\nname: orders\nversion: 1.0.0\n");
        Files.writeString(root.resolve("charts/platform/charts/orders/templates/deployment.yaml"), "kind: Deployment\n");
        Files.writeString(root.resolve("charts/kafka-topics/Chart.yaml"), "apiVersion: v2\nname: kafka-topics\nversion: 0.1.0\n");
        Files.writeString(root.resolve("charts/kafka-topics/templates/topics.yaml"), "{{- range .Values.topics }}\nname: {{ .name }}\n{{- end }}\n");
        Files.writeString(root.resolve("values/prod/topics.yaml"), "topics:\n  - name: orders.placed\n    partitions: 6\n");
        Path rendered = Files.createDirectories(root.resolve("rendered"));
        Files.writeString(rendered.resolve("dev.yaml"), manifests("dev", "dev-41", "orders.dev.example.com", "*/30 * * * *"));
        Files.writeString(rendered.resolve("prod.yaml"), manifests("prod", "1.4.2", "orders.example.com", "0 3 * * *"));
        return root;
    }

    private Path fake(String name, String script, Path calls, Path root) throws IOException {
        Path fake = tmp.resolve(name);
        Files.writeString(fake, script.replace("CALLS", calls.toString()).replace("RENDERED", root.resolve("rendered").toString()));
        fake.toFile().setExecutable(true);
        return fake;
    }

    /**
     * #350: a helmfile per environment is read because repos.yaml says so ({@code helmfile-{env}.yaml}), not because of
     * its name: without the declaration it is only listed, like a {@code helmfile-example.yml}. {@code -e} is passed
     * only to the file that declares that environment.
     */
    /** A per-environment helmfile whose environments come from its bases still gets its -e (else helmfile renders "default"). */
    @Test
    void environmentsDeclaredInABaseCount() throws IOException {
        Path root = tmp.resolve("bases");
        Files.createDirectories(root.resolve("deploy/common"));
        Files.writeString(root.resolve("deploy/environments.yaml"), "environments:\n  dev: {}\n  prod:\n    values: [a.yaml]\n");
        Files.writeString(root.resolve("deploy/common/more.yaml"), "environments:\n  rtl: {}\n");
        Files.writeString(root.resolve("deploy/templates.yaml"), "templates:\n  default: {}\n");
        Files.writeString(root.resolve("deploy/helmfile-prod.yaml"), "bases:\n  - environments.yaml\n  - \"templates.yaml\"\n"
                + "  - git::https://example.com/x.git@b.yaml\n---\nreleases:\n  - name: app\n    chart: ./app\n");
        Files.writeString(root.resolve("deploy/helmfile-rtl.yaml"), "bases: [common/more.yaml, '{{ .Env.X }}.yaml']\nreleases: []\n");
        assertThat(HelmExtractor.environments(root.resolve("deploy/helmfile-prod.yaml"))).containsExactly("dev", "prod");
        assertThat(HelmExtractor.environments(root.resolve("deploy/helmfile-rtl.yaml"))).containsExactly("rtl");

        Deploys d = new Deploys(List.of(new Deploys.Entry("helmfile", "deploy/helmfile-{env}.yaml", List.of(), List.of())), List.of());
        assertThat(d.declared(root, "helm", new ArrayList<>())).extracting(t -> t.path() + " " + t.env() + " " + t.helmfileEnv())
                .containsExactlyInAnyOrder("deploy/helmfile-prod.yaml prod prod", "deploy/helmfile-rtl.yaml rtl rtl");
    }

    @Test
    void aHelmfilePerEnvironmentIsReadWhenDeclared() throws IOException, InterruptedException {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell");
        Path root = repo();
        Files.delete(root.resolve("helmfile.yaml"));
        Files.writeString(root.resolve("helmfile-dev.yaml"), "releases:\n  - name: platform\n    chart: ./charts/platform\n");
        Files.writeString(root.resolve("helmfile-prod.yaml"), "environments:\n  prod:\n    values: [values/prod/common.yaml]\n"
                + "releases:\n  - name: platform\n    chart: ./charts/platform\n");
        Files.writeString(root.resolve("helmfile-example.yml"), "releases:\n  - name: demo\n    chart: ./charts/platform\n");

        List<String> found = new ArrayList<>();
        assertThat(RepoExport.roots(root, Deploys.NONE, found)).noneMatch(r -> r.kind().equals("helm"));
        assertThat(found).as("listed, not read").anyMatch(p -> p.startsWith("helmfile-dev.yaml: helmfile not declared"))
                .anyMatch(p -> p.startsWith("helmfile-example.yml: helmfile not declared"));

        List<String> problems = new ArrayList<>();
        Deploys d = new Deploys(List.of(new Deploys.Entry("helmfile", "helmfile-{env}.yaml", List.of("dev", "prod"), List.of())), List.of());
        List<RepoExport.Root> roots = RepoExport.roots(root, d, problems);
        assertThat(problems).as("a declaration: nothing else of Helm is listed").isEmpty();
        List<Deploys.Target> targets = roots.stream().filter(r -> r.kind().equals("helm")).findFirst().orElseThrow().targets();
        assertThat(targets).extracting(t -> t.path() + " " + t.env() + " " + t.helmfileEnv())
                .containsExactly("helmfile-dev.yaml dev null", "helmfile-prod.yaml prod prod");

        Path calls = tmp.resolve("calls.txt");
        Path helmfile = fake("helmfile", """
                #!/bin/sh
                echo "$*" >> CALLS
                name=$(basename "$2"); env=${name#helmfile-}; env=${env%.yaml}
                case "$*" in
                  *" list "*) echo '[{"name":"platform","chart":"./charts/platform","namespace":"shop","enabled":true}]' ;;
                  *template*) cat "RENDERED/$env.yaml" ;;
                esac
                """, calls, root);
        Collect c = new Collect();
        HelmExtractor hx = new HelmExtractor(List.of(), List.of(), null, helmfile.toString()).withTargets(targets, null);
        hx.extract(root, c);
        assertThat(hx.problems()).isEmpty();
        assertThat(Files.readAllLines(calls)).containsExactly(
                "-f " + root.resolve("helmfile-dev.yaml") + " list --output json",
                "-f " + root.resolve("helmfile-dev.yaml") + " template --selector name=platform",
                "-f " + root.resolve("helmfile-prod.yaml") + " -e prod list --output json",
                "-f " + root.resolve("helmfile-prod.yaml") + " -e prod template --selector name=platform");
        assertThat(c.node("deployment:orders", "prod").attrs()).containsEntry("replicas", 2);
        assertThat(c.node("deployment:orders", "dev")).isNotNull();
        assertThat(c.node("release:platform", "prod").evidence().file()).isEqualTo("helmfile-prod.yaml");
        assertThat(c.node("release:platform", "prod").attrs()).containsEntry("source", "declared").containsEntry("via", "repos.yaml");
    }

    /** #350: a standalone chart, its values files in the declared order ({@code helm template -f a -f b}, later wins). */
    @Test
    void aStandaloneChartWithCascadingValues() throws IOException, InterruptedException {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell");
        Path root = repo();
        Files.delete(root.resolve("helmfile.yaml"));
        Path chart = root.resolve("charts/platform");
        Files.writeString(chart.resolve("values.yaml"), "replicas: 1\n");
        Files.writeString(chart.resolve("values-prod.yaml"), "replicas: 2\n");
        List<String> problems = new ArrayList<>();
        Deploys d = new Deploys(List.of(new Deploys.Entry("helm", "charts/platform", List.of("prod", "dev"),
                List.of("values.yaml", "values-{env}.yaml"))), List.of());
        List<Deploys.Target> targets = d.declared(root, "helm", problems);
        assertThat(problems).as("no values-dev.yaml: that environment is not read, and said so")
                .containsExactly("helm charts/platform (dev): no charts/platform/values-dev.yaml (declared in repos.yaml): not read");
        Path calls = tmp.resolve("calls.txt");
        Path helm = fake("helm", """
                #!/bin/sh
                echo "$*" >> CALLS
                last=$(eval echo \\${$#}); env=$(basename "$last" .yaml); env=${env#values-}
                cat "RENDERED/$env.yaml"
                """, calls, root);
        Collect c = new Collect();
        HelmExtractor hx = new HelmExtractor(List.of(), List.of(), null, "no-helmfile").withTargets(targets, helm.toString());
        hx.extract(root, c);
        assertThat(hx.problems()).isEmpty();
        assertThat(Files.readAllLines(calls)).containsExactly("template platform " + chart + " -f " + chart.resolve("values.yaml")
                + " -f " + chart.resolve("values-prod.yaml"));
        assertThat(c.node("deployment:orders", "prod").attrs()).containsEntry("replicas", 2);
        assertThat(c.node("release:platform", "prod").attrs()).containsEntry("chart", "charts/platform")
                .containsEntry("values", List.of("charts/platform/values.yaml", "charts/platform/values-prod.yaml"));
    }

    /** #378: a release whose render has no workload says so, with what it rendered: its deployments are not in the facts. */
    @Test
    void aReleaseThatRendersNoWorkloadSaysSo() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell");
        Path root = repo();
        Files.delete(root.resolve("helmfile.yaml"));
        Files.writeString(root.resolve("charts/platform/values.yaml"), "enabled: false\n");
        List<String> problems = new ArrayList<>();
        Deploys d = new Deploys(List.of(new Deploys.Entry("helm", "charts/platform", List.of("prod"), List.of("values.yaml"))), List.of());
        List<Deploys.Target> targets = d.declared(root, "helm", problems);
        Path helm = fake("helm", """
                #!/bin/sh
                printf -- '---\\n# Source: platform/templates/cm.yaml\\napiVersion: v1\\nkind: ConfigMap\\nmetadata:\\n  name: platform\\n---\\napiVersion: v1\\nkind: Service\\nmetadata:\\n  name: platform\\n'
                """, tmp.resolve("calls.txt"), root);
        Collect c = new Collect();
        HelmExtractor hx = new HelmExtractor(List.of(), List.of(), null, "no-helmfile").withTargets(targets, helm.toString());
        hx.extract(root, c);
        assertThat(hx.problems()).singleElement().asString().startsWith("prod: ")
                .contains("rendered no workload (ConfigMap, Service) with charts/platform/values.yaml");
    }

    /**
     * #364: a chart in another fleet member (a shared chart), rendered with this repo's values files: the release is
     * named after this repo, rendered for the declared namespace, and the chart's dependencies are fetched in a copy, so
     * the other repo's clone stays as it is. An environment without its values file is said, not read.
     */
    @Test
    void aChartInAnotherRepoWithThisReposValues() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeTrue(Files.isExecutable(Path.of("/bin/sh")), "needs a POSIX shell");
        Path svc = tmp.resolve("billing");
        Files.createDirectories(svc.resolve("helm-values"));
        Files.createDirectories(svc.resolve("rendered"));
        Files.writeString(svc.resolve("helm-values/common.yml"), "replicas: 1\n");
        Files.writeString(svc.resolve("helm-values/dev.yml"), "replicas: 2\n");
        Files.writeString(svc.resolve("rendered/dev.yaml"), manifests("dev", "1.0.0", "orders.example.com", "0 3 * * *"));
        Path shared = tmp.resolve("shared-actions");
        Files.createDirectories(shared.resolve("helm-chart/templates"));
        Files.writeString(shared.resolve("helm-chart/Chart.yaml"), """
                apiVersion: v2
                name: service
                version: 1.0.0
                dependencies:
                  - name: metrics-server
                    version: 3.x.x
                    repository: https://charts.example.org
                """);
        List<String> problems = new ArrayList<>();
        Deploys d = new Deploys(List.of(new Deploys.Entry("helm", "helm-chart", List.of("dev", "prod"),
                List.of("helm-values/common.yml", "helm-values/{env}.yml"), "shared", null, "{repo}-{env}")), List.of())
                .withRepos("billing", name -> name.equals("shared") ? shared : null);
        List<Deploys.Target> targets = d.declared(svc, "helm", problems);
        assertThat(problems).as("no helm-values/prod.yml: prod is not read, and said so")
                .containsExactly("helm shared:helm-chart (declared in repos.yaml) (prod): no helm-values/prod.yml in this repo: not read");
        Path calls = tmp.resolve("calls.txt");
        Path helm = fake("helm", """
                #!/bin/sh
                echo "$*" >> CALLS
                if [ "$1" = dependency ]; then mkdir -p "$3/charts" && touch "$3/charts/metrics-server.tgz"; exit 0; fi
                cat "RENDERED/dev.yaml"
                """, calls, svc);
        Collect c = new Collect();
        HelmExtractor hx = new HelmExtractor(List.of(), List.of(), null, "no-helmfile").withTargets(targets, helm.toString());
        hx.extract(svc, c);
        assertThat(hx.problems()).isEmpty();
        List<String> lines = Files.readAllLines(calls);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0)).as("the dependencies, fetched in a copy").startsWith("dependency update ").doesNotContain(shared.toString());
        String copy = lines.get(0).substring("dependency update ".length());
        assertThat(lines.get(1)).isEqualTo("template billing " + copy + " --namespace billing-dev -f " + svc.resolve("helm-values/common.yml")
                + " -f " + svc.resolve("helm-values/dev.yml"));
        assertThat(shared.resolve("helm-chart/charts")).as("the other repo's clone is left as it is").doesNotExist();
        assertThat(Path.of(copy)).as("the copy is gone").doesNotExist();
        Node release = c.node("release:billing", "dev");
        assertThat(release.attrs()).containsEntry("chart", "helm-chart").containsEntry("chartRepo", "shared")
                .containsEntry("namespace", "billing-dev").containsEntry("source", "declared")
                .containsEntry("values", List.of("helm-values/common.yml", "helm-values/dev.yml"));
        assertThat(release.evidence().file()).as("this repo's file, not the other repo's Chart.yaml").isEqualTo("helm-values/common.yml");
        assertThat(c.node("deployment:orders", "dev")).isNotNull();

        List<String> missing = new ArrayList<>();
        new Deploys(List.of(new Deploys.Entry("helm", "helm-chart", List.of("dev"), List.of(), "elsewhere", null, null)), List.of())
                .withRepos("billing", name -> null).declared(svc, "helm", missing);
        assertThat(missing).containsExactly("helm elsewhere:helm-chart (declared in repos.yaml): elsewhere is not a member of the fleet "
                + "(add it to repos.yaml): not read");
    }

    /** #350: a render of 10k+ lines (hundreds of workloads) is read in seconds, as facts per resource. */
    @Test
    void aLargeRenderIsReadAsFacts() throws IOException {
        Path root = repo();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            big.append(manifests("prod", "1.0." + i, "orders.example.com", "0 3 * * *").replace("name: orders\n", "name: orders-" + i + "\n"));
        }
        assertThat(big.toString().lines().count()).isGreaterThan(10_000);
        Files.writeString(root.resolve("rendered/prod.yaml"), big.toString());
        Collect c = new Collect();
        long start = System.nanoTime();
        HelmExtractor hx = new HelmExtractor(List.of("prod"), List.of(), root.resolve("rendered"));
        hx.extract(root, c);
        long ms = (System.nanoTime() - start) / 1_000_000;
        assertThat(hx.problems()).isEmpty();
        assertThat(c.nodes).filteredOn(n -> n.kind().equals("deployment")).hasSize(300);
        assertThat(ms).as("milliseconds").isLessThan(20_000);
    }

    @Test
    void eachEnvironmentsManifestsBecomeFacts() throws IOException {
        Path root = repo();
        Collect c = new Collect();
        HelmExtractor hx = new HelmExtractor(List.of(), List.of(), root.resolve("rendered"));
        hx.extract(root, c);
        assertThat(hx.problems()).isEmpty();

        Node prod = c.node("deployment:orders", "prod");
        assertThat(prod.attrs()).containsEntry("replicas", 2).containsEntry("release", "platform").containsEntry("chart", "orders-1.0.0")
                .as("the umbrella's subchart it is rendered from").containsEntry("subchart", "orders")
                .containsEntry("envFrom", List.of("configmap:orders-config", "configmap:orders-config"));
        @SuppressWarnings("unchecked")
        Map<String, Object> env = (Map<String, Object>) prod.attrs().get("env");
        assertThat(env).containsEntry("SHIPPING_URL", "http://shipping:8080")
                .as("a Key Vault object synced into a Secret, read as an env var").containsEntry("SPRING_DATASOURCE_PASSWORD", "secret:kv-orders-prod/db-password")
                .as("through its alias").containsEntry("PARTNER_KEY", "secret:kv-orders-prod/api-key");
        assertThat(env).as("#365: a ConfigMap's keys are the container's env vars (envFrom, its prefix, configMapKeyRef)")
                .containsEntry("SUMMARY_SCHEDULE", "0 0 3 * * WED-SAT").containsEntry("SPRING_PROFILES_ACTIVE", "prod,azure")
                .containsEntry("CFG_SUMMARY_SCHEDULE", "0 0 3 * * WED-SAT").containsEntry("REPORT_SCHEDULE_KEY", "report-cron")
                .as("the container's own env: wins over envFrom").containsEntry("SHIPPING_URL", "http://shipping:8080");
        assertThat(prod.evidence().file()).as("the subchart's template in the repo").isEqualTo("charts/platform/charts/orders/templates/deployment.yaml");
        assertThat(env).as("#183: a password written in a chart never reaches the facts; a test stub stays")
                .containsEntry("LEGACY_DB_PASSWORD", dev.logast.facts.Secrets.REDACTED).containsEntry("E2E_PASSWORD", "test");
        assertThat(c.nodes.toString()).doesNotContain("Pr0d-Pa55-2024");

        assertThat(c.edges("prod")).contains(
                "deployment:orders -deploys-> image:registry.example.com/shop/orders",
                "deployment:orders -uses-secret-> secret:kv-orders-prod/db-password",
                "k8s-service:orders -routes-> deployment:orders",
                "ingress:orders -routes-> k8s-service:orders",
                "job:platform:orders-cleanup -deploys-> image:registry.example.com/shop/orders",
                "kafka-user:billing -may-read-> topic:orders.placed",
                "dashboard:Orders -queries-> metric:orders_placed_total",
                "dashboard:Orders -queries-> metric:http_server_requests_seconds_bucket");
        assertThat(c.edges("prod")).as("a group ACL is no topic").noneMatch(e -> e.contains("topic:billing"));
        assertThat(c.edges.stream().filter(e -> e.kind().equals("deploys") && "prod".equals(e.env())).findFirst().orElseThrow().attrs())
                .containsEntry("tag", "1.4.2");
        assertThat(c.edges("dev")).contains("deployment:orders -uses-secret-> secret:kv-orders-dev/db-password");

        assertThat(c.node("ingress:orders", "dev").attrs()).containsEntry("hosts", List.of("orders.dev.example.com"));
        assertThat(c.node("job:platform:orders-cleanup", "prod").attrs()).as("a CronJob is a job with a schedule runs_on reads")
                .containsEntry("schedule", "0 3 * * *").containsEntry("scheduleFormat", "unix").containsEntry("subchart", "orders").containsEntry("zone", "Europe/Berlin");
        assertThat(c.node("job:platform:orders-cleanup", "dev").attrs()).containsEntry("schedule", "*/30 * * * *");

        Node topic = c.node("topic:orders.placed", "prod");
        assertThat(topic.attrs()).containsEntry("partitions", 6).containsEntry("cluster", "main");
        assertThat(topic.evidence().file()).as("where people edit topics: the values file").isEqualTo("values/prod/topics.yaml");
        assertThat(topic.evidence().line()).isEqualTo(2);
        assertThat(c.node("dashboard:Orders", "prod").attrs()).containsEntry("folder", "Shop");
        assertThat(c.edges("prod")).noneMatch(e -> e.contains("metric:by") || e.contains("metric:histogram_quantile"));
    }

    /** #183: a secret written in plain text is listed by risks, where it was found. */
    @Test
    void plainSecretsAreListedByRisks() throws IOException {
        Path root = repo();
        java.io.StringWriter w = new java.io.StringWriter();
        try (dev.logast.facts.FactWriter fw = new dev.logast.facts.FactWriter(w, dev.logast.facts.Header.of("helm", null, "deploy", null))) {
            new HelmExtractor(List.of(), List.of(), root.resolve("rendered")).extract(root, fw);
        }
        Path kb = Files.createDirectories(tmp.resolve("kb"));
        Files.writeString(kb.resolve("deploy.jsonl"), w.toString());
        String risks = dev.logast.kb.Lineage.risks(dev.logast.kb.KnowledgeBase.load(List.of(kb)), "prod");
        assertThat(risks).contains("secrets written in plain text (1)", "- deployment:orders [prod]: env.LEGACY_DB_PASSWORD")
                .doesNotContain("E2E_PASSWORD");
    }

    @Test
    void helpers() {
        assertThat(HelmExtractor.environments("""
                environments:
                  dev:
                    values: [a.yaml]
                  prod: {}

                releases:
                  - name: x
                """)).containsExactly("dev", "prod");
        assertThat(HelmManifests.splitImage("registry.example.com:5000/shop/orders:1.2")).containsExactly("registry.example.com:5000/shop/orders", "1.2");
        assertThat(HelmManifests.splitImage("orders")).containsExactly("orders", null);
        assertThat(HelmManifests.splitImage("orders@sha256:abc")).containsExactly("orders", "sha256:abc");
    }

    @Test
    void withoutHelmfileOrRenderedManifestsItSaysWhatIsMissing() throws IOException {
        Path root = repo();
        HelmExtractor hx = new HelmExtractor(List.of("staging"), List.of(), root.resolve("rendered"));
        hx.extract(root, new Collect());
        assertThat(hx.problems()).singleElement().asString().startsWith("staging: no ");
    }
}

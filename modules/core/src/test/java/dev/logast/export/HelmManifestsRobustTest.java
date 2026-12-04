package dev.logast.export;

import dev.logast.facts.Edge;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactSink;
import dev.logast.facts.Node;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * #377: one document of a render that cannot be read (a SecretProviderClass's objects in a shape the reader does not
 * know, a document that is no YAML) is named and left out; the workloads of the render are read anyway.
 */
class HelmManifestsRobustTest {
    /** #379: a separator the split does not see ("--- # x" after a template's trimming) loses no document. */
    @Test
    void aPieceWithSeveralDocumentsGivesEachOfThem() throws IOException {
        String rendered = """
                ---
                # Source: chart/templates/app.yaml
                apiVersion: v1
                kind: Service
                metadata:
                  name: hooks
                spec:
                  selector:
                    app: hooks
                --- # the workload
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: hooks
                spec:
                  template:
                    metadata:
                      labels:
                        app: hooks
                    spec:
                      containers:
                        - name: hooks
                          image: registry.example.com/hooks:1
                """;
        List<Node> nodes = new ArrayList<>();
        HelmManifests hm = new HelmManifests("prod", source -> Evidence.at(source, null), name -> null);
        hm.extract(rendered, new FactSink() {
            @Override
            public void node(Node n) {
                nodes.add(n);
            }

            @Override
            public void edge(Edge e) {
            }
        });
        assertThat(nodes).extracting(Node::id).contains("deployment:hooks");
        assertThat(hm.problems()).isEmpty();
    }

    /** #380: an Argo Rollout is a workload: its pod template, env vars from a ConfigMap included, as a Deployment's. */
    @Test
    void anArgoRolloutIsAWorkload() throws IOException {
        String rendered = """
                ---
                # Source: shared/templates/configmap.yml
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: hooks-config
                data:
                  BROKERS: kafka-1.example.net:9093
                ---
                # Source: shared/templates/rollout.yml
                apiVersion: argoproj.io/v1alpha1
                kind: Rollout
                metadata:
                  name: hooks-prod
                spec:
                  replicas: 2
                  strategy:
                    canary:
                      steps:
                        - setWeight: 20
                  template:
                    metadata:
                      labels:
                        app: hooks
                    spec:
                      containers:
                        - name: hooks
                          image: registry.example.com/hooks:1
                          envFrom:
                            - configMapRef:
                                name: hooks-config
                """;
        List<Node> nodes = new ArrayList<>();
        HelmManifests hm = new HelmManifests("prod", source -> Evidence.at(source, null), name -> null);
        hm.extract(rendered, new FactSink() {
            @Override
            public void node(Node n) {
                nodes.add(n);
            }

            @Override
            public void edge(Edge e) {
            }
        });
        Node rollout = nodes.stream().filter(n -> n.id().equals("deployment:hooks-prod")).findFirst().orElseThrow();
        assertThat(rollout.attrs()).containsEntry("workload", "Rollout").containsEntry("replicas", 2)
                .containsEntry("env", Map.of("BROKERS", "kafka-1.example.net:9093"));
    }

    @Test
    void aDocumentThatCannotBeReadLeavesTheOthers() throws IOException {
        String rendered = """
                ---
                # Source: chart/templates/secret-provider.yaml
                apiVersion: secrets-store.csi.x-k8s.io/v1
                kind: SecretProviderClass
                metadata:
                  name: hooks-kv
                spec:
                  parameters:
                    keyvaultName: kv-hooks
                    objects: |
                      array: [ "objectName: a", {unclosed
                ---
                # Source: chart/templates/broken.yaml
                kind: Note
                metadata: {name: broken
                ---
                # Source: chart/templates/configmap.yaml
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: hooks-config
                data:
                  BROKERS: kafka-1.example.net:9093
                ---
                # Source: chart/templates/deployment.yaml
                apiVersion: apps/v1
                kind: Deployment
                metadata:
                  name: hooks
                spec:
                  template:
                    spec:
                      containers:
                        - name: hooks
                          image: registry.example.com/hooks:1
                          envFrom:
                            - configMapRef:
                                name: hooks-config
                """;
        List<Node> nodes = new ArrayList<>();
        HelmManifests hm = new HelmManifests("prod", source -> Evidence.at(source, null), name -> null);
        hm.extract(rendered, new FactSink() {
            @Override
            public void node(Node n) {
                nodes.add(n);
            }

            @Override
            public void edge(Edge e) {
            }
        });
        Node deployment = nodes.stream().filter(n -> n.id().equals("deployment:hooks")).findFirst().orElseThrow();
        assertThat(deployment.attrs().get("env")).as("the workload, with its ConfigMap's env vars").isEqualTo(Map.of("BROKERS", "kafka-1.example.net:9093"));
        assertThat(hm.problems()).hasSize(2).anySatisfy(p -> assertThat(p).startsWith("chart/templates/broken.yaml could not be read"))
                .anySatisfy(p -> assertThat(p).startsWith("SecretProviderClass hooks-kv (chart/templates/secret-provider.yaml) could not be read"));
    }
}

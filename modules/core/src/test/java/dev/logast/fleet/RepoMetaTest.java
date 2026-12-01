package dev.logast.fleet;

import dev.logast.facts.Node;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** #356: what describes a fleet member: repos.yaml's description, the README's first paragraph, GitHub's description. */
class RepoMetaTest {
    @TempDir
    Path tmp;

    @Test
    void theReadmesFirstProseParagraphSkipsTitlesBadgesAndHtml() throws IOException {
        Files.writeString(tmp.resolve("README.md"), """
                ---
                layout: x
                ---
                # Orders service
                [![build](https://ci/badge.svg)](https://ci)
                <img src="logo.png">

                Takes orders from the shop
                and hands them to billing.

                ## Build
                gradle build
                """);
        assertThat(RepoMeta.readmeParagraph(tmp)).isEqualTo("Takes orders from the shop and hands them to billing.");
        assertThat(RepoMeta.paragraph(List.of("Orders", "======", "", "Underlined title, then text."))).isEqualTo("Underlined title, then text.");
        assertThat(RepoMeta.paragraph(List.of("# Only a title", "```", "code", "```"))).isNull();
        assertThat(RepoMeta.paragraph(List.of("x".repeat(400)))).hasSize(RepoMeta.README_CHARS).endsWith("…");
        assertThat(RepoMeta.readmeParagraph(tmp.resolve("none"))).isNull();
    }

    @Test
    void gitHubIsAskedOnlyForItsOwnUrls() {
        assertThat(RepoMeta.githubSlug("https://github.com/org/orders.git")).isEqualTo("org/orders");
        assertThat(RepoMeta.githubSlug("git@github.com:org/orders.git")).isEqualTo("org/orders");
        assertThat(RepoMeta.githubSlug("https://x-access-token:t@github.com/org/orders")).isEqualTo("org/orders");
        assertThat(RepoMeta.githubSlug("https://gitlab.com/org/orders.git")).isNull();

        AtomicReference<URI> asked = new AtomicReference<>();
        Optional<RepoMeta.Gh> gh = RepoMeta.github("git@github.com:org/orders.git", u -> {
            asked.set(u);
            return "{\"description\": \"Order intake\", \"topics\": [\"orders\", \"kafka\"], \"archived\": true}";
        });
        assertThat(asked.get()).hasToString("https://api.github.com/repos/org/orders");
        assertThat(gh).contains(new RepoMeta.Gh("Order intake", List.of("orders", "kafka"), true));
        assertThat(RepoMeta.github("https://github.com/org/orders", u -> null)).as("no token or a failed call: nothing").isEmpty();
        assertThat(RepoMeta.github("https://github.com/org/orders", u -> "not json")).isEmpty();
        assertThat(RepoMeta.github("https://gitlab.com/org/orders", u -> { throw new AssertionError("not GitHub"); })).isEmpty();
        AtomicReference<URI> ghe = new AtomicReference<>();
        assertThat(RepoMeta.github("git@git.example.org:team/orders.git", u -> null, u -> {
            ghe.set(u);
            return "{\"description\": \"Order intake\"}";
        })).map(RepoMeta.Gh::description).contains("Order intake");
        assertThat(ghe.get()).as("#360: an Enterprise Server's own API").hasToString("https://git.example.org/api/v3/repos/team/orders");
        assertThat(RepoMeta.github("https://acme.ghe.com/team/orders.git", u -> null, u -> { ghe.set(u); return null; })).isEmpty();
        assertThat(ghe.get()).hasToString("https://api.acme.ghe.com/repos/team/orders");
        assertThat(RepoMeta.github("git@git.example.org:team/orders.git", u -> "{}", null)).as("no Enterprise token: not asked").isEmpty();
        assertThat(RepoMeta.enterpriseToken(java.util.Map.of("GH_ENTERPRISE_TOKEN", "e"))).isEqualTo("e");
        assertThat(RepoMeta.token(java.util.Map.of("GITHUB_TOKEN", "a", "LOGAST_REPOS_TOKEN", "b"))).isEqualTo("a");
        assertThat(RepoMeta.token(java.util.Map.of())).isNull();
    }

    /** A name is a folder under .cache/repos and kb/ and every fact's repo: an entry whose name is not an id is left out. */
    @Test
    void aNameThatIsNotAnIdLeavesItsEntryOut() throws IOException {
        Files.writeString(tmp.resolve(FleetRepos.FILE), """
                repos:
                  - url: https://github.com/org/a.git
                    name: Settlement Service
                  - url: https://github.com/org/b.git
                    name: ../elsewhere
                  - url: https://github.com/org/c.git
                    name: ".."
                  - url: https://github.com/org/d.git
                    name: settle_v2.core
                    title: Settlement Service
                """);
        java.io.PrintStream err = System.err;
        java.io.ByteArrayOutputStream said = new java.io.ByteArrayOutputStream();
        List<FleetRepos.Repo> repos;
        try {
            System.setErr(new java.io.PrintStream(said, true, java.nio.charset.StandardCharsets.UTF_8));
            repos = FleetRepos.list(tmp);
        } finally {
            System.setErr(err);
        }
        assertThat(repos).extracting(r -> r.name() + "|" + r.title()).containsExactly("settle_v2.core|Settlement Service");
        assertThat(said.toString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("its name \"Settlement Service\" is not an id", "e.g. name: settlement-service, title: Settlement Service")
                .contains("\"../elsewhere\"", "e.g. name: elsewhere").contains("\"..\"");
    }

    @Test
    void theNodeCarriesWhatEachSourceSaysAndLeavesOutTheRest() throws IOException {
        Files.writeString(tmp.resolve(FleetRepos.FILE), """
                repos:
                  - url: https://github.com/org/orders.git
                    title: Order Service
                    description: "  Takes the shop's orders  "
                    tags: [core]
                  - https://github.com/org/billing.git
                """);
        List<FleetRepos.Repo> repos = FleetRepos.list(tmp);
        assertThat(repos).extracting(FleetRepos.Repo::description).containsExactly("Takes the shop's orders", null);

        Node full = RepoMeta.node(repos.get(0), "From the README.", new RepoMeta.Gh("Order intake", List.of("orders"), true));
        assertThat(full.id()).isEqualTo("repo:orders");
        assertThat(full.attrs()).containsEntry("title", "Order Service").containsEntry("description", "Takes the shop's orders").containsEntry("readme", "From the README.")
                .containsEntry("githubDescription", "Order intake").containsEntry("topics", List.of("orders"))
                .containsEntry("archived", true).containsEntry("tags", List.of("core"));
        Node bare = RepoMeta.node(repos.get(1), null, null);
        assertThat(bare.attrs()).containsOnlyKeys("url");

        Path clone = Files.createDirectories(tmp.resolve("clone"));
        Files.writeString(clone.resolve("README.md"), "Bills customers.\n");
        Path member = tmp.resolve("kb/billing");
        assertThat(RepoMeta.write(member, repos.get(1), clone, "0.0.0", "abc1234", null)).isTrue();
        assertThat(Files.readString(member.resolve(RepoMeta.FILE))).contains("\"repo\":\"billing\"").contains("\"commit\":\"abc1234\"")
                .contains("\"id\":\"repo:billing\"").contains("Bills customers.").contains("README.md");
        assertThat(RepoMeta.write(member, repos.get(1), clone, "0.0.0", "abc1234", null)).as("the same content: not rewritten").isFalse();
    }
}

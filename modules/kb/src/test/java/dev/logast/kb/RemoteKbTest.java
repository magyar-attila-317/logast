package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** #358: a knowledge base read from a GitHub branch: downloaded once, checked lazily, swapped when the branch moved. */
class RemoteKbTest {
    @TempDir
    Path tmp;

    private static final String FACTS = """
            {"header":{"schema":"kb-facts/0","extractor":"export","repo":"orders"}}
            {"node":{"id":"service:orders","kind":"service","attrs":{},"evidence":{"file":"build.gradle"}}}
            """;

    /** A fake GitHub: the branch's commit, and the archive of each commit. */
    static final class FakeGitHub implements RemoteKb.Http {
        String sha = "aaaaaaaaaaaa";
        Map<String, byte[]> archives = new LinkedHashMap<>();
        List<String> asked = new ArrayList<>();
        boolean down;

        @Override
        public RemoteKb.Response get(URI uri, Map<String, String> headers) throws IOException {
            asked.add(uri.getPath() + (headers.containsKey("If-None-Match") ? " if-none-match " + headers.get("If-None-Match") : ""));
            if (down) {
                throw new IOException("network unreachable");
            }
            if (uri.getPath().contains("/commits/")) {
                if (("\"" + sha + "\"").equals(headers.get("If-None-Match"))) {
                    return new RemoteKb.Response(304, new byte[0], Map.of());
                }
                return new RemoteKb.Response(200, sha.getBytes(StandardCharsets.UTF_8), Map.of("etag", "\"" + sha + "\""));
            }
            String commit = uri.getPath().substring(uri.getPath().lastIndexOf('/') + 1);
            byte[] zip = archives.get(commit);
            return zip == null ? new RemoteKb.Response(404, new byte[0], Map.of()) : new RemoteKb.Response(200, zip, Map.of());
        }
    }

    static byte[] zip(String top, Map<String, String> files) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(b)) {
            z.putNextEntry(new ZipEntry(top + "/"));
            for (var e : files.entrySet()) {
                z.putNextEntry(new ZipEntry(top + "/" + e.getKey()));
                z.write(e.getValue().getBytes(StandardCharsets.UTF_8));
            }
        }
        return b.toByteArray();
    }

    /** A clock the test moves. */
    static final class Moving extends Clock {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    /** #361: --refresh 0 asks on every question (a 304 each time); the interval can be shorter or longer than 30 minutes. */
    @Test
    void theIntervalIsTheServersChoice() throws IOException {
        FakeGitHub gh = new FakeGitHub();
        gh.archives.put("aaaaaaaaaaaa", zip("org-fleet-aaaaaaa", Map.of("kb/orders/repo.jsonl", FACTS)));
        Moving clock = new Moving();
        RemoteKb kb = new RemoteKb("github:org/fleet@kb", tmp, gh, clock, new PrintStream(new ByteArrayOutputStream(), true)).every(Duration.ZERO);
        kb.refresh(true);
        gh.asked.clear();
        kb.refresh(false);
        kb.refresh(false);
        assertThat(gh.asked).hasSize(2).allMatch(a -> a.contains("if-none-match"));

        kb.every(Duration.ofMinutes(5));
        gh.asked.clear();
        clock.now = clock.now.plus(Duration.ofMinutes(4));
        kb.refresh(false);
        assertThat(gh.asked).isEmpty();
        clock.now = clock.now.plus(Duration.ofMinutes(2));
        kb.refresh(false);
        assertThat(gh.asked).hasSize(1);
        assertThat(kb.failed()).isFalse();
        gh.down = true;
        kb.refresh(true);
        assertThat(kb.failed()).isTrue();
    }

    @Test
    void theBranchIsDownloadedOnceAndCheckedAtMostEveryHalfHour() throws IOException {
        FakeGitHub gh = new FakeGitHub();
        gh.archives.put("aaaaaaaaaaaa", zip("org-fleet-aaaaaaa", Map.of("kb/orders/repo.jsonl", FACTS, "kb/knowledge.yml", "about: shop\n",
                "repos.yaml", "repos: []\n", "../escape.jsonl", "x")));
        Moving clock = new Moving();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        RemoteKb kb = new RemoteKb("github:org/fleet@kb", tmp, gh, clock, new PrintStream(said, true, StandardCharsets.UTF_8));

        kb.refresh(true);
        assertThat(kb.dir()).isEqualTo(tmp.resolve("org/fleet/kb/kb/kb"));
        assertThat(kb.dir().resolve("orders/repo.jsonl")).hasContent(FACTS.strip());
        assertThat(kb.dir().resolve("knowledge.yml")).isRegularFile();
        assertThat(kb.dir().resolve("repos.yaml")).as("only the kb/ folder").doesNotExist();
        assertThat(tmp.resolve("escape.jsonl")).doesNotExist();
        assertThat(gh.asked).containsExactly("/repos/org/fleet/commits/kb", "/repos/org/fleet/zipball/aaaaaaaaaaaa");
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("github:org/fleet@kb: commit aaaaaaa, 2 file(s) from kb/");
        assertThat(KnowledgeBase.load(KnowledgeBase.factFiles(List.of(kb.dir()))).nodeCount()).isEqualTo(1);

        gh.asked.clear();
        said.reset();
        clock.now = clock.now.plus(Duration.ofMinutes(10));
        kb.refresh(false);
        assertThat(gh.asked).as("checked 10 minutes ago: no request").isEmpty();

        clock.now = clock.now.plus(Duration.ofMinutes(25));
        kb.refresh(false);
        assertThat(gh.asked).as("due: one conditional request, unchanged").containsExactly("/repos/org/fleet/commits/kb if-none-match \"aaaaaaaaaaaa\"");
        assertThat(said.toString(StandardCharsets.UTF_8)).as("a 304 says nothing").isEmpty();
        assertThat(kb.status()).isEqualTo("github:org/fleet@kb: commit aaaaaaa, checked less than a minute ago");

        // the branch moved; this machine had proposed something meanwhile
        Files.writeString(kb.dir().resolve("knowledge.proposed.yml"), "flows: {}\n");
        gh.sha = "bbbbbbbbbbbb";
        gh.archives.put("bbbbbbbbbbbb", zip("org-fleet-bbbbbbb", Map.of("kb/billing/repo.jsonl", FACTS.replace("orders", "billing"))));
        gh.asked.clear();
        clock.now = clock.now.plus(Duration.ofMinutes(31));
        kb.refresh(false);
        assertThat(gh.asked).containsExactly("/repos/org/fleet/commits/kb if-none-match \"aaaaaaaaaaaa\"", "/repos/org/fleet/zipball/bbbbbbbbbbbb");
        assertThat(kb.dir().resolve("orders")).as("the new commit replaces the old copy").doesNotExist();
        assertThat(kb.dir().resolve("billing/repo.jsonl")).isRegularFile();
        assertThat(kb.dir().resolve("knowledge.proposed.yml")).as("this machine's own file is kept").hasContent("flows: {}");
        try (var s = Files.list(tmp.resolve("org/fleet/kb/kb"))) {
            assertThat(s.map(p -> p.getFileName().toString())).containsExactlyInAnyOrder("kb", "state.json");
        }
    }

    @Test
    void offlineTheLastCopyIsUsedAndTheSummarySaysSo() throws IOException {
        FakeGitHub gh = new FakeGitHub();
        gh.archives.put("aaaaaaaaaaaa", zip("t", Map.of("kb/a.jsonl", FACTS)));
        Moving clock = new Moving();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        PrintStream log = new PrintStream(said, true, StandardCharsets.UTF_8);
        new RemoteKb("github:org/fleet@kb", tmp, gh, clock, log).refresh(true);

        gh.down = true;
        clock.now = clock.now.plus(Duration.ofHours(3));
        RemoteKb restarted = new RemoteKb("github:org/fleet@kb", tmp, gh, clock, log);   // a new session, the copy on disk
        restarted.refresh(true);
        restarted.refresh(true);
        assertThat(restarted.dir().resolve("a.jsonl")).isRegularFile();
        assertThat(said.toString(StandardCharsets.UTF_8)).containsOnlyOnce("network unreachable; the last copy is used");
        assertThat(restarted.status()).isEqualTo("github:org/fleet@kb: commit aaaaaaa, checked less than a minute ago; the last check "
                + "failed (network unreachable): these facts may be out of date");
    }

    @Test
    void specsNameOwnerRepoPathAndRef() {
        RemoteKb plain = new RemoteKb("github:org/fleet", tmp, null, Clock.systemUTC(), System.err);
        assertThat(plain.dir()).isEqualTo(tmp.resolve("org/fleet/_default/kb/kb"));
        RemoteKb deep = new RemoteKb("github:org/fleet/data/kb@release/2026", tmp, null, Clock.systemUTC(), System.err);
        assertThat(deep.dir()).isEqualTo(tmp.resolve("org/fleet/release_2026/data_kb/kb"));
        assertThatThrownBy(() -> new RemoteKb("github:org", tmp, null, Clock.systemUTC(), System.err)).hasMessageContaining("<owner>/<repo>");
        assertThatThrownBy(() -> new RemoteKb("github:org/fleet/../x", tmp, null, Clock.systemUTC(), System.err)).hasMessageContaining("may not leave");
        assertThat(new RemoteKb("github:org/fleet@kb", tmp, new FakeGitHub(), Clock.systemUTC(), System.err).status()).contains("not downloaded yet");
    }

    /** #360: an Enterprise host's API, its own cache folder, and an error that says how to get in (or around). */
    @Test
    void anEnterpriseHostIsAskedThroughItsOwnApi() throws IOException {
        assertThat(RemoteKb.apiBase(null)).isEqualTo("https://api.github.com");
        assertThat(RemoteKb.apiBase("git.example.org")).isEqualTo("https://git.example.org/api/v3");
        assertThat(RemoteKb.apiBase("acme.ghe.com")).isEqualTo("https://api.acme.ghe.com");

        FakeGitHub gh = new FakeGitHub();
        gh.archives.put("aaaaaaaaaaaa", zip("t", Map.of("kb/a.jsonl", FACTS)));
        List<URI> hosts = new ArrayList<>();
        RemoteKb.Http viaHost = (u, h) -> {
            hosts.add(u);
            return gh.get(u, h);
        };
        RemoteKb kb = new RemoteKb("github:git.example.org/42-Team/fleet@master", tmp, viaHost, Clock.systemUTC(), System.err);
        kb.refresh(true);
        assertThat(hosts).extracting(URI::toString).containsExactly("https://git.example.org/api/v3/repos/42-Team/fleet/commits/master",
                "https://git.example.org/api/v3/repos/42-Team/fleet/zipball/aaaaaaaaaaaa");
        assertThat(kb.dir()).isEqualTo(tmp.resolve("git.example.org/42-Team/fleet/master/kb/kb"));
        assertThat(kb.dir().resolve("a.jsonl")).isRegularFile();

        ByteArrayOutputStream said = new ByteArrayOutputStream();
        RemoteKb denied = new RemoteKb("github:git.example.org/42-Team/other@master", tmp, (u, h) -> new RemoteKb.Response(401, new byte[0], Map.of()),
                Clock.systemUTC(), new PrintStream(said, true, StandardCharsets.UTF_8));
        denied.refresh(true);
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("git.example.org answered 401 for 42-Team/other@master",
                "GH_ENTERPRISE_TOKEN", "gh auth login --hostname git.example.org", "--kb git@git.example.org:42-Team/other.git#master");
        assertThat(RemoteKb.is("git@git.example.org:42-Team/other.git#master")).isTrue();
        assertThat(RemoteKb.is("https://git.example.org/42-Team/other.git")).isTrue();
        assertThat(RemoteKb.is("/home/me/kb")).isFalse();
    }

    private static String git(Path dir, String... args) throws IOException {
        List<String> a = new ArrayList<>(List.of("-c", "user.name=t", "-c", "user.email=t@example.org", "-c", "init.defaultBranch=main"));
        a.addAll(List.of(args));
        return RemoteKb.git(dir, a);
    }

    /** #360: over plain git (SSH in real life; file:// here): a sparse clone of the folder, updated when the commit moved. */
    /** #363: the colon of an scp-like URL is the URL's, not a :path; .git@ref reads like github:…@ref. */
    @Test
    void anScpLikeUrlKeepsItsColon() {
        assertThat(RemoteKb.gitParts("git@git.example.org:my-org/fleet.git#main")).containsExactly("git@git.example.org:my-org/fleet.git", "main", null);
        assertThat(RemoteKb.gitParts("git@git.example.org:my-org/fleet.git@main")).containsExactly("git@git.example.org:my-org/fleet.git", "main", null);
        assertThat(RemoteKb.gitParts("git@git.example.org:my-org/fleet.git")).containsExactly("git@git.example.org:my-org/fleet.git", null, null);
        assertThat(RemoteKb.gitParts("git@git.example.org:my-org/fleet.git#kb:out/kb")).containsExactly("git@git.example.org:my-org/fleet.git", "kb", "out/kb");
        assertThat(RemoteKb.gitParts("git@git.example.org:my-org/fleet.git:out/kb")).containsExactly("git@git.example.org:my-org/fleet.git", null, "out/kb");
        assertThat(RemoteKb.gitParts("git@ssh.github.com:my-org/fleet.git@kb")).containsExactly("git@ssh.github.com:my-org/fleet.git", "kb", null);
        assertThat(RemoteKb.gitParts("ssh://git@git.example.org:2222/my-org/fleet#kb")).containsExactly("ssh://git@git.example.org:2222/my-org/fleet", "kb", null);
        assertThat(RemoteKb.gitParts("https://git.example.org/my-org/fleet.git@kb")).containsExactly("https://git.example.org/my-org/fleet.git", "kb", null);
        assertThat(RemoteKb.is("https://git.example.org/my-org/fleet.git@kb")).isTrue();
        assertThat(RemoteKb.gitParts("github:org/repo")).isNull();
        RemoteKb k = new RemoteKb("git@git.example.org:my-org/fleet.git@main", tmp, null, null, new Moving(), new PrintStream(new ByteArrayOutputStream(), true));
        assertThat(k.dir()).isEqualTo(tmp.resolve("git/git.example.org_my-org_fleet.git/main/kb/clone/kb"));
    }

    @Test
    void aGitUrlIsKeptAsASparseCloneOfTheFolder() throws IOException {
        Path origin = Files.createDirectories(tmp.resolve("origin"));
        git(origin, "init", "--quiet");
        Files.createDirectories(origin.resolve("kb/orders"));
        Files.writeString(origin.resolve("kb/orders/repo.jsonl"), FACTS);
        Files.writeString(origin.resolve("README.md"), "not the kb\n");
        Files.createDirectories(origin.resolve("services"));
        Files.writeString(origin.resolve("services/big.json"), "{}");
        git(origin, "add", "-A");
        git(origin, "commit", "--quiet", "-m", "one");
        git(origin, "branch", "kb");

        Moving clock = new Moving();
        ByteArrayOutputStream said = new ByteArrayOutputStream();
        String url = "file://" + origin.toAbsolutePath();
        RemoteKb kb = new RemoteKb(url + "#kb", tmp.resolve("cache"), null, RemoteKb::git, clock, new PrintStream(said, true, StandardCharsets.UTF_8));
        kb.refresh(true);
        assertThat(kb.dir().resolve("orders/repo.jsonl")).hasContent(FACTS.strip());
        assertThat(kb.dir().getParent().resolve("services")).as("only kb/ is checked out").doesNotExist();
        assertThat(said.toString(StandardCharsets.UTF_8)).contains(url + "#kb: commit ");
        assertThat(kb.status()).startsWith(url + "#kb: commit ");

        Files.writeString(kb.dir().resolve("knowledge.proposed.yml"), "flows: {}\n");   // this machine's own
        git(origin, "checkout", "--quiet", "kb");
        Files.createDirectories(origin.resolve("kb/billing"));
        Files.writeString(origin.resolve("kb/billing/repo.jsonl"), FACTS.replace("orders", "billing"));
        git(origin, "add", "-A");
        git(origin, "commit", "--quiet", "-m", "two");
        said.reset();
        clock.now = clock.now.plus(Duration.ofMinutes(10));
        kb.refresh(false);
        assertThat(kb.dir().resolve("billing")).as("not due yet").doesNotExist();
        clock.now = clock.now.plus(Duration.ofMinutes(25));
        kb.refresh(false);
        assertThat(kb.dir().resolve("billing/repo.jsonl")).isRegularFile();
        assertThat(kb.dir().resolve("knowledge.proposed.yml")).hasContent("flows: {}");
        clock.now = clock.now.plus(Duration.ofMinutes(31));
        said.reset();
        kb.refresh(false);
        assertThat(said.toString(StandardCharsets.UTF_8)).as("unchanged: nothing said").isEmpty();

        RemoteKb wrong = new RemoteKb(url + "#nope", tmp.resolve("cache"), null, RemoteKb::git, clock, new PrintStream(said, true, StandardCharsets.UTF_8));
        wrong.refresh(true);
        assertThat(wrong.status()).contains("not downloaded yet", "has no nope");
        RemoteKb otherPath = new RemoteKb(url + "#kb:services", tmp.resolve("cache"), null, RemoteKb::git, clock, System.err);
        assertThat(otherPath.dir().getFileName()).hasToString("services");
    }

    @Test
    void kbPathsTakeASpecFromTheOptionsTheEnvironmentAndTheConfig() throws IOException {
        KbPaths.Env env = new KbPaths.Env(Map.of(KbPaths.ENV, "github:org/fleet@kb:" + tmp.resolve("local")), tmp.resolve("home"));
        KbPaths.Resolved fromEnv = KbPaths.resolve(List.of(), env);
        assertThat(fromEnv.remotes()).extracting(RemoteKb::spec).containsExactly("github:org/fleet@kb");
        assertThat(fromEnv.paths()).containsExactly(tmp.resolve("home/.cache/logast/kb/org/fleet/kb/kb/kb"), tmp.resolve("local"));

        KbPaths.Resolved fromOption = KbPaths.resolve(List.of("github:org/fleet@kb"), new KbPaths.Env(Map.of("XDG_CACHE_HOME",
                tmp.resolve("xdg").toString()), tmp.resolve("home")));
        assertThat(fromOption.paths()).containsExactly(tmp.resolve("xdg/logast/kb/org/fleet/kb/kb/kb"));

        KbPaths.Resolved git = KbPaths.resolve(List.of(), new KbPaths.Env(Map.of(KbPaths.ENV,
                "git@git.example.org:team/fleet.git#kb:" + tmp.resolve("local") + ":ssh://git@h.example.org/t/f.git#kb"), tmp.resolve("home")));
        assertThat(git.remotes()).extracting(RemoteKb::spec).containsExactly("git@git.example.org:team/fleet.git#kb", "ssh://git@h.example.org/t/f.git#kb");
        assertThat(git.paths()).contains(tmp.resolve("local"));

        Path config = Files.createDirectories(tmp.resolve("home/.config/logast")).resolve("config.yaml");
        Files.writeString(config, "kb:\n  paths:\n    - github:org/fleet@kb\n");
        assertThat(KbPaths.resolve(List.of(), new KbPaths.Env(Map.of(), tmp.resolve("home"))).remotes()).hasSize(1);
    }
}

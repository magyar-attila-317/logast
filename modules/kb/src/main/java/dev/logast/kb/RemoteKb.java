package dev.logast.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * #358: a knowledge base read from a GitHub branch without a clone: {@code github:<owner>/<repo>[/<path>][@<ref>]}
 * (path default {@code kb}, ref default the repo's default branch). The folder is downloaded as a zipball into
 * {@code ~/.cache/logast/kb/<owner>/<repo>/<ref>/kb/} and read like a local one. Refreshing is lazy: when facts are asked
 * for and the last check is older than {@link #INTERVAL}, one conditional request asks for the ref's commit (a 304
 * costs nothing and says nothing); a new commit is downloaded and swapped in. Offline, the last copy stays.
 * Files the server writes there itself (proposals, review decisions) are kept across updates.
 */
public final class RemoteKb {
    public static final String PREFIX = "github:";
    public static final Duration INTERVAL = Duration.ofMinutes(30);
    static final List<String> LOCAL = List.of("knowledge.proposed.yml", "knowledge.decisions.yml");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** #360: an optional host first (a segment with a dot: GitHub owners have none), then owner, repo, path, ref. */
    private static final Pattern SPEC = Pattern.compile("github:(?:([A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+(?::\\d+)?)/)?([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)((?:/[^@]+)?)(?:@(.+))?");
    private static final Pattern GIT_START = Pattern.compile("(?:git@|ssh://|https?://|git\\+https?://|file://).+");

    /** #360: runs git (stdout returned; a failure throws with what git said). */
    public interface GitRunner {
        String run(Path dir, List<String> args) throws IOException;
    }

    /** An HTTP GET: status, body and response headers (lower-case names). */
    public interface Http {
        Response get(URI uri, Map<String, String> headers) throws IOException;
    }

    public record Response(int status, byte[] body, Map<String, String> headers) {
    }

    private final String spec;
    private final String host;     // null: github.com
    private final String gitUrl;   // #360: set: plain git instead of the GitHub API
    private final GitRunner git;
    private final String owner;
    private final String repo;
    private final String path;
    private final String ref;
    private final Path cache;
    private final Http http;
    private final Clock clock;
    private final PrintStream log;
    private String failure;
    private Duration interval = INTERVAL;

    RemoteKb(String spec, Path cacheRoot, Http http, Clock clock, PrintStream log) {
        this(spec, cacheRoot, http, null, clock, log);
    }

    RemoteKb(String spec, Path cacheRoot, Http http, GitRunner git, Clock clock, PrintStream log) {
        this.spec = spec.strip();
        Matcher m = SPEC.matcher(this.spec);
        String[] g = gitParts(this.spec);
        String p;
        if (m.matches()) {
            this.host = m.group(1) == null || m.group(1).equalsIgnoreCase("github.com") ? null : m.group(1).toLowerCase(java.util.Locale.ROOT);
            this.gitUrl = null;
            this.owner = m.group(2);
            this.repo = m.group(3);
            p = m.group(4);
            this.ref = m.group(5) == null || m.group(5).isBlank() ? null : m.group(5).strip();
        } else if (g != null) {
            this.host = null;
            this.gitUrl = g[0];
            this.owner = null;
            this.repo = null;
            p = g[2] == null ? "" : g[2];
            this.ref = g[1] == null || g[1].isBlank() ? null : g[1].strip();
        } else {
            throw new IllegalArgumentException(spec + ": not github:[<host>/]<owner>/<repo>[/<path>][@<ref>] or a git URL[#<ref>][:<path>]");
        }
        p = p.replaceAll("^/+|/+$", "");
        this.path = p.isEmpty() ? "kb" : p;
        if (path.contains("..")) {
            throw new IllegalArgumentException(spec + ": the path may not leave the repo");
        }
        String refDir = ref == null ? "_default" : ref.replaceAll("[^A-Za-z0-9._-]", "_");
        this.cache = (gitUrl != null ? cacheRoot.resolve("git").resolve(gitUrl.replaceAll("^[a-z+]+://|^git@", "").replaceAll("[^A-Za-z0-9._-]+", "_"))
                : (host == null ? cacheRoot : cacheRoot.resolve(host.replace(':', '_'))).resolve(owner).resolve(repo))
                .resolve(refDir).resolve(path.replace('/', '_'));
        this.http = http;
        this.git = git;
        this.clock = clock;
        this.log = log;
    }

    /**
     * #360, #363: a git URL, then {@code #<ref>} and {@code :<path>}: {url, ref, path} (null parts left out), null when not
     * a git URL. The colon of an scp-like URL ({@code git@host:org/repo.git}) belongs to the URL: a {@code :<path>} is
     * only read after {@code #<ref>} or after {@code .git}. {@code .git@<ref>} (as in {@code github:…@<ref>}) is a ref too.
     */
    static String[] gitParts(String spec) {
        if (!GIT_START.matcher(spec).matches()) {
            return null;
        }
        String url = spec;
        String ref = null;
        String path = null;
        int hash = spec.indexOf('#');
        if (hash >= 0) {
            url = spec.substring(0, hash);
            String rest = spec.substring(hash + 1);
            int colon = rest.indexOf(':');
            ref = colon < 0 ? rest : rest.substring(0, colon);
            path = colon < 0 ? null : rest.substring(colon + 1);
        } else {
            Matcher m = Pattern.compile("(.+?\\.git)(?:@([^/:@]+))?(?::(.+))?").matcher(spec);
            if (m.matches()) {
                url = m.group(1);
                ref = m.group(2);
                path = m.group(3);
            }
        }
        return url.length() > "git@".length() ? new String[]{url, ref, path} : null;
    }

    /** Whether {@code s} names a remote knowledge base. */
    public static boolean is(String s) {
        if (s == null) {
            return false;
        }
        String t = s.strip();
        return t.startsWith(PREFIX) || t.startsWith("git@") || t.startsWith("ssh://") || t.startsWith("git+http") || t.startsWith("file://")
                || (t.startsWith("http") && t.matches("https?://[^#]+\\.git(?:[#:@].*)?"));
    }

    /** A remote knowledge base with the real GitHub API, the user's token and the user cache folder. */
    public static RemoteKb of(String spec, KbPaths.Env env, PrintStream log) {
        Http[] client = new Http[1];   // the token (maybe `gh auth token`) is looked up on the first request, not before
        String[] host = new String[1];
        Http lazy = (uri, headers) -> {
            synchronized (client) {
                if (client[0] == null) {
                    client[0] = github(token(env.env(), host[0]));
                }
            }
            return client[0].get(uri, headers);
        };
        RemoteKb k = new RemoteKb(spec, cacheRoot(env), lazy, RemoteKb::git, Clock.systemUTC(), log);
        host[0] = k.host;
        return k;
    }

    /** {@code $XDG_CACHE_HOME/logast/kb}, else {@code ~/.cache/logast/kb}. */
    static Path cacheRoot(KbPaths.Env env) {
        String xdg = env.env().get("XDG_CACHE_HOME");
        return (xdg != null && !xdg.isBlank() ? Path.of(xdg) : env.home().resolve(".cache")).resolve("logast").resolve("kb");
    }

    /** The folder the facts are read from (it may not exist before the first download). */
    public Path dir() {
        return gitUrl != null ? cache.resolve("clone").resolve(path) : cache.resolve("kb");
    }

    /** #360: the API of the host: api.github.com, {@code api.<name>.ghe.com} (data residency), else {@code https://<host>/api/v3} (Enterprise Server). */
    static String apiBase(String host) {
        if (host == null || host.equals("github.com")) {
            return "https://api.github.com";
        }
        return host.endsWith(".ghe.com") ? "https://api." + host : "https://" + host + "/api/v3";
    }

    /** #361: how long a check holds (zero: every question asks; a 304 costs nothing). */
    public RemoteKb every(Duration interval) {
        this.interval = interval == null || interval.isNegative() ? INTERVAL : interval;
        return this;
    }

    /** Whether the last check failed (the copy, if any, may be out of date). */
    public boolean failed() {
        return failure != null;
    }

    public String spec() {
        return spec;
    }

    /** Checks for a new commit when the last check is older than the interval ({@link #INTERVAL} unless set; or {@code force}); never throws. */
    public synchronized void refresh(boolean force) {
        ObjectNode state = state();
        Instant checked = state.hasNonNull("checkedAt") ? Instant.parse(state.get("checkedAt").asText()) : null;
        Instant now = clock.instant();
        if (!force && checked != null && Files.isDirectory(dir()) && Duration.between(checked, now).compareTo(interval) < 0) {
            return;
        }
        try {
            if (gitUrl != null) {
                refreshGit(state, now);
                return;
            }
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Accept", "application/vnd.github.sha");
            if (state.hasNonNull("etag") && Files.isDirectory(dir())) {
                h.put("If-None-Match", state.get("etag").asText());
            }
            Response head = http.get(URI.create(api("commits/" + enc(ref == null ? "HEAD" : ref))), h);
            if (head.status() == 304) {
                state.put("checkedAt", now.toString());
                save(state);
                failure = null;
                return;
            }
            if (head.status() != 200) {
                throw new IOException((host == null ? "GitHub" : host) + " answered " + head.status() + " for " + owner + "/" + repo
                        + (ref == null ? "" : "@" + ref) + (head.status() == 404 || head.status() == 401 || head.status() == 403
                        ? " (no such repo or ref, or no access: " + (host == null ? "set GH_TOKEN or run `gh auth login`"
                        : "set GH_ENTERPRISE_TOKEN or run `gh auth login --hostname " + host + "`; with SSH only, use the git URL: "
                        + "--kb git@" + host + ":" + owner + "/" + repo + ".git" + (ref == null ? "" : "#" + ref)) + ")" : ""));
            }
            String sha = new String(head.body(), StandardCharsets.UTF_8).strip();
            if (!sha.equals(state.path("sha").asText(null)) || !Files.isDirectory(dir())) {
                Response zip = http.get(URI.create(api("zipball/" + sha)), Map.of("Accept", "application/vnd.github+json"));
                if (zip.status() != 200) {
                    throw new IOException("GitHub answered " + zip.status() + " for the archive of " + owner + "/" + repo + "@" + sha);
                }
                int files = unpack(zip.body());
                log.println("logast mcp: " + spec + ": commit " + abbrev(sha) + ", " + files + " file(s) from " + path + "/");
            }
            state.put("sha", sha);
            state.put("checkedAt", now.toString());
            String etag = head.headers().get("etag");
            if (etag != null) {
                state.put("etag", etag);
            }
            save(state);
            failure = null;
        } catch (IOException | RuntimeException e) {
            String why = e.getMessage() == null ? e.toString() : e.getMessage();
            if (!why.equals(failure)) {
                log.println("logast mcp: " + spec + ": " + why + (Files.isDirectory(dir()) ? "; the last copy is used" : ""));
            }
            failure = why;
            state.put("checkedAt", now.toString());   // not again on every question; the next try after the interval
            save(state);
        }
    }

    /** One line for the summary: which commit is loaded, how old the check is, and a failure when the last one failed. */
    public String status() {
        ObjectNode state = state();
        String sha = state.path("sha").asText(null);
        if (sha == null || !Files.isDirectory(dir())) {
            return spec + ": not downloaded yet" + (failure == null ? "" : " (" + failure + ")");
        }
        String age = state.hasNonNull("checkedAt") ? ago(Duration.between(Instant.parse(state.get("checkedAt").asText()), clock.instant())) : "?";
        return spec + ": commit " + abbrev(sha) + ", checked " + age + " ago" + (failure == null ? "" : "; the last check failed (" + failure
                + "): these facts may be out of date");
    }

    /** The files below {@code <top>/<path>/} of the archive into a new folder, then swapped in; returns how many. */
    int unpack(byte[] zip) throws IOException {
        Files.createDirectories(cache);
        Path fresh = Files.createTempDirectory(cache, ".new-");
        int n = 0;
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                String name = e.getName();
                int slash = name.indexOf('/');   // the archive's top folder: <owner>-<repo>-<sha>/
                String rel = slash < 0 ? "" : name.substring(slash + 1);
                if (e.isDirectory() || !rel.startsWith(path + "/")) {
                    continue;
                }
                Path target = fresh.resolve(rel.substring(path.length() + 1)).normalize();
                if (!target.startsWith(fresh)) {
                    continue;   // an entry that would land outside the folder
                }
                Files.createDirectories(target.getParent());
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                n++;
            }
        } catch (IOException | RuntimeException e) {
            delete(fresh);
            throw e;
        }
        if (n == 0) {
            delete(fresh);
            throw new IOException(owner + "/" + repo + (ref == null ? "" : "@" + ref) + " has no " + path + "/ folder");
        }
        Path old = dir();
        for (String keep : LOCAL) {   // what this machine wrote there itself
            Path f = old.resolve(keep);
            if (Files.isRegularFile(f) && !Files.exists(fresh.resolve(keep))) {
                Files.copy(f, fresh.resolve(keep));
            }
        }
        Path gone = cache.resolve(".old");
        delete(gone);
        if (Files.exists(old)) {
            Files.move(old, gone);
        }
        Files.move(fresh, old);
        delete(gone);
        return n;
    }

    private String api(String rest) {
        return apiBase(host) + "/repos/" + owner + "/" + repo + "/" + rest;
    }

    /**
     * #360: plain git: {@code git ls-remote} says the ref's commit (one short call); the first time a shallow, sparse
     * clone of only {@code <path>/}, later a shallow fetch and reset when the commit moved. Files the server wrote
     * there (proposals, decisions) are untracked and stay.
     */
    private void refreshGit(ObjectNode state, Instant now) throws IOException {
        Path clone = cache.resolve("clone");
        String want = ref == null ? "HEAD" : ref;
        String sha;
        if (want.matches("[0-9a-f]{40}")) {
            sha = want;
        } else {
            String out = git.run(null, List.of("ls-remote", gitUrl, want));
            String line = out.lines().filter(l -> !l.isBlank()).filter(l -> ref == null || l.endsWith("refs/heads/" + ref)
                    || l.endsWith("refs/tags/" + ref) || l.endsWith("refs/tags/" + ref + "^{}") || l.endsWith("\t" + ref)).reduce((a, b) -> b).orElse(null);
            if (line == null) {
                throw new IOException(gitUrl + " has no " + want);
            }
            sha = line.split("\\s+")[0];
        }
        String have = Files.isDirectory(clone.resolve(".git")) ? git.run(clone, List.of("rev-parse", "HEAD")).strip() : null;
        if (have == null) {
            delete(clone);
            Files.createDirectories(cache);
            List<String> args = new java.util.ArrayList<>(List.of("clone", "--quiet", "--depth", "1", "--filter=blob:none", "--sparse"));
            if (ref != null && !ref.matches("[0-9a-f]{40}")) {
                args.addAll(List.of("--branch", ref));
            }
            args.addAll(List.of(gitUrl, clone.toString()));
            git.run(null, args);
            git.run(clone, List.of("sparse-checkout", "set", path));
            have = git.run(clone, List.of("rev-parse", "HEAD")).strip();
            log.println("logast mcp: " + spec + ": commit " + abbrev(have) + " (" + path + "/)");
        } else if (!have.equals(sha)) {
            git.run(clone, List.of("fetch", "--quiet", "--depth", "1", "origin", want.matches("[0-9a-f]{40}") ? sha : want));
            git.run(clone, List.of("reset", "--quiet", "--hard", "FETCH_HEAD"));
            have = git.run(clone, List.of("rev-parse", "HEAD")).strip();
            log.println("logast mcp: " + spec + ": commit " + abbrev(have) + " (" + path + "/)");
        }
        if (!Files.isDirectory(dir())) {
            throw new IOException(gitUrl + (ref == null ? "" : "#" + ref) + " has no " + path + "/ folder");
        }
        state.put("sha", have);
        state.put("checkedAt", now.toString());
        save(state);
        failure = null;
    }

    /** git with no prompt (a passphrase or password it would ask for fails instead: stdin is the MCP protocol). */
    static String git(Path dir, List<String> args) throws IOException {
        List<String> cmd = new java.util.ArrayList<>(List.of(Tools.find("git")));
        if (dir != null) {
            cmd.addAll(List.of("-C", dir.toString()));
        }
        cmd.addAll(args);
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectInput(ProcessBuilder.Redirect.from(new java.io.File(
                System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win") ? "NUL" : "/dev/null")));
        pb.environment().put("PATH", Tools.path());   // #361: git's helpers (credential-osxkeychain, gh, git-lfs) too
        pb.environment().put("GIT_TERMINAL_PROMPT", "0");
        pb.environment().putIfAbsent("GIT_SSH_COMMAND", "ssh -o BatchMode=yes");
        Path err = Files.createTempFile("logast-git", ".err");
        pb.redirectError(err.toFile());
        try {
            Process p = pb.start();
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("git " + args.getFirst() + " took longer than 2 minutes");
            }
            if (p.exitValue() != 0) {
                String said = Files.readString(err).lines().filter(l -> !l.isBlank() && !l.startsWith("warning:")).findFirst().orElse("");
                throw new IOException("git " + args.getFirst() + " failed: " + said);
            }
            return new String(out, StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        } finally {
            Files.deleteIfExists(err);
        }
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20").replace("%2F", "/");
    }

    private static String abbrev(String sha) {
        return sha.length() > 7 ? sha.substring(0, 7) : sha;
    }

    private static String ago(Duration d) {
        long m = Math.max(0, d.toMinutes());
        return m < 1 ? "less than a minute" : m < 120 ? m + " min" : m < 48 * 60 ? (m / 60) + " h" : (m / 60 / 24) + " days";
    }

    private Path stateFile() {
        return cache.resolve("state.json");
    }

    private ObjectNode state() {
        try {
            if (Files.isRegularFile(stateFile())) {
                JsonNode n = JSON.readTree(stateFile().toFile());
                if (n instanceof ObjectNode o) {
                    return o;
                }
            }
        } catch (IOException e) {
            // unreadable: as if never checked
        }
        return JSON.createObjectNode();
    }

    private void save(ObjectNode state) {
        try {
            Files.createDirectories(cache);
            Files.writeString(stateFile(), JSON.writeValueAsString(state), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void delete(Path dir) throws IOException {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> s = Files.walk(dir)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }

    /** The token: GH_TOKEN, else GITHUB_TOKEN, else what {@code gh auth token} prints; null without any. */
    static String token(Map<String, String> env) {
        return token(env, null);
    }

    /** #360: for an Enterprise host: GH_ENTERPRISE_TOKEN, GITHUB_ENTERPRISE_TOKEN, then {@code gh auth token --hostname <host>}. */
    static String token(Map<String, String> env, String host) {
        List<String> vars = host == null ? List.of("GH_TOKEN", "GITHUB_TOKEN") : List.of("GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN");
        for (String k : vars) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        try {
            List<String> cmd = new java.util.ArrayList<>(List.of(Tools.find("gh"), "auth", "token"));
            if (host != null) {
                cmd.addAll(List.of("--hostname", host));
            }
            Process p = new ProcessBuilder(cmd).redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            return p.exitValue() == 0 && !out.isEmpty() ? out : null;
        } catch (IOException e) {
            return null;   // no gh
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** The GitHub API over java.net.http, with the token when there is one; redirects (the archive's) followed. */
    static Http github(String token) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
        return (uri, headers) -> {
            HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).header("User-Agent", "logast")
                    .header("X-GitHub-Api-Version", "2022-11-28");
            headers.forEach(b::header);
            if (token != null) {
                b.header("Authorization", "Bearer " + token);
            }
            try {
                HttpResponse<byte[]> r = client.send(b.GET().build(), HttpResponse.BodyHandlers.ofByteArray());
                Map<String, String> h = new LinkedHashMap<>();
                r.headers().map().forEach((k, v) -> h.put(k.toLowerCase(java.util.Locale.ROOT), v.isEmpty() ? "" : v.getFirst()));
                return new Response(r.statusCode(), r.body(), h);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
        };
    }
}

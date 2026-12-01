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
    private static final Pattern SPEC = Pattern.compile("github:([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)((?:/[^@]+)?)(?:@(.+))?");

    /** An HTTP GET: status, body and response headers (lower-case names). */
    public interface Http {
        Response get(URI uri, Map<String, String> headers) throws IOException;
    }

    public record Response(int status, byte[] body, Map<String, String> headers) {
    }

    private final String spec;
    private final String owner;
    private final String repo;
    private final String path;
    private final String ref;
    private final Path cache;
    private final Http http;
    private final Clock clock;
    private final PrintStream log;
    private String failure;

    RemoteKb(String spec, Path cacheRoot, Http http, Clock clock, PrintStream log) {
        Matcher m = SPEC.matcher(spec.strip());
        if (!m.matches()) {
            throw new IllegalArgumentException(spec + ": not github:<owner>/<repo>[/<path>][@<ref>]");
        }
        this.spec = spec.strip();
        this.owner = m.group(1);
        this.repo = m.group(2);
        String p = m.group(3).replaceAll("^/+|/+$", "");
        this.path = p.isEmpty() ? "kb" : p;
        this.ref = m.group(4) == null || m.group(4).isBlank() ? null : m.group(4).strip();
        if (path.contains("..")) {
            throw new IllegalArgumentException(spec + ": the path may not leave the repo");
        }
        this.cache = cacheRoot.resolve(owner).resolve(repo).resolve(ref == null ? "_default" : ref.replaceAll("[^A-Za-z0-9._-]", "_"))
                .resolve(path.replace('/', '_'));
        this.http = http;
        this.clock = clock;
        this.log = log;
    }

    /** Whether {@code s} names a remote knowledge base. */
    public static boolean is(String s) {
        return s != null && s.strip().startsWith(PREFIX);
    }

    /** A remote knowledge base with the real GitHub API, the user's token and the user cache folder. */
    public static RemoteKb of(String spec, KbPaths.Env env, PrintStream log) {
        Http[] client = new Http[1];   // the token (maybe `gh auth token`) is looked up on the first request, not before
        Http lazy = (uri, headers) -> {
            synchronized (client) {
                if (client[0] == null) {
                    client[0] = github(token(env.env()));
                }
            }
            return client[0].get(uri, headers);
        };
        return new RemoteKb(spec, cacheRoot(env), lazy, Clock.systemUTC(), log);
    }

    /** {@code $XDG_CACHE_HOME/logast/kb}, else {@code ~/.cache/logast/kb}. */
    static Path cacheRoot(KbPaths.Env env) {
        String xdg = env.env().get("XDG_CACHE_HOME");
        return (xdg != null && !xdg.isBlank() ? Path.of(xdg) : env.home().resolve(".cache")).resolve("logast").resolve("kb");
    }

    /** The folder the facts are read from (it may not exist before the first download). */
    public Path dir() {
        return cache.resolve("kb");
    }

    public String spec() {
        return spec;
    }

    /** Checks for a new commit when the last check is older than {@link #INTERVAL} (or {@code force}); never throws. */
    public synchronized void refresh(boolean force) {
        ObjectNode state = state();
        Instant checked = state.hasNonNull("checkedAt") ? Instant.parse(state.get("checkedAt").asText()) : null;
        Instant now = clock.instant();
        if (!force && checked != null && Files.isDirectory(dir()) && Duration.between(checked, now).compareTo(INTERVAL) < 0) {
            return;
        }
        try {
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
                throw new IOException("GitHub answered " + head.status() + " for " + owner + "/" + repo + (ref == null ? "" : "@" + ref)
                        + (head.status() == 404 || head.status() == 401 ? " (no such repo or ref, or no access: set GH_TOKEN or `gh auth login`)" : ""));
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
        return "https://api.github.com/repos/" + owner + "/" + repo + "/" + rest;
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
        for (String k : List.of("GH_TOKEN", "GITHUB_TOKEN")) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) {
                return v.strip();
            }
        }
        try {
            Process p = new ProcessBuilder("gh", "auth", "token").redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD).start();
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

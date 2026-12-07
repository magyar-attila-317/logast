package dev.logast.fleet;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.logast.facts.Evidence;
import dev.logast.facts.FactWriter;
import dev.logast.facts.Header;
import dev.logast.facts.Node;
import dev.logast.facts.Secrets;

import java.io.IOException;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #356: what describes a fleet member, as one {@code repo:<name>} node in {@code kb/<member>/repo-meta.jsonl}: the
 * team's {@code title:} and {@code description:} from repos.yaml, the first prose paragraph of the repo's README, and, for a repo on
 * github.com with a token at hand, GitHub's description, topics and whether it is archived. Nothing is guessed: a
 * source that says nothing is left out.
 */
public final class RepoMeta {
    public static final String KIND = "repo";
    public static final String FILE = "repo-meta.jsonl";
    static final int README_CHARS = 300;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern GITHUB = Pattern.compile("^(?:https://(?:[^@/]+@)?github\\.com/|git@github\\.com:|ssh://git@github\\.com/)"
            + "([^/]+)/([^/]+?)(?:\\.git)?/?$");
    /** #360: any host (an Enterprise Server's, a *.ghe.com) in the same URL forms. */
    private static final Pattern HOSTED = Pattern.compile("^(?:https://(?:[^@/]+@)?|ssh://git@|git@)([^/:@]+)[:/]([^/]+)/([^/]+?)(?:\\.git)?/?$");

    /** What GitHub says of a repo. */
    public record Gh(String description, List<String> topics, boolean archived) {
    }

    private RepoMeta() {
    }

    /** The first prose paragraph of the README (headings, badges, images, HTML and front matter skipped), clipped; null when none. */
    public static String readmeParagraph(Path clone) {
        for (String name : List.of("README.md", "readme.md", "README.adoc", "README.rst", "README.txt", "README")) {
            Path f = clone.resolve(name);
            if (Files.isRegularFile(f)) {
                try {
                    return paragraph(Files.readAllLines(f, StandardCharsets.UTF_8));
                } catch (IOException | UncheckedIOException e) {
                    return null;   // not UTF-8 or unreadable: says nothing
                }
            }
        }
        return null;
    }

    static String paragraph(List<String> lines) {
        List<String> para = new ArrayList<>();
        boolean frontMatter = !lines.isEmpty() && lines.getFirst().strip().equals("---");
        boolean fence = false;
        for (int i = frontMatter ? 1 : 0; i < lines.size(); i++) {
            String l = lines.get(i).strip();
            if (frontMatter) {
                frontMatter = !l.equals("---");
                continue;
            }
            if (l.startsWith("```") || l.startsWith("~~~")) {
                fence = !fence;
                if (!para.isEmpty()) {
                    break;
                }
                continue;
            }
            boolean skip = fence || l.startsWith("#") || l.startsWith("=") || l.startsWith("<") || l.startsWith("![")
                    || l.startsWith("[![") || l.startsWith(":") || l.startsWith("|") || l.matches("[-=*_~^]{3,}")
                    || l.startsWith("[//]") || l.startsWith(".. ");
            if (l.isEmpty() || skip) {
                if (!para.isEmpty()) {
                    break;
                }
                continue;
            }
            if (i + 1 < lines.size() && lines.get(i + 1).strip().matches("[=\\-~^]{3,}") && para.isEmpty()) {
                i++;   // a setext / reStructuredText title, underlined
                continue;
            }
            para.add(l);
        }
        if (para.isEmpty()) {
            return null;
        }
        String text = String.join(" ", para).replaceAll("\\s+", " ").strip();
        return text.length() <= README_CHARS ? text : text.substring(0, README_CHARS - 1).strip() + "…";
    }

    /** {@code owner/name} of a github.com URL, else null. */
    static String githubSlug(String url) {
        Matcher m = GITHUB.matcher(url.strip());
        return m.matches() ? m.group(1) + "/" + m.group(2) : null;
    }

    /**
     * What GitHub says of the repo at {@code url}: empty when the URL is not on github.com or the lookup gave nothing.
     * {@code fetch} returns the API's JSON for a URI, or null.
     */
    public static Optional<Gh> github(String url, Function<URI, String> fetch) {
        return github(url, fetch, null);
    }

    /**
     * #360: {@code enterprise} (a fetch with an Enterprise token; null: none) also asks the repo's own host, as an
     * Enterprise Server ({@code https://<host>/api/v3}) or a {@code *.ghe.com} ({@code https://api.<host>}).
     */
    public static Optional<Gh> github(String url, Function<URI, String> fetch, Function<URI, String> enterprise) {
        String slug = githubSlug(url);
        String api = slug == null ? null : "https://api.github.com/repos/" + slug;
        Function<URI, String> f = fetch;
        if (slug == null && enterprise != null) {
            Matcher m = HOSTED.matcher(url.strip());
            if (m.matches()) {
                String host = m.group(1).toLowerCase(java.util.Locale.ROOT);
                api = (host.endsWith(".ghe.com") ? "https://api." + host : "https://" + host + "/api/v3") + "/repos/" + m.group(2) + "/" + m.group(3);
                f = enterprise;
            }
        }
        if (api == null) {
            return Optional.empty();
        }
        try {
            String body = f.apply(URI.create(api));
            if (body == null) {
                return Optional.empty();
            }
            JsonNode n = JSON.readTree(body);
            List<String> topics = new ArrayList<>();
            n.path("topics").forEach(t -> topics.add(t.asText()));
            String d = n.path("description").isTextual() ? n.path("description").asText().strip() : null;
            return Optional.of(new Gh(d == null || d.isEmpty() ? null : d, topics, n.path("archived").asBoolean(false)));
        } catch (IOException | RuntimeException e) {
            return Optional.empty();
        }
    }

    /** The GitHub API fetch with this token (null when none: nothing is fetched). Any failure gives null. */
    public static Function<URI, String> githubFetch(String token) {
        if (token == null || token.isBlank()) {
            return u -> null;
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        return u -> {
            try {
                HttpResponse<String> r = http.send(HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(10))
                        .header("Accept", "application/vnd.github+json").header("Authorization", "Bearer " + token)
                        .header("User-Agent", "logast").GET().build(), HttpResponse.BodyHandlers.ofString());
                return r.statusCode() == 200 ? r.body() : null;
            } catch (IOException e) {
                return null;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        };
    }

    /** The token the GitHub lookup uses: GH_TOKEN, else GITHUB_TOKEN, else LOGAST_REPOS_TOKEN; null when none is set. */
    /** #360: the Enterprise token: GH_ENTERPRISE_TOKEN, else GITHUB_ENTERPRISE_TOKEN; null when none. */
    public static String enterpriseToken(Map<String, String> env) {
        for (String k : List.of("GH_ENTERPRISE_TOKEN", "GITHUB_ENTERPRISE_TOKEN")) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    public static String token(Map<String, String> env) {
        for (String k : List.of("GH_TOKEN", "GITHUB_TOKEN", "LOGAST_REPOS_TOKEN")) {
            String v = env.get(k);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    /** The {@code repo:<name>} node; absent values are left out. */
    public static Node node(FleetRepos.Repo r, String readme, Gh gh) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("url", r.url());
        if (r.branch() != null) {
            attrs.put("branch", r.branch());
        }
        if (!r.tags().isEmpty()) {
            attrs.put("tags", r.tags());
        }
        if (r.title() != null) {
            attrs.put("title", Secrets.clean("title", r.title()));
        }
        if (r.description() != null) {
            attrs.put("description", Secrets.clean("description", r.description()));
        }
        if (readme != null) {
            attrs.put("readme", Secrets.clean("readme", readme));
        }
        if (gh != null) {
            if (gh.description() != null) {
                attrs.put("githubDescription", Secrets.clean("description", gh.description()));
            }
            if (!gh.topics().isEmpty()) {
                attrs.put("topics", gh.topics());
            }
            if (gh.archived()) {
                attrs.put("archived", true);
            }
        }
        return Node.of(KIND, r.name(), attrs, Evidence.at(readme != null ? "README.md" : ".", null));
    }

    /**
     * Writes {@code <memberDir>/repo-meta.jsonl} for {@code r} when its content changed; returns whether it wrote.
     * {@code commit} is the clone's, so the node cites {@code repo@commit} like the member's other facts.
     */
    public static boolean write(Path memberDir, FleetRepos.Repo r, Path clone, String version, String commit, Gh gh) {
        String readme = clone == null ? null : readmeParagraph(clone);
        StringWriter sw = new StringWriter();
        try (FactWriter fw = new FactWriter(sw, Header.of("fleet", version, r.name(), commit))) {
            fw.node(node(r, readme, gh));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        try {
            Path f = memberDir.resolve(FILE);
            if (Files.isRegularFile(f) && Files.readString(f, StandardCharsets.UTF_8).equals(sw.toString())) {
                return false;
            }
            Files.createDirectories(memberDir);
            Files.writeString(f, sw.toString(), StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

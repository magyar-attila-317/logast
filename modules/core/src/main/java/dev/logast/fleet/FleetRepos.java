package dev.logast.fleet;

import dev.logast.Git;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * #147: a fleet kept in a git repo lists its members by URL in {@code repos.yaml}; each is a shallow clone in
 * {@code <fleet>/.cache/repos/<name>}, updated to the newest commit of its branch before a refresh, and scanned as an
 * added member (read-only, #132).
 */
public final class FleetRepos {
    public static final String FILE = "repos.yaml";
    public static final String CACHE = ".cache/repos";
    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /**
     * @param branch null: the repo's default branch
     * @param rows    #216: tables whose rows its Flyway migrations seed and that become facts ({@code schema.table})
     * @param deploys #350: what it deploys ({@code deploy:}) and the paths to leave out ({@code ignore:}); #351 with the
     *                fleet's {@code defaults:} that match it
     * @param tags    #351: labels a {@code defaults:} entry can match ({@code tags:})
     */
    public record Repo(String name, String url, String branch, List<String> rows, dev.logast.export.Deploys deploys, List<String> tags) {
        public Repo(String name, String url, String branch, List<String> rows, dev.logast.export.Deploys deploys) {
            this(name, url, branch, rows, deploys, List.of());
        }

        public Repo(String name, String url, String branch) {
            this(name, url, branch, List.of());
        }

        public Repo(String name, String url, String branch, List<String> rows) {
            this(name, url, branch, rows, dev.logast.export.Deploys.NONE);
        }

        public Repo {
            rows = rows == null ? List.of() : List.copyOf(rows);
            deploys = deploys == null ? dev.logast.export.Deploys.NONE : deploys;
            tags = tags == null ? List.of() : List.copyOf(tags);
        }
    }

    private FleetRepos() {
    }

    /** The fleet's name as repos.yaml states it ({@code fleet: <name>}), else null. */
    public static String fleetName(Path fleet) {
        JsonNode n = read(fleet);
        String name = n == null ? "" : n.path("fleet").asText("").strip();
        return name.isEmpty() ? null : name;
    }

    /** The repos of repos.yaml; empty without the file. An entry is a URL, or {url, name?, branch?, rows?, deploy?, ignore?}. */
    public static List<Repo> list(Path fleet) {
        JsonNode n = read(fleet);
        List<Repo> out = new ArrayList<>();
        if (n == null) {
            return out;
        }
        List<Default> defaults = new ArrayList<>();   // #351: one declaration for many repos
        for (JsonNode d : n.path("defaults")) {
            List<String> problems = new ArrayList<>();
            List<String> tags = new ArrayList<>();
            JsonNode t = d.path("match").path("tag");
            if (t.isTextual()) {
                tags.add(t.asText());
            }
            d.path("match").path("tags").forEach(x -> tags.add(x.asText()));
            String pattern = d.path("match").path("name").asText(null);
            if (pattern == null && tags.isEmpty()) {
                System.err.println("repos.yaml defaults: an entry without match: name or tag is left out (it would match every repo)");
                continue;
            }
            defaults.add(new Default(pattern == null ? null : dev.logast.export.Deploys.glob(pattern, false), tags,
                    dev.logast.export.Deploys.parse(d, problems)));
            problems.forEach(p -> System.err.println("repos.yaml defaults: " + p));
        }
        for (JsonNode e : n.path("repos")) {
            String url = e.isTextual() ? e.asText() : e.path("url").asText("");
            if (url.isBlank()) {
                continue;
            }
            String name = e.isObject() && e.hasNonNull("name") ? e.get("name").asText() : nameOf(url);
            String branch = e.isObject() && e.hasNonNull("branch") ? e.get("branch").asText() : null;
            List<String> rows = new ArrayList<>();
            JsonNode r = e.path("rows");
            if (r.isTextual()) {
                for (String t : r.asText().split(",")) {
                    if (!t.isBlank()) {
                        rows.add(t.strip());
                    }
                }
            } else {
                r.forEach(t -> rows.add(t.asText().strip()));
            }
            List<String> problems = new ArrayList<>();
            dev.logast.export.Deploys deploys = e.isObject() ? dev.logast.export.Deploys.parse(e, problems) : dev.logast.export.Deploys.NONE;
            problems.forEach(p -> System.err.println("repos.yaml " + name + ": " + p));
            List<String> tags = new ArrayList<>();
            if (e.path("tags").isTextual()) {
                tags.add(e.path("tags").asText());
            }
            e.path("tags").forEach(x -> tags.add(x.asText()));
            for (Default d : defaults) {
                if (d.matches(name, tags)) {
                    deploys = deploys.over(d.deploys());
                }
            }
            out.add(new Repo(name, url.strip(), branch, rows, deploys, tags));
        }
        return out;
    }

    /** #351: a {@code defaults:} entry: repos whose name matches {@code name} (a glob) and that carry every one of {@code tags}. */
    private record Default(java.util.regex.Pattern name, List<String> tags, dev.logast.export.Deploys deploys) {
        boolean matches(String repo, List<String> repoTags) {
            return (name == null || name.matcher(repo).matches()) && repoTags.containsAll(tags);
        }
    }

    private static JsonNode read(Path fleet) {
        Path f = fleet.resolve(FILE);
        if (!Files.isRegularFile(f)) {
            return null;
        }
        try {
            return YAML.readTree(Files.readString(f));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + f + ": " + e.getMessage(), e);
        }
    }

    /** {@code git@github.com:org/payments.git}, {@code https://github.com/org/payments} → payments. */
    static String nameOf(String url) {
        String s = url.strip().replaceAll("/+$", "");
        s = s.substring(Math.max(s.lastIndexOf('/'), s.lastIndexOf(':')) + 1);
        return s.endsWith(".git") ? s.substring(0, s.length() - 4) : s;
    }

    /**
     * The repo's clone, brought to the newest commit of its branch: a shallow clone the first time, then a shallow fetch
     * and a hard reset (the clone is logast's: nothing in it is kept). Throws with git's message when git fails.
     */
    public static Path sync(Path fleet, Repo repo) {
        Path dir = fleet.resolve(CACHE).resolve(repo.name());
        try {
            if (Files.isDirectory(dir.resolve(".git"))) {
                Git.must(dir, "fetch", "--quiet", "--depth", "1", "origin", repo.branch() != null ? repo.branch() : "HEAD");
                Git.must(dir, "reset", "--quiet", "--hard", "FETCH_HEAD");
                Git.must(dir, "clean", "--quiet", "-ffdx");
            } else {
                Files.createDirectories(dir.getParent());
                List<String> clone = new ArrayList<>(List.of("clone", "--quiet", "--depth", "1"));
                if (repo.branch() != null) {
                    clone.addAll(List.of("--branch", repo.branch()));
                }
                clone.addAll(List.of(repo.url(), dir.toString()));
                Git.must(dir.getParent(), clone.toArray(String[]::new));
            }
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The repos.yaml {@code fleet init} writes. */
    public static String template(String name) {
        return """
                # The members of fleet %s, by repo URL. `logast fleet . --refresh` (and the workflow) clones each one
                # (shallow, newest commit) into .cache/repos/<name> and scans it read-only: nothing is written into the repos.
                #   - a URL: https://github.com/your-org/payments, git@github.com:your-org/payments.git
                #   - or an entry with a name (default: the repo's name) and a branch (default: the repo's default branch):
                #       - url: git@github.com:your-org/orders.git
                #         name: orders
                #         branch: develop
                #   - what a repo deploys, when its workflows don't show it (docs/fleet.md#what-a-repo-deploys):
                #         deploy:
                #           - helmfile: helmfile.yaml
                #             envs: [prod, ppe]
                #         ignore: ["docs/**"]
                fleet: %s
                repos:
                #  - https://github.com/your-org/payments
                #  - git@github.com:your-org/orders.git
                """.formatted(name, name);
    }
}

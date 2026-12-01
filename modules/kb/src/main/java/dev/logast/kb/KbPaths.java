package dev.logast.kb;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.util.Map;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * #156: where {@code logast mcp} finds facts: {@code --kb} options, else {@code LOGAST_KB} (paths separated like
 * {@code PATH}), else {@code kb.paths} in the user config ({@code ~/.config/logast/config.yaml}). An entry
 * {@code github:<owner>/<repo>[/<path>][@<ref>]} is a knowledge base on GitHub (#358): its local copy's folder is the path,
 * and {@link Resolved#remotes()} keeps it up to date.
 */
public final class KbPaths {
    public static final String ENV = "LOGAST_KB";

    private KbPaths() {
    }

    public record Resolved(List<Path> paths, String source, List<RemoteKb> remotes) {
        public Resolved(List<Path> paths, String source) {
            this(paths, source, List.of());
        }

        /** #358: brings every remote knowledge base up to date when due ({@code force}: now); never throws. */
        public void refresh(boolean force) {
            remotes.forEach(r -> r.refresh(force));
        }
    }

    /**
     * What resolution reads: the environment and the home folder. {@code logast.home} (a system property) isolates
     * tests from the real home, as logast's fleet commands do.
     */
    public record Env(Map<String, String> env, Path home) {
        public static Env current() {
            String isolated = System.getProperty("logast.home");
            return isolated != null ? new Env(Map.of(), Path.of(isolated)) : new Env(System.getenv(), Path.of(System.getProperty("user.home")));
        }

        /** The user config: {@code $XDG_CONFIG_HOME/logast/config.yaml}, else {@code ~/.config/logast/config.yaml}. */
        public Path configFile() {
            String xdg = env.get("XDG_CONFIG_HOME");
            Path base = xdg != null && !xdg.isBlank() ? Path.of(xdg) : home.resolve(".config");
            return base.resolve("logast").resolve("config.yaml");
        }
    }

    public static Resolved resolve(List<?> options, Env env) {
        return resolve(options, env, System.err);
    }

    /** {@code options}: paths or remote specs (Path or String); {@code log}: where a remote's downloads are said. */
    public static Resolved resolve(List<?> options, Env env, java.io.PrintStream log) {
        Raw r = raw(options, env);
        List<Path> paths = new ArrayList<>();
        List<RemoteKb> remotes = new ArrayList<>();
        for (String s : r.items()) {
            if (RemoteKb.is(s)) {   // #358, #360: kept as a string: a Path would fold the // of ssh://
                RemoteKb k = RemoteKb.of(s.strip(), env, log);
                remotes.add(k);
                paths.add(k.dir());
            } else {
                paths.add(expand(env, s));
            }
        }
        return new Resolved(paths, r.source(), remotes);
    }

    private record Raw(List<String> items, String source) {
    }

    private static Raw raw(List<?> options, Env env) {
        if (options != null && !options.isEmpty()) {
            return new Raw(options.stream().map(Object::toString).toList(), "--kb");
        }
        String e = env.env().get(ENV);
        if (e != null && !e.isBlank()) {
            List<String> out = new ArrayList<>();
            String[] parts = e.split(File.pathSeparator);
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                // #358, #360: a remote (github:…, git@host:…, ssh://…, a ref's #, a :path) has colons of its own: what follows
                // belongs to it until a local path (/… or ~…) starts
                if (File.pathSeparator.equals(":") && startsRemote(part.strip())) {
                    while (i + 1 < parts.length && (parts[i + 1].startsWith("//") || !(parts[i + 1].startsWith("/") || parts[i + 1].startsWith("~")))) {
                        part = part + ":" + parts[++i];
                    }
                }
                if (!part.isBlank()) {
                    out.add(part);
                }
            }
            return new Raw(out, ENV);
        }
        Path config = env.configFile();
        if (Files.isRegularFile(config)) {
            try {
                JsonNode paths = new ObjectMapper(new YAMLFactory()).readTree(config.toFile()).path("kb").path("paths");
                List<String> out = new ArrayList<>();
                if (paths.isArray()) {
                    paths.forEach(p -> out.add(p.asText()));
                } else if (!paths.asText("").isBlank()) {
                    out.add(paths.asText());
                }
                if (!out.isEmpty()) {
                    return new Raw(out, "kb.paths in " + config);
                }
            } catch (IOException ex) {
                return new Raw(List.of(), "unreadable " + config + ": " + ex.getMessage());
            }
        }
        return new Raw(List.of(), "none");
    }

    private static boolean startsRemote(String part) {
        return part.equals("github") || part.startsWith("git@") || List.of("ssh", "http", "https", "file", "git+https", "git+http").contains(part);
    }

    private static Path expand(Env env, String path) {
        String p = path.strip();
        return (p.equals("~") || p.startsWith("~/") ? env.home().resolve(p.equals("~") ? "" : p.substring(2)) : Path.of(p))
                .toAbsolutePath().normalize();
    }
}

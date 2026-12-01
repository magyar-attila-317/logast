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

    /** {@code options}: paths or {@code github:} specs (Path or String); {@code log}: where a remote's downloads are said. */
    public static Resolved resolve(List<?> options, Env env, java.io.PrintStream log) {
        Resolved r = local(options, env);
        List<Path> paths = new ArrayList<>();
        List<RemoteKb> remotes = new ArrayList<>();
        for (Path p : r.paths()) {
            String s = p.toString();
            int at = s.indexOf(RemoteKb.PREFIX);
            if (at >= 0) {   // expand made it absolute: the spec is what follows the folder it was resolved against
                RemoteKb k = RemoteKb.of(s.substring(at), env, log);
                remotes.add(k);
                paths.add(k.dir());
            } else {
                paths.add(p);
            }
        }
        return new Resolved(paths, r.source(), remotes);
    }

    private static Resolved local(List<?> options, Env env) {
        if (options != null && !options.isEmpty()) {
            return new Resolved(options.stream().map(p -> expand(env, p.toString())).toList(), "--kb");
        }
        String e = env.env().get(ENV);
        if (e != null && !e.isBlank()) {
            List<Path> out = new ArrayList<>();
            String[] parts = e.split(File.pathSeparator);
            for (int i = 0; i < parts.length; i++) {
                String part = parts[i];
                if (File.pathSeparator.equals(":") && part.strip().equals("github") && i + 1 < parts.length) {
                    part = part + ":" + parts[++i];   // #358: github:owner/repo, split at its own colon
                }
                if (!part.isBlank()) {
                    out.add(expand(env, part));
                }
            }
            return new Resolved(out, ENV);
        }
        Path config = env.configFile();
        if (Files.isRegularFile(config)) {
            try {
                JsonNode paths = new ObjectMapper(new YAMLFactory()).readTree(config.toFile()).path("kb").path("paths");
                List<Path> out = new ArrayList<>();
                if (paths.isArray()) {
                    paths.forEach(p -> out.add(expand(env, p.asText())));
                } else if (!paths.asText("").isBlank()) {
                    out.add(expand(env, paths.asText()));
                }
                if (!out.isEmpty()) {
                    return new Resolved(out, "kb.paths in " + config);
                }
            } catch (IOException ex) {
                return new Resolved(List.of(), "unreadable " + config + ": " + ex.getMessage());
            }
        }
        return new Resolved(List.of(), "none");
    }

    private static Path expand(Env env, String path) {
        String p = path.strip();
        if (RemoteKb.is(p)) {
            return Path.of(p);   // kept as written: resolve() turns it into its local copy
        }
        return (p.equals("~") || p.startsWith("~/") ? env.home().resolve(p.equals("~") ? "" : p.substring(2)) : Path.of(p))
                .toAbsolutePath().normalize();
    }
}

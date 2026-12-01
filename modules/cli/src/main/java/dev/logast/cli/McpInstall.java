package dev.logast.cli;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * #359: {@code logast mcp config --install <client|file> [--scope global|local]}: the server entry written into the
 * client's own configuration. A JSON file is merged (only this entry is added or replaced; the old file is kept as
 * {@code .bak}; an unchanged entry writes nothing; a file with comments is left alone). Where a client owns its file
 * through a command (Claude Code's ~/.claude.json, Codex's TOML, VS Code's profile), that command writes it.
 */
final class McpInstall {
    static final List<String> CLIENTS = List.of("opencode", "claude-code", "claude-desktop", "cursor", "vscode", "windsurf", "gemini", "codex");
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final ObjectMapper LENIENT = new ObjectMapper().enable(JsonParser.Feature.ALLOW_COMMENTS)
            .enable(JsonParser.Feature.ALLOW_TRAILING_COMMA);

    /** Runs a client's own command (its output shown); returns its exit code. Throws when it is not installed. */
    interface Runner {
        int run(List<String> command) throws IOException;
    }

    /** Where an entry goes: a file and its shape ("mcpServers", "servers" (VS Code), "opencode"), or a command. */
    record Target(Path file, String shape, List<List<String>> commands) {
    }

    private final Path home;
    private final Path cwd;
    private final Map<String, String> env;
    private final String os;
    private final Runner runner;
    private final PrintStream out;
    /** What {@code opencode --version} prints; null without OpenCode (tests replace it). */
    java.util.function.Supplier<String> opencodeVersion = McpInstall::probeOpencode;

    McpInstall(Path home, Path cwd, Map<String, String> env, String os, Runner runner, PrintStream out) {
        this.home = home;
        this.cwd = cwd;
        this.env = env;
        this.os = os.toLowerCase(java.util.Locale.ROOT);
        this.runner = runner;
        this.out = out;
    }

    static McpInstall current() {
        return new McpInstall(Path.of(System.getProperty("user.home")), Path.of("").toAbsolutePath(), System.getenv(),
                System.getProperty("os.name"), c -> {
                    Process p = new ProcessBuilder(c).inheritIO().start();
                    try {
                        return p.waitFor();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return 1;
                    }
                }, System.out);
    }

    /** Installs the entry {@code name} that runs {@code command}; returns the exit code (2: the target can't take it). */
    int install(String client, String scope, String name, List<String> command) throws IOException {
        if (!List.of("global", "user", "local", "project").contains(scope)) {
            out.println("--scope must be global or local, was " + scope);
            return 2;
        }
        boolean local = scope.equals("local") || scope.equals("project");
        Target t = target(client, local, name, command);
        if (t == null) {
            out.println(CLIENTS.contains(client) ? client + " has no " + (local ? "project" : "user") + " configuration logast knows; "
                    + "try --scope " + (local ? "global" : "local") : client + ": not a client (" + String.join(", ", CLIENTS)
                    + ") or a .json file");
            return 2;
        }
        if (t.file() != null) {
            return merge(t.file(), t.shape(), name, command);
        }
        for (int i = 0; i < t.commands().size(); i++) {
            List<String> c = t.commands().get(i);
            boolean last = i == t.commands().size() - 1;
            int rc;
            try {
                rc = runner.run(c);
            } catch (IOException e) {
                out.println(client + ": `" + c.getFirst() + "` is not on the PATH (" + e.getMessage() + "); add the entry by hand "
                        + "(logast mcp config prints it)");
                return 1;
            }
            if (last && rc != 0) {
                out.println(client + ": `" + String.join(" ", c.subList(0, Math.min(4, c.size()))) + " …` failed (exit " + rc + ")");
                return 1;
            }
        }
        out.println(client + ": " + name + " installed (" + (local ? "this project" : "user") + "); restart the client or reload its MCP servers");
        return 0;
    }

    Target target(String client, boolean local, String name, List<String> command) throws IOException {
        Path xdg = env.get("XDG_CONFIG_HOME") != null && !env.get("XDG_CONFIG_HOME").isBlank() ? Path.of(env.get("XDG_CONFIG_HOME")) : home.resolve(".config");
        return switch (client) {
            case "opencode", "opencode1", "opencode2" -> {
                Path f = opencodeFile(local ? cwd : xdg.resolve("opencode"));
                yield new Target(f, client.equals("opencode") ? opencodeShape(f) : client.equals("opencode1") ? "opencode" : "opencode2", null);
            }
            case "claude-code" -> local ? new Target(cwd.resolve(".mcp.json"), "mcpServers", null)
                    : new Target(null, null, List.of(List.of("claude", "mcp", "remove", "--scope", "user", name),
                    List.of("claude", "mcp", "add-json", "--scope", "user", name, entry("mcpServers", command).toString())));
            case "claude-desktop" -> local ? null : new Target(os.contains("mac")
                    ? home.resolve("Library/Application Support/Claude/claude_desktop_config.json")
                    : os.contains("win") ? Path.of(env.getOrDefault("APPDATA", home.resolve("AppData/Roaming").toString()), "Claude", "claude_desktop_config.json")
                    : xdg.resolve("Claude/claude_desktop_config.json"), "mcpServers", null);
            case "cursor" -> new Target((local ? cwd : home).resolve(".cursor/mcp.json"), "mcpServers", null);
            case "vscode" -> {
                if (local) {
                    yield new Target(cwd.resolve(".vscode/mcp.json"), "servers", null);
                }
                ObjectNode e = entry("servers", command);
                ObjectNode withName = JSON.createObjectNode().put("name", name);
                withName.setAll(e);
                yield new Target(null, null, List.of(List.of("code", "--add-mcp", withName.toString())));
            }
            case "windsurf" -> local ? null : new Target(home.resolve(".codeium/windsurf/mcp_config.json"), "mcpServers", null);
            case "gemini" -> new Target((local ? cwd : home).resolve(".gemini/settings.json"), "mcpServers", null);
            case "codex" -> {
                if (local) {
                    yield null;
                }
                List<String> add = new ArrayList<>(List.of("codex", "mcp", "add", name, "--"));
                add.addAll(command);
                yield new Target(null, null, List.of(List.of("codex", "mcp", "remove", name), add));
            }
            default -> client.endsWith(".json") ? new Target(Path.of(client).toAbsolutePath().normalize(), "mcpServers", null) : null;
        };
    }

    /**
     * OpenCode 1 reads servers directly under {@code mcp}, OpenCode 2 under {@code mcp.servers} (each rejects the other's):
     * the installed one says which ({@code opencode --version}); without it, a file that already has {@code mcp.servers}
     * entries of other servers is OpenCode 2's; else OpenCode 1 (the stable line). {@code file}: may be null.
     */
    String opencodeShape(Path file) {
        String v = opencodeVersion.get();
        java.util.regex.Matcher m = v == null ? null : java.util.regex.Pattern.compile("(\\d+)\\.\\d+").matcher(v);
        if (m != null && m.find()) {
            return Integer.parseInt(m.group(1)) >= 2 ? "opencode2" : "opencode";
        }
        try {
            if (file != null && Files.isRegularFile(file) && LENIENT.readTree(file.toFile()).at("/mcp/servers") instanceof ObjectNode servers) {
                for (var it = servers.fields(); it.hasNext(); ) {
                    if (it.next().getValue().has("type")) {
                        return "opencode2";
                    }
                }
            }
        } catch (IOException e) {
            // unreadable: the default
        }
        return "opencode";
    }

    private static String probeOpencode() {
        try {
            Process p = new ProcessBuilder(dev.logast.kb.Tools.find("opencode"), "--version").redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectInput(ProcessBuilder.Redirect.from(new java.io.File(System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("win") ? "NUL" : "/dev/null"))).start();
            byte[] b = p.getInputStream().readAllBytes();
            if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return p.exitValue() == 0 ? new String(b, StandardCharsets.UTF_8).strip() : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /** opencode.jsonc when that is the one there, else opencode.json. */
    private static Path opencodeFile(Path dir) {
        Path jsonc = dir.resolve("opencode.jsonc");
        return Files.isRegularFile(jsonc) && !Files.isRegularFile(dir.resolve("opencode.json")) ? jsonc : dir.resolve("opencode.json");
    }

    /** The entry in a shape: command + args (mcpServers; servers adds type stdio), or OpenCode's one command array. */
    static ObjectNode entry(String shape, List<String> command) {
        ObjectNode e = JSON.createObjectNode();
        if (shape.startsWith("opencode")) {
            e.put("type", "local");
            command.forEach(e.putArray("command")::add);
            if (shape.equals("opencode")) {
                e.put("enabled", true);   // OpenCode 1; OpenCode 2 has `disabled` instead
            }
            return e;
        }
        if (shape.equals("servers")) {
            e.put("type", "stdio");
        }
        e.put("command", command.getFirst());
        command.subList(1, command.size()).forEach(e.putArray("args")::add);
        return e;
    }

    private int merge(Path file, String shape, String name, List<String> command) throws IOException {
        ObjectNode root;
        String before = null;
        if (Files.isRegularFile(file)) {
            before = Files.readString(file, StandardCharsets.UTF_8);
            JsonNode n;
            try {
                n = before.isBlank() ? JSON.createObjectNode() : JSON.readTree(before);
            } catch (IOException strict) {
                boolean comments;
                try {
                    LENIENT.readTree(before);
                    comments = true;
                } catch (IOException e) {
                    comments = false;
                }
                out.println(file + (comments ? " has comments, which a rewrite would lose: left as it is" : " is not JSON: left as it is")
                        + "; add this under " + path(shape) + " by hand:");
                out.println(JSON.writeValueAsString(JSON.createObjectNode().set(name, entry(shape, command))));
                return 1;
            }
            if (!(n instanceof ObjectNode o)) {
                out.println(file + ": not a JSON object: left as it is");
                return 1;
            }
            root = o;
        } else {
            root = JSON.createObjectNode();
            if (shape.startsWith("opencode")) {
                root.put("$schema", "https://opencode.ai/config.json");
            }
        }
        ObjectNode original = root.deepCopy();
        ObjectNode servers = container(root, shape);
        boolean replaced = servers.has(name);
        servers.set(name, entry(shape, command));
        if (shape.equals("opencode") && root.path("mcp").get("servers") instanceof ObjectNode v2) {
            // the OpenCode 2 place (logast 0.7.5/0.7.6 wrote there): OpenCode 1 would read "servers" as a server
            replaced |= v2.remove(name) != null;
            if (v2.isEmpty()) {
                ((ObjectNode) root.get("mcp")).remove("servers");
            }
        } else if (shape.equals("opencode2") && root.path("mcp").path(name).has("type")) {
            ((ObjectNode) root.get("mcp")).remove(name);
            replaced = true;
        }
        if (root.equals(original)) {
            out.println(file + ": " + name + " is already there, unchanged");
            return 0;
        }
        Files.createDirectories(file.toAbsolutePath().getParent());
        if (before != null) {
            Files.copy(file, file.resolveSibling(file.getFileName() + ".bak"), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.writeString(file, JSON.writeValueAsString(root) + "\n", StandardCharsets.UTF_8);
        out.println(file + ": " + name + (replaced ? " replaced" : " added") + " under " + path(shape)
                + (before != null ? " (the old file: " + file.getFileName() + ".bak)" : "") + "; restart the client or reload its MCP servers");
        return 0;
    }

    private static String path(String shape) {
        return shape.equals("opencode") ? "mcp" : shape.equals("opencode2") ? "mcp.servers" : shape;
    }

    /** Where the entries of a shape live in the file, made when missing. */
    static ObjectNode container(ObjectNode root, String shape) {
        return switch (shape) {
            case "opencode" -> obj(root, "mcp");
            case "opencode2" -> obj(obj(root, "mcp"), "servers");
            default -> obj(root, shape);
        };
    }

    static ObjectNode obj(ObjectNode parent, String key) {
        JsonNode n = parent.get(key);
        if (n instanceof ObjectNode o) {
            return o;
        }
        return parent.putObject(key);
    }
}

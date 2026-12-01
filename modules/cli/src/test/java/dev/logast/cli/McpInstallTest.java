package dev.logast.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #359: `logast mcp config --install <client|file> --scope global|local` writes the entry into the client's configuration. */
class McpInstallTest {
    @TempDir
    Path tmp;
    final List<List<String>> ran = new ArrayList<>();
    final ByteArrayOutputStream said = new ByteArrayOutputStream();
    static final List<String> CMD = List.of("logast", "mcp", "--kb", "github:org/fleet@kb", "--code-mode");

    String opencode = "2.4.3";

    McpInstall installer(String os) {
        McpInstall i = new McpInstall(tmp.resolve("home"), tmp.resolve("project"), Map.of(), os, c -> {
            ran.add(c);
            return 0;
        }, new PrintStream(said, true, StandardCharsets.UTF_8));
        i.opencodeVersion = () -> opencode;
        return i;
    }

    /** OpenCode 1 reads servers directly under mcp (and would take mcp.servers for a server named "servers"); 2 under mcp.servers. */
    @Test
    void openCode1GetsItsServersDirectlyUnderMcpAndLosesTheVersion2Entry() throws IOException {
        opencode = "1.19.6";
        Path global = tmp.resolve("home/.config/opencode/opencode.json");
        Files.createDirectories(global.getParent());
        // what logast 0.7.5/0.7.6 wrote, next to the user's own server
        Files.writeString(global, "{\"mcp\": {\"mine\": {\"type\": \"remote\", \"url\": \"https://x\"}, "
                + "\"servers\": {\"logast-kb\": {\"type\": \"local\", \"command\": [\"logast\"]}}}}");
        assertThat(installer("Mac OS X").install("opencode", "global", "logast-kb", CMD)).isZero();
        JsonNode j = read(global);
        assertThat(j.at("/mcp/servers").isMissingNode()).as(j.toString()).isTrue();
        assertThat(j.at("/mcp/mine/type").asText()).isEqualTo("remote");
        assertThat(j.at("/mcp/logast-kb").toString())
                .isEqualTo("{\"type\":\"local\",\"command\":[\"logast\",\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--code-mode\"],\"enabled\":true}");
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("replaced under mcp");
        said.reset();
        assertThat(installer("Linux").install("opencode", "global", "logast-kb", CMD)).isZero();
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("already there, unchanged");

        // without OpenCode on the machine: a file with other mcp.servers entries is OpenCode 2's, else 1
        opencode = null;
        McpInstall i = installer("Linux");
        assertThat(i.opencodeShape(global)).isEqualTo("opencode");
        Path two = tmp.resolve("two.json");
        Files.writeString(two, "{\"mcp\": {\"servers\": {\"other\": {\"type\": \"local\", \"command\": [\"x\"]}}}}");
        assertThat(i.opencodeShape(two)).isEqualTo("opencode2");
        assertThat(i.opencodeShape(null)).isEqualTo("opencode");

        // OpenCode 2 again: the flat entry moves under mcp.servers
        opencode = "opencode 2.4.3";
        assertThat(installer("Linux").install("opencode", "global", "logast-kb", CMD)).isZero();
        j = read(global);
        assertThat(j.at("/mcp/logast-kb").isMissingNode()).isTrue();
        assertThat(j.at("/mcp/servers/logast-kb/type").asText()).isEqualTo("local");
        assertThat(j.at("/mcp/mine/type").asText()).as("not logast's: left where it is").isEqualTo("remote");
    }

    static JsonNode read(Path f) throws IOException {
        return new ObjectMapper().readTree(f.toFile());
    }

    @Test
    void openCodeGetsItsOwnShapeGloballyOrInTheProjectAndKeepsTheRest() throws IOException {
        Path global = tmp.resolve("home/.config/opencode/opencode.json");
        Files.createDirectories(global.getParent());
        Files.writeString(global, "{\"theme\": \"dark\", \"mcp\": {\"servers\": {\"other\": {\"type\": \"local\", \"command\": [\"x\"]}}}}");
        assertThat(installer("Mac OS X").install("opencode", "global", "logast-kb", CMD)).isZero();
        JsonNode j = read(global);
        assertThat(j.path("theme").asText()).isEqualTo("dark");
        assertThat(j.at("/mcp/servers/other/command/0").asText()).isEqualTo("x");
        assertThat(j.at("/mcp/servers/logast-kb").toString())
                .isEqualTo("{\"type\":\"local\",\"command\":[\"logast\",\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--code-mode\"]}");
        assertThat(global.resolveSibling("opencode.json.bak")).content().contains("\"theme\": \"dark\"");

        said.reset();
        assertThat(installer("Linux").install("opencode", "global", "logast-kb", CMD)).isZero();
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("already there, unchanged");

        assertThat(installer("Linux").install("opencode", "local", "logast-kb", CMD)).isZero();
        assertThat(read(tmp.resolve("project/opencode.json")).path("$schema").asText()).isEqualTo("https://opencode.ai/config.json");
    }

    @Test
    void eachClientsFileAndShape() throws IOException {
        assertThat(installer("Linux").install("cursor", "global", "kb", CMD)).isZero();
        assertThat(read(tmp.resolve("home/.cursor/mcp.json")).at("/mcpServers/kb/command").asText()).isEqualTo("logast");
        assertThat(installer("Linux").install("cursor", "local", "kb", CMD)).isZero();
        assertThat(read(tmp.resolve("project/.cursor/mcp.json")).at("/mcpServers/kb/args/0").asText()).isEqualTo("mcp");
        assertThat(installer("Linux").install("gemini", "global", "kb", CMD)).isZero();
        assertThat(tmp.resolve("home/.gemini/settings.json")).isRegularFile();
        assertThat(installer("Linux").install("vscode", "local", "kb", CMD)).isZero();
        assertThat(read(tmp.resolve("project/.vscode/mcp.json")).at("/servers/kb/type").asText()).isEqualTo("stdio");
        assertThat(installer("Linux").install("claude-code", "local", "kb", CMD)).isZero();
        assertThat(read(tmp.resolve("project/.mcp.json")).at("/mcpServers/kb/command").asText()).isEqualTo("logast");
        assertThat(installer("Mac OS X").install("claude-desktop", "global", "kb", CMD)).isZero();
        assertThat(tmp.resolve("home/Library/Application Support/Claude/claude_desktop_config.json")).isRegularFile();
        assertThat(installer("Linux").install("claude-desktop", "global", "kb", CMD)).isZero();
        assertThat(tmp.resolve("home/.config/Claude/claude_desktop_config.json")).isRegularFile();
        assertThat(installer("Linux").install("windsurf", "global", "kb", CMD)).isZero();
        assertThat(tmp.resolve("home/.codeium/windsurf/mcp_config.json")).isRegularFile();
        Path any = tmp.resolve("some/settings.json");
        assertThat(installer("Linux").install(any.toString(), "global", "kb", CMD)).isZero();
        assertThat(read(any).at("/mcpServers/kb/command").asText()).isEqualTo("logast");
        assertThat(ran).as("files only: no command run").isEmpty();
    }

    @Test
    void clientsThatOwnTheirFileWriteItThemselves() throws IOException {
        assertThat(installer("Linux").install("claude-code", "global", "kb", CMD)).isZero();
        assertThat(installer("Linux").install("codex", "global", "kb", CMD)).isZero();
        assertThat(installer("Linux").install("vscode", "global", "kb", CMD)).isZero();
        assertThat(ran).containsExactly(
                List.of("claude", "mcp", "remove", "--scope", "user", "kb"),
                List.of("claude", "mcp", "add-json", "--scope", "user", "kb",
                        "{\"command\":\"logast\",\"args\":[\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--code-mode\"]}"),
                List.of("codex", "mcp", "remove", "kb"),
                List.of("codex", "mcp", "add", "kb", "--", "logast", "mcp", "--kb", "github:org/fleet@kb", "--code-mode"),
                List.of("code", "--add-mcp", "{\"name\":\"kb\",\"type\":\"stdio\",\"command\":\"logast\",\"args\":[\"mcp\",\"--kb\",\"github:org/fleet@kb\",\"--code-mode\"]}"));
        McpInstall missing = new McpInstall(tmp, tmp, Map.of(), "Linux", c -> { throw new IOException("no such file"); },
                new PrintStream(said, true, StandardCharsets.UTF_8));
        assertThat(missing.install("codex", "global", "kb", CMD)).isEqualTo(1);
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("`codex` is not on the PATH");
    }

    @Test
    void whatItCannotDoItSaysAndLeavesAlone() throws IOException {
        assertThat(installer("Linux").install("codex", "local", "kb", CMD)).isEqualTo(2);
        assertThat(installer("Linux").install("windsurf", "local", "kb", CMD)).isEqualTo(2);
        assertThat(installer("Linux").install("emacs", "global", "kb", CMD)).isEqualTo(2);
        assertThat(installer("Linux").install("cursor", "team", "kb", CMD)).isEqualTo(2);
        Path jsonc = tmp.resolve("home/.cursor/mcp.json");
        Files.createDirectories(jsonc.getParent());
        String commented = "{\n  // mine\n  \"mcpServers\": {}\n}\n";
        Files.writeString(jsonc, commented);
        assertThat(installer("Linux").install("cursor", "global", "kb", CMD)).isEqualTo(1);
        assertThat(jsonc).hasContent(commented.strip());
        assertThat(said.toString(StandardCharsets.UTF_8)).contains("has comments, which a rewrite would lose", "\"kb\"");
    }
}

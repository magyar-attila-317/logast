package dev.logast.kb;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** #361: a client started from the Dock has the system's PATH only: gh and git from Homebrew are found anyway. */
class ToolsTest {
    @TempDir
    Path tmp;

    @Test
    void theUsualInstallFoldersFollowPath() {
        String path = Tools.path(Map.of("PATH", "/usr/bin:/bin:/usr/sbin"), "/Users/me", "Mac OS X");
        assertThat(path.split(File.pathSeparator)).startsWith("/usr/bin", "/bin", "/usr/sbin")
                .contains("/opt/homebrew/bin", "/usr/local/bin", "/Users/me/.local/bin").doesNotHaveDuplicates();
        assertThat(Tools.path(Map.of(), null, "Linux")).contains("/usr/local/bin");
    }

    @Test
    void aProgramIsFoundByItsAbsolutePath() throws Exception {
        Path bin = Files.createDirectories(tmp.resolve("brew/bin"));
        Path gh = Files.writeString(bin.resolve("gh"), "#!/bin/sh\n");
        Files.writeString(Files.createDirectories(tmp.resolve("early")).resolve("gh"), "not executable");
        if (!gh.toFile().setExecutable(true)) {
            return;   // a file system without the executable bit
        }
        String path = tmp.resolve("early") + File.pathSeparator + tmp.resolve("none") + File.pathSeparator + bin;
        assertThat(Tools.find("gh", path, "Linux")).isEqualTo(gh.toString());
        assertThat(Tools.find("not-there", path, "Linux")).isEqualTo("not-there");
    }
}

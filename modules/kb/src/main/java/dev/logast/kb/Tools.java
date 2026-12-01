package dev.logast.kb;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * #361: the programs a remote knowledge base runs ({@code git}, {@code gh}) when the MCP client was started without the
 * user's shell (from the Dock, an IDE): its PATH is the system's ({@code /usr/bin:/bin:…}), without Homebrew or
 * {@code ~/.local/bin}. The usual install folders are searched after PATH.
 */
public final class Tools {
    private Tools() {
    }

    /** PATH, then the usual install folders that are missing from it. */
    public static String path() {
        return path(System.getenv(), System.getProperty("user.home"), System.getProperty("os.name"));
    }

    static String path(Map<String, String> env, String home, String os) {
        Set<String> dirs = new LinkedHashSet<>();
        String p = env.get("PATH");
        if (p != null) {
            for (String d : p.split(File.pathSeparator)) {
                if (!d.isBlank()) {
                    dirs.add(d);
                }
            }
        }
        if (os == null || !os.toLowerCase(Locale.ROOT).contains("win")) {
            List<String> usual = new ArrayList<>(List.of("/opt/homebrew/bin", "/usr/local/bin", "/home/linuxbrew/.linuxbrew/bin", "/usr/bin", "/bin"));
            if (home != null) {
                usual.add(1, home + "/.local/bin");
                usual.add(home + "/bin");
            }
            dirs.addAll(usual);
        }
        return String.join(File.pathSeparator, dirs);
    }

    /** The program's absolute path on {@link #path()}, else its bare name (the start then fails as before). */
    public static String find(String name) {
        return find(name, path(), System.getProperty("os.name"));
    }

    static String find(String name, String path, String os) {
        boolean win = os != null && os.toLowerCase(Locale.ROOT).contains("win");
        for (String d : path.split(File.pathSeparator)) {
            for (String n : win ? List.of(name + ".exe", name + ".cmd", name) : List.of(name)) {
                try {
                    Path f = Path.of(d, n);
                    if (Files.isRegularFile(f) && Files.isExecutable(f)) {
                        return f.toString();
                    }
                } catch (java.nio.file.InvalidPathException e) {
                    // a PATH entry that is no path
                }
            }
        }
        return name;
    }
}

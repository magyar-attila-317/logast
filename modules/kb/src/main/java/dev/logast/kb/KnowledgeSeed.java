package dev.logast.kb;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * #388: puts the servers the facts know into the people's {@code knowledge.yml}, so naming one is filling in a line:
 * one entry per server not named there yet, keyed by its host, with a comment saying what it is and who uses it, and
 * its fields commented out. Only lines are added: what people wrote, comments included, stays as it is.
 *
 * <pre>
 * servers:
 *   db1.example.com:               # postgres db1.example.com:5432, used by billing, orders (prod)
 *     # name:
 *     # owner:
 *     # description:
 *     # external: true
 *     # links: {design: https://…}
 * </pre>
 */
public final class KnowledgeSeed {
    private KnowledgeSeed() {
    }

    /** Adds the servers {@code file} does not name yet (creating the file when missing); returns the hosts added. */
    public static List<String> servers(Path file, Collection<Servers.Use> uses, Knowledge known) {
        Map<String, Seen> todo = new LinkedHashMap<>();
        for (Servers.Use u : uses) {
            if (u.server().startsWith(Servers.SECRET) || u.server().startsWith(Servers.UNKNOWN) || named(u.server(), known)) {
                continue;
            }
            String host = u.server().split(",")[0].strip().replaceFirst("/.*$", "").replaceFirst(":\\d+$", "").toLowerCase(Locale.ROOT);
            if (host.isEmpty()) {
                continue;
            }
            Seen s = todo.computeIfAbsent(host, h -> new Seen(u.kind(), u.server(), new TreeSet<>(), new TreeSet<>()));
            s.users().add(u.service());
            if (u.env() != null) {
                s.envs().add(u.env());
            }
        }
        if (todo.isEmpty()) {
            return List.of();
        }
        try {
            String text = Files.exists(file) ? Files.readString(file) : "";
            StringBuilder entries = new StringBuilder();
            todo.forEach((host, s) -> entries.append(entry(host, s)));
            Files.createDirectories(file.toAbsolutePath().getParent());
            Files.writeString(file, insert(text, entries.toString()));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return List.copyOf(todo.keySet());
    }

    private record Seen(String kind, String address, Set<String> users, Set<String> envs) {
    }

    /** Whether an entry of {@code servers:} already names any part of the address (an empty entry counts). */
    private static boolean named(String address, Knowledge known) {
        for (String part : address.toLowerCase(Locale.ROOT).split(",")) {
            String hp = part.strip().replaceFirst("/.*$", "");
            if (known.serverKeys().contains(hp) || known.serverKeys().contains(hp.replaceFirst(":\\d+$", ""))) {
                return true;
            }
        }
        return false;
    }

    static String entry(String host, Seen s) {
        String key = host.matches("[a-z0-9._-]+") ? host : "\"" + host.replace("\"", "\\\"") + "\"";
        String brokers = s.kind().equals("kafka") ? s.address().split(",").length + " broker(s) from " : "";
        String comment = s.kind() + " " + brokers + s.address().split(",")[0].strip() + ", used by " + String.join(", ", s.users())
                + (s.envs().isEmpty() ? "" : " (" + String.join(", ", s.envs()) + ")");
        return "  " + key + ":" + " ".repeat(Math.max(1, 32 - key.length())) + "# " + comment + "\n"
                + "    # name:\n    # owner:\n    # description:\n    # external: true\n    # links: {design: https://…}\n";
    }

    /**
     * The entries at the end of the top-level {@code servers:} block, or a new block at the end of the file. A
     * {@code servers:} line with a value on it ({@code servers: {}}) is replaced by a block line.
     */
    static String insert(String text, String entries) {
        List<String> lines = new ArrayList<>(text.isEmpty() ? List.of() : List.of(text.split("\n", -1)));
        if (!lines.isEmpty() && lines.getLast().isEmpty()) {
            lines.removeLast();
        }
        int at = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).matches("servers:\\s*(\\{\\s*}\\s*)?(#.*)?")) {
                at = i;
                lines.set(i, lines.get(i).replaceFirst("\\s*\\{\\s*}", ""));
                break;
            }
        }
        if (at < 0) {
            if (!lines.isEmpty() && !lines.getLast().isBlank()) {
                lines.add("");
            }
            lines.add("servers:                          # #388: added by logast fleet; name them, the report and the MCP show it");
            lines.add(entries.stripTrailing());
            return String.join("\n", lines) + "\n";
        }
        int end = at + 1;   // after the block's last indented (or blank, or comment) line
        while (end < lines.size() && (lines.get(end).isBlank() || lines.get(end).startsWith(" ") || lines.get(end).startsWith("#"))) {
            end++;
        }
        while (end > at + 1 && (lines.get(end - 1).isBlank() || lines.get(end - 1).startsWith("#"))) {
            end--;   // a comment or a gap before the next key belongs to that key
        }
        lines.add(end, entries.stripTrailing());
        return String.join("\n", lines) + "\n";
    }
}

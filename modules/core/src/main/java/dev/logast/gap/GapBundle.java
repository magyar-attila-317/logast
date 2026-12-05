package dev.logast.gap;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * #383: what {@code logast gap} hands over from the machine with the code to wherever logast is worked on, as one block
 * of Markdown text that survives a paste: the gap, what logast searched and found, and the anonymised files of the
 * slice, with a checksum over them. {@code logast gap unpack} reads it back.
 *
 * <p>The layout: free Markdown (written for a person and an issue), a {@code logast-gap} block with the gap's fields,
 * then each file as {@code **file** `path`} and a fenced block. Only the fields and the files are read back; the prose
 * may be edited. Paths under {@code deploy/} are a deployment's env per environment ({@code deploy/<env>.env},
 * {@code KEY=value} lines); {@code libraries.txt} is the classpath's libraries.
 *
 * @param fields  kind, service, expected, version, selfCheck, …: one line each
 * @param prose   the Markdown before the fields: the gap, the search, what was found
 * @param files   path → content, in order
 */
public record GapBundle(Map<String, String> fields, String prose, Map<String, String> files) {
    public static final String FORMAT = "1";
    static final String FIELDS_FENCE = "```logast-gap";
    private static final Pattern FILE = Pattern.compile("^\\*\\*file\\*\\* `([^`]+)`\\s*$");
    private static final Pattern FENCE = Pattern.compile("^(`{3,})[A-Za-z0-9_+-]*\\s*$");

    /** A bundle that cannot be read back: what is wrong with it, for the person who pasted it. */
    public static final class Damaged extends RuntimeException {
        public Damaged(String message) {
            super(message);
        }
    }

    public GapBundle {
        fields = new LinkedHashMap<>(fields);
        files = normalised(files);
    }

    public String field(String name) {
        return fields.get(name);
    }

    /** The bundle as text: prose, the fields with the checksum, the files. */
    public String render() {
        StringBuilder sb = new StringBuilder(prose.strip()).append("\n\n");
        sb.append(FIELDS_FENCE).append('\n').append("format: ").append(FORMAT).append('\n');
        fields.forEach((k, v) -> {
            if (!k.equals("format") && !k.equals("checksum") && v != null) {
                sb.append(k).append(": ").append(v.replace('\n', ' ')).append('\n');
            }
        });
        sb.append("files: ").append(files.size()).append('\n');
        sb.append("checksum: ").append(checksum(files)).append('\n').append("```\n");
        files.forEach((path, content) -> {
            String fence = fence(content);
            sb.append("\n**file** `").append(path).append("`\n\n").append(fence).append(language(path)).append('\n')
                    .append(content).append(content.isEmpty() || content.endsWith("\n") ? "" : "\n").append(fence).append('\n');
        });
        return sb.toString();
    }

    /**
     * Reads a bundle back from pasted text; a damaged one (cut off, lines changed, no bundle at all) throws
     * {@link Damaged} saying what is wrong. Line ends and trailing spaces a paste changes do not count.
     */
    public static GapBundle parse(String text) {
        List<String> lines = List.of(text.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1));
        int start = -1;
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).strip().equals(FIELDS_FENCE)) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            throw new Damaged("no logast gap bundle in this text (its " + FIELDS_FENCE + " block is missing)");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        int i = start + 1;
        for (; i < lines.size() && !lines.get(i).strip().equals("```"); i++) {
            String l = lines.get(i);
            int colon = l.indexOf(':');
            if (colon > 0) {
                fields.put(l.substring(0, colon).strip(), l.substring(colon + 1).strip());
            }
        }
        if (i >= lines.size()) {
            throw new Damaged("the bundle's " + FIELDS_FENCE + " block is not closed: the text was cut off");
        }
        String prose = String.join("\n", lines.subList(0, start));
        Map<String, String> files = new LinkedHashMap<>();
        for (i = i + 1; i < lines.size(); i++) {
            Matcher f = FILE.matcher(lines.get(i).strip());
            if (!f.matches()) {
                continue;
            }
            String path = f.group(1);
            int open = i + 1;
            while (open < lines.size() && lines.get(open).isBlank()) {
                open++;
            }
            Matcher fence = open < lines.size() ? FENCE.matcher(lines.get(open).strip()) : null;
            if (fence == null || !fence.matches()) {
                throw new Damaged("file " + path + ": its fenced block is missing");
            }
            String close = fence.group(1);
            int end = open + 1;
            while (end < lines.size() && !lines.get(end).strip().equals(close)) {
                end++;
            }
            if (end >= lines.size()) {
                throw new Damaged("file " + path + " is not closed: the text was cut off there");
            }
            files.put(path, String.join("\n", lines.subList(open + 1, end)));
            i = end;
        }
        String count = fields.get("files");
        if (count != null && !count.equals(String.valueOf(files.size()))) {
            throw new Damaged("the bundle names " + count + " file(s), the text holds " + files.size() + ": part of it is missing");
        }
        GapBundle b = new GapBundle(fields, prose, files);
        String sum = fields.get("checksum");
        if (sum == null) {
            throw new Damaged("the bundle has no checksum: the text was cut or edited");
        }
        if (!sum.equals(checksum(b.files()))) {
            throw new Damaged("the files do not match the bundle's checksum: a file was changed or cut when it was copied");
        }
        return b;
    }

    /** Over each path and content, after normalising: so the paste's line ends and trailing spaces do not count. */
    static String checksum(Map<String, String> files) {
        try {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            normalised(files).forEach((p, c) -> {
                d.update(p.getBytes(StandardCharsets.UTF_8));
                d.update((byte) 0);
                d.update(c.getBytes(StandardCharsets.UTF_8));
                d.update((byte) 0);
            });
            return "sha256:" + HexFormat.of().formatHex(d.digest()).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Map<String, String> normalised(Map<String, String> files) {
        Map<String, String> out = new LinkedHashMap<>();
        files.forEach((p, c) -> out.put(p.strip(), normalise(c)));
        return out;
    }

    /** LF line ends, no trailing spaces, no blank lines at the end; a non-empty file ends with a line break. */
    static String normalise(String content) {
        List<String> ls = new ArrayList<>();
        for (String l : content.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            ls.add(l.stripTrailing());
        }
        while (!ls.isEmpty() && ls.getLast().isEmpty()) {
            ls.removeLast();
        }
        return ls.isEmpty() ? "" : String.join("\n", ls) + "\n";
    }

    /** A fence longer than any run of backticks at the start of a line of the content. */
    private static String fence(String content) {
        int longest = 2;
        for (String l : content.split("\n", -1)) {
            String s = l.strip();
            int n = 0;
            while (n < s.length() && s.charAt(n) == '`') {
                n++;
            }
            longest = Math.max(longest, n);
        }
        return "`".repeat(longest + 1);
    }

    private static String language(String path) {
        if (path.endsWith(".java")) {
            return "java";
        }
        if (path.endsWith(".yml") || path.endsWith(".yaml")) {
            return "yaml";
        }
        if (path.endsWith(".properties") || path.endsWith(".env")) {
            return "properties";
        }
        return "text";
    }
}

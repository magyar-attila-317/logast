package dev.logast.export;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #386: where a Node service's TypeORM connects, from TypeORM's documented shapes: the options object of
 * {@code new DataSource({…})}, {@code createConnection({…})} and NestJS's {@code TypeOrmModule.forRoot({…})} (also an
 * object a {@code useFactory} returns): its {@code type} with {@code url}, or {@code host}, {@code port} and
 * {@code database}. A value from {@code process.env.X} or {@code config.get('X')} stays a reference ({@code ${X}}, with
 * its default when the code gives one), resolved per deployment as a JVM service's keys are; any other expression is
 * not followed.
 */
final class TypeOrmDataSources {
    private static final Set<String> SKIP = Set.of("node_modules", "dist", "build", ".git", "coverage", "out", ".next", "migrations", "test");
    private static final Map<String, String> SCHEME = Map.of("postgres", "postgresql", "cockroachdb", "postgresql", "mysql", "mysql",
            "mariadb", "mariadb", "mssql", "sqlserver", "oracle", "oracle");
    private static final Pattern TYPE = Pattern.compile("\\btype\\s*:\\s*(['\"`])(\\w+)\\1");
    private static final Pattern ENV = Pattern.compile("process\\.env(?:\\.([A-Za-z_][A-Za-z0-9_]*)|\\[\\s*['\"]([^'\"]+)['\"]\\s*])");
    private static final Pattern GET = Pattern.compile("\\.(?:get|getOrThrow)\\s*(?:<[^>]*>)?\\s*\\(\\s*['\"]([^'\"]+)['\"]\\s*(?:,\\s*(['\"]?)([^'\"),]*)\\2\\s*)?\\)");
    private static final Pattern DEFAULT = Pattern.compile("(?:\\?\\?|\\|\\|)\\s*(['\"`]?)([^'\"`),\\s]+)\\1");
    private static final Pattern LITERAL = Pattern.compile("^(['\"`])([^'\"`$]*)\\1$|^(\\d+)$");

    /** One connection: the property name it is put under, its URL as a template, and where it is. */
    record DataSource(String key, String url, String file, int line) {
    }

    private TypeOrmDataSources() {
    }

    static List<DataSource> find(Path root) {
        List<Path> files = new ArrayList<>();
        walk(root, files);
        List<DataSource> out = new ArrayList<>();
        for (Path f : files) {
            String text;
            try {
                if (Files.size(f) > 512 * 1024) {
                    continue;
                }
                text = Files.readString(f);
            } catch (IOException e) {
                continue;
            }
            if (!text.contains("typeorm")) {   // imports typeorm or @nestjs/typeorm
                continue;
            }
            Matcher t = TYPE.matcher(text);
            while (t.find()) {
                String scheme = SCHEME.get(t.group(2).toLowerCase());
                if (scheme == null) {
                    continue;
                }
                int open = text.lastIndexOf('{', t.start());
                int close = open < 0 ? -1 : close(text, open);
                if (close < 0) {
                    continue;
                }
                String body = text.substring(open + 1, close);
                if (body.contains("migrationsRun") && !body.contains("host") && !body.contains("url")) {
                    continue;
                }
                String url = property(body, "url");
                String template;
                if (url != null) {
                    template = url;
                } else {
                    String host = property(body, "host");
                    if (host == null) {
                        continue;
                    }
                    String port = property(body, "port");
                    String db = property(body, "database");
                    template = scheme + "://" + host + (port == null ? "" : ":" + port) + (db == null ? "" : "/" + db);
                }
                String rel = root.relativize(f).toString().replace('\\', '/');
                int line = (int) text.substring(0, t.start()).chars().filter(c -> c == '\n').count() + 1;
                String name = property(body, "name");
                String key = "typeorm." + (name == null || name.contains("${") ? "datasource" + (out.isEmpty() ? "" : out.size() + 1) : name) + ".url";
                out.add(new DataSource(key, template, rel, line));
            }
        }
        return out;
    }

    /** The value of {@code name: …} at the top level of an object body, as a template; null when not followed. */
    static String property(String body, String name) {
        Matcher m = Pattern.compile("(?:^|[,{\\s])" + name + "\\s*:\\s*").matcher(body);
        int depth = 0;
        int from = 0;
        while (m.find(from)) {
            depth = depth(body, m.start());
            if (depth == 0) {
                int end = end(body, m.end());
                return value(body.substring(m.end(), end).strip());
            }
            from = m.end();
        }
        return null;
    }

    /** An expression as a template: a literal, an env var or config key (with its default), else null. */
    static String value(String expr) {
        String e = expr.replaceAll("\\s+as\\s+[\\w<>\\[\\]]+$", "").strip();
        Matcher lit = LITERAL.matcher(e);
        if (lit.matches()) {
            return lit.group(2) != null ? lit.group(2) : lit.group(3);
        }
        String key = null;
        String def = null;
        Matcher env = ENV.matcher(e);
        Matcher get = GET.matcher(e);
        if (env.find()) {
            key = env.group(1) != null ? env.group(1) : env.group(2);
        } else if (get.find()) {
            key = get.group(1);
            def = get.group(3) == null || get.group(3).isBlank() ? null : get.group(3).strip();
        }
        if (key == null) {
            return null;
        }
        Matcher d = DEFAULT.matcher(e);
        if (def == null && d.find()) {
            def = d.group(2);
        }
        return "${" + key + (def == null ? "" : ":" + def) + "}";
    }

    private static int depth(String s, int at) {
        int d = 0;
        for (int i = 0; i < at; i++) {
            char c = s.charAt(i);
            if (c == '{' || c == '[' || c == '(') {
                d++;
            } else if (c == '}' || c == ']' || c == ')') {
                d--;
            }
        }
        return d;
    }

    /** The end of a property's value: the next comma or the body's end at the same depth. */
    private static int end(String s, int from) {
        int d = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{' || c == '[' || c == '(') {
                d++;
            } else if (c == '}' || c == ']' || c == ')') {
                if (d == 0) {
                    return i;
                }
                d--;
            } else if ((c == ',' || c == '\n' && s.substring(from, i).strip().matches(".*[\\w'\"`)\\]]$") && nextIsKey(s, i)) && d == 0) {
                return i;
            }
        }
        return s.length();
    }

    private static boolean nextIsKey(String s, int i) {
        return s.substring(i + 1).stripLeading().matches("(?s)^\\w+\\s*:.*");
    }

    private static int close(String s, int open) {
        int d = 0;
        for (int i = open; i < s.length(); i++) {
            if (s.charAt(i) == '{') {
                d++;
            } else if (s.charAt(i) == '}' && --d == 0) {
                return i;
            }
        }
        return -1;
    }

    private static void walk(Path dir, List<Path> out) {
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.sorted().toList()) {
                String n = p.getFileName().toString();
                if (Files.isDirectory(p) && !SKIP.contains(n) && !Files.isSymbolicLink(p)) {
                    walk(p, out);
                } else if ((n.endsWith(".ts") || n.endsWith(".js") || n.endsWith(".mjs") || n.endsWith(".cjs"))
                        && !n.endsWith(".d.ts") && !n.contains(".spec.") && !n.contains(".test.")) {
                    out.add(p);
                }
            }
        } catch (IOException e) {
            // an unreadable folder: nothing in it
        }
    }
}

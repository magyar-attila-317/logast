package dev.logast.gap;

import dev.logast.Analysis;
import dev.logast.ShapeExport;
import dev.logast.parse.SourceFileInfo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #383: where a service could get a database or Kafka connection from, for a gap report: the types its code uses to
 * set one up, the drivers and starters on its classpath, the configuration keys and the deployments' env vars that look
 * like an address. These are hints for the person and the slice, matched partly by name: they never become facts.
 */
public final class GapSearch {
    /** Types and calls that set a connection up: their files go into the slice. */
    private static final Map<String, Pattern> SETUP = Map.of(
            "database", Pattern.compile("\\b(DataSource|HikariConfig|HikariDataSource|DataSourceBuilder|DataSourceProperties|"
                    + "EntityManagerFactory|LocalContainerEntityManagerFactoryBean|EnableJpaRepositories|ConnectionFactoryOptions|"
                    + "ConnectionFactories|AbstractR2dbcConfiguration|setJdbcUrl|DriverManager)\\b|\"(jdbc|r2dbc):"),
            "kafka", Pattern.compile("\\b(ProducerFactory|ConsumerFactory|DefaultKafkaProducerFactory|DefaultKafkaConsumerFactory|"
                    + "ProducerConfig|ConsumerConfig|AdminClientConfig|StreamsConfig|KafkaProperties|KafkaAdmin|KafkaStreamsConfiguration|"
                    + "BOOTSTRAP_SERVERS_CONFIG)\\b|\"bootstrap\\.servers\""));
    /** Types that use a connection someone else set up: counted, not sliced. */
    private static final Map<String, Pattern> USE = Map.of(
            "database", Pattern.compile("\\b(JdbcTemplate|NamedParameterJdbcTemplate|JdbcClient|EntityManager|JpaRepository|"
                    + "CrudRepository|DatabaseClient|R2dbcRepository)\\b"),
            "kafka", Pattern.compile("\\b(KafkaTemplate|KafkaListener|KafkaConsumer|KafkaProducer|StreamBridge)\\b"));
    private static final Map<String, Pattern> LIBRARY = Map.of(
            "database", Pattern.compile("jdbc|jpa|hikari|postgres|mysql|mariadb|mssql|sqlserver|oracle|r2dbc|datasource|hibernate"),
            "kafka", Pattern.compile("kafka"));
    private static final Map<String, Pattern> CONFIG = Map.of(
            "database", Pattern.compile("(?i)jdbc|r2dbc|datasource|hikari|database|\\bdb[._-]?(host|url|name|server)|[._-]db\\b"),
            "kafka", Pattern.compile("(?i)kafka|bootstrap|broker"));
    private static final int MAX_USING = 2;
    private static final Pattern CONFIG_FILE = Pattern.compile("(application|bootstrap)(-[A-Za-z0-9_-]+)?\\.(ya?ml|properties)");

    private GapSearch() {
    }

    /**
     * One thing found: in a file (and line), or at a place (classpath, a deployment); what, with {@code {}} standing for
     * a name of the service's own (a file, a key, an env var, a library) that the report anonymises.
     */
    public record Signal(String file, int line, String place, String what, String name) {
        static Signal in(String file, int line, String what) {
            return new Signal(file, line, null, what, null);
        }

        static Signal at(String place, String what, String name) {
            return new Signal(null, 0, place, what, name);
        }

        public String render(java.util.function.UnaryOperator<String> paths, java.util.function.UnaryOperator<String> names) {
            String where = file != null ? paths.apply(file) + (line > 0 ? ":" + line : "") : place;
            return where + ": " + (name == null ? what : what.replace("{}", names.apply(name)));
        }

        @Override
        public String toString() {
            return render(p -> p, n -> n);
        }
    }

    /**
     * @param signals     everything found, for the report
     * @param javaFiles   the Java files of the slice (relative paths)
     * @param configFiles the configuration files of the slice (relative paths)
     */
    public record Result(List<Signal> signals, Set<String> javaFiles, Set<String> configFiles) {
    }

    /**
     * @param at     files the person points at ({@code File.java} or {@code File.java:42}): always in the slice
     * @param deploy each environment's env vars of the service's deployments
     */
    public static Result search(Analysis a, String kind, List<String> at, Map<String, Map<String, String>> deploy) {
        Pattern setup = SETUP.get(kind);
        Pattern use = USE.get(kind);
        if (setup == null) {
            throw new IllegalArgumentException("not a gap kind: " + kind + " (database, kafka)");
        }
        List<Signal> signals = new ArrayList<>();
        Set<String> slice = new LinkedHashSet<>();
        Map<String, SourceFileInfo> bySimpleName = new LinkedHashMap<>();
        for (SourceFileInfo f : a.project.files()) {
            String name = f.relPath().substring(f.relPath().lastIndexOf('/') + 1).replace(".java", "");
            bySimpleName.put(name, f);
        }
        for (String p : at) {
            String file = p.replaceAll(":\\d+$", "");
            a.project.files().stream().filter(f -> f.relPath().equals(file) || f.relPath().endsWith("/" + file)).findFirst()
                    .ifPresentOrElse(f -> {
                        slice.add(f.relPath());
                        String line = p.substring(file.length());
                        signals.add(Signal.in(f.relPath(), line.isEmpty() ? 0 : Integer.parseInt(line.substring(1)), "pointed at"));
                    }, () -> signals.add(Signal.at("--at", "no Java file of the project is {}", file)));
        }
        Map<String, Set<String>> using = new LinkedHashMap<>();   // file → the types it uses a connection through
        for (SourceFileInfo f : a.project.files()) {
            if (f.relPath().contains("/test/")) {
                continue;
            }
            String[] lines = f.text().split("\n", -1);
            Set<String> used = new TreeSet<>();
            int first = 0;
            Set<String> tokens = new LinkedHashSet<>();
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i];
                if (l.strip().startsWith("import ") || l.strip().startsWith("//") || l.strip().startsWith("*")) {
                    continue;
                }
                var m = setup.matcher(l);
                while (m.find()) {
                    tokens.add(m.group().replace("\"", ""));
                    first = first == 0 ? i + 1 : first;
                }
                var u = use.matcher(l);
                while (u.find()) {
                    used.add(u.group());
                }
            }
            if (!tokens.isEmpty() && slice.add(f.relPath())) {
                signals.add(Signal.in(f.relPath(), first, "sets up a connection (" + String.join(", ", tokens) + ")"));
            }
            if (!used.isEmpty() && !slice.contains(f.relPath())) {
                using.put(f.relPath(), used);
            }
        }
        if (!using.isEmpty()) {
            Set<String> types = new TreeSet<>();
            using.values().forEach(types::addAll);
            signals.add(Signal.at("code", using.size() + " file(s) use a connection set up elsewhere (" + String.join(", ", types) + ")", null));
            // two of them, the smallest, show how: an injected template, a repository, a listener
            using.keySet().stream().sorted(java.util.Comparator.comparingInt((String r) -> a.project.byRelPath().get(r).text().length()))
                    .limit(MAX_USING).forEach(r -> {
                        slice.add(r);
                        signals.add(Signal.in(r, 0, "uses one (" + String.join(", ", using.get(r)) + "): in the slice as an example"));
                    });
        }
        // the @ConfigurationProperties types the slice's files name: what binds the keys they read
        for (String rel : List.copyOf(slice)) {
            String text = a.project.byRelPath().get(rel).text();
            bySimpleName.forEach((name, f) -> {
                if (!slice.contains(f.relPath()) && f.text().contains("@ConfigurationProperties")
                        && Pattern.compile("\\b" + Pattern.quote(name) + "\\b").matcher(text).find()) {
                    slice.add(f.relPath());
                    signals.add(new Signal(f.relPath(), 0, null, "binds the configuration {} reads", rel.substring(rel.lastIndexOf('/') + 1)));
                }
            });
        }
        Set<String> config = configFiles(a.project.root());
        Pattern keys = CONFIG.get(kind);
        for (String rel : config) {
            try {
                List<String> lines = Files.readAllLines(a.project.root().resolve(rel));
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    if (!l.strip().startsWith("#") && keys.matcher(l).find()) {
                        signals.add(Signal.in(rel, i + 1, "configuration that may name the address"));
                    }
                }
            } catch (IOException e) {
                signals.add(Signal.in(rel, 0, "could not be read"));
            }
        }
        Pattern lib = LIBRARY.get(kind);
        Set<String> libs = new TreeSet<>();
        for (Path p : a.project.classpath()) {
            String s = p.toString().replace('\\', '/');
            String coord = ShapeExport.gradleCoordinate(s);
            coord = coord != null ? coord : ShapeExport.mavenCoordinate(s);
            if (coord != null && lib.matcher(coord.toLowerCase(Locale.ROOT)).find()) {
                libs.add(coord);
            }
        }
        libs.forEach(c -> signals.add(Signal.at("classpath", "{}" + (dev.logast.parse.PublicNames.publicName(c.substring(0, c.indexOf(':')), List.of())
                ? "" : " (not a public library: if it sets the connection up, its code is not in this repo)"), c)));
        deploy.forEach((env, vars) -> vars.forEach((k, v) -> {
            if (keys.matcher(k).find() || keys.matcher(v).find()) {
                signals.add(Signal.at("deployment " + env, "env var {}", k));
            }
        }));
        return new Result(signals, slice, config);
    }

    /** The Spring configuration files of the service: {@code application*.yml}, {@code bootstrap*.yml}, … under resources. */
    static Set<String> configFiles(Path root) {
        Set<String> out = new TreeSet<>();
        Path res = root.resolve("src/main/resources");
        if (!Files.isDirectory(res)) {
            return out;
        }
        try (Stream<Path> walk = Files.walk(res, 2)) {
            walk.filter(Files::isRegularFile).filter(p -> CONFIG_FILE.matcher(p.getFileName().toString()).matches())
                    .forEach(p -> out.add(root.relativize(p).toString().replace('\\', '/')));
        } catch (IOException e) {
            return out;
        }
        return out;
    }
}

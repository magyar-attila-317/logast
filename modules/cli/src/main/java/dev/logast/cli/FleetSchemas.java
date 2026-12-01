package dev.logast.cli;

import dev.logast.Schemas;
import dev.logast.kb.KbSchemas;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * #357: a fleet repo's files and the JSON schemas the IDE checks them against, kept in step with the logast in use:
 * {@code schemas/} for the fleet's own files (company.yaml, repos.yaml, the vocabulary worksheet), {@code kb/schemas/}
 * for the knowledge base's (knowledge*.yml, kb/mappings/*.yaml). Each file names its schema on its first two lines; only
 * those lines are touched. The workflow's {@code LOGAST_REF} follows this logast, so the nightly run uses the same one.
 */
final class FleetSchemas {
    static final String WORKFLOW = dev.logast.fleet.FleetScaffold.WORKFLOW;
    private static final Pattern REF = Pattern.compile("(?m)^(\\s*LOGAST_REF:[ \\t]*)(\\S+)[ \\t]*$");

    /** What a sync changed (or, checking, would change): paths relative to the fleet, and the LOGAST_REF move. */
    record Result(List<String> files, String ref) {
        boolean changed() {
            return !files.isEmpty() || ref != null;
        }
    }

    private FleetSchemas() {
    }

    /** {@code write} false: nothing is written, the result says what would change. {@code ref} null: LOGAST_REF is left alone. */
    static Result sync(Path fleet, String ref, boolean write) throws IOException {
        Map<Path, String> want = new LinkedHashMap<>();
        Path schemas = fleet.resolve("schemas");
        Path kbSchemas = fleet.resolve("kb").resolve("schemas");
        for (String s : List.of(Schemas.POLICY, Schemas.forFile(dev.logast.fleet.FleetRepos.FILE),
                Schemas.forFile(dev.logast.CentralVocabulary.WORKSHEET))) {
            want.put(schemas.resolve(s), Schemas.text(s));
        }
        want.put(kbSchemas.resolve(KbSchemas.KNOWLEDGE), KbSchemas.text(KbSchemas.KNOWLEDGE));
        want.put(kbSchemas.resolve(KbSchemas.MAPPING), KbSchemas.text(KbSchemas.MAPPING));

        for (String f : List.of(dev.logast.CentralVocabulary.COMPANY, dev.logast.fleet.FleetRepos.FILE, dev.logast.CentralVocabulary.WORKSHEET)) {
            stamp(fleet.resolve(f), "schemas/" + Schemas.forFile(f), want);
        }
        Path kb = fleet.resolve("kb");
        for (Path f : yaml(kb, "knowledge")) {
            stamp(f, "schemas/" + KbSchemas.KNOWLEDGE, want);
        }
        for (Path f : yaml(kb.resolve("mappings"), null)) {
            stamp(f, "../schemas/" + KbSchemas.MAPPING, want);
        }

        List<String> changed = new ArrayList<>();
        for (var e : want.entrySet()) {
            Path p = e.getKey();
            if (Files.isRegularFile(p) && Files.readString(p, StandardCharsets.UTF_8).equals(e.getValue())) {
                continue;
            }
            changed.add(fleet.relativize(p).toString().replace('\\', '/'));
            if (write) {
                Files.createDirectories(p.getParent());
                Files.writeString(p, e.getValue(), StandardCharsets.UTF_8);
            }
        }
        String moved = null;
        Path wf = fleet.resolve(WORKFLOW);
        if (ref != null && !ref.equals("main") && Files.isRegularFile(wf)) {
            String text = Files.readString(wf, StandardCharsets.UTF_8);
            Matcher m = REF.matcher(text);
            if (m.find() && !m.group(2).equals(ref)) {
                moved = m.group(2) + " → " + ref;
                if (write) {
                    Files.writeString(wf, text.substring(0, m.start(2)) + ref + text.substring(m.end(2)), StandardCharsets.UTF_8);
                }
            }
        }
        return new Result(changed, moved);
    }

    /** The file with its two modelines pointing at {@code rel} (earlier ones replaced, CRLF kept); a missing file is left out. */
    private static void stamp(Path file, String rel, Map<Path, String> want) throws IOException {
        if (!Files.isRegularFile(file)) {
            return;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        String lines = Schemas.modelines(rel);
        want.put(file, (text.contains("\r\n") ? lines.replace("\n", "\r\n") : lines) + Schemas.withoutModelines(text));
    }

    /** The *.yml / *.yaml files directly in {@code dir} (whose name starts with {@code prefix}, when given), sorted. */
    private static List<Path> yaml(Path dir, String prefix) {
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).filter(p -> {
                String n = p.getFileName().toString();
                return (n.endsWith(".yml") || n.endsWith(".yaml")) && (prefix == null || n.startsWith(prefix + "."));
            }).sorted().toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

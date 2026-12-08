package dev.logast.apply;

import dev.logast.orders.Edit;
import dev.logast.orders.Slot;
import dev.logast.orders.WorkOrder;
import dev.logast.parse.ProjectParser;
import dev.logast.rules.MessageTemplate;
import dev.logast.rules.Text;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.util.*;

/** what a finding's edits make of the files: rendered with their fills, merged into the text, written. */
final class EditWriter {
    private EditWriter() {
    }

    /** Substitutes slot text, the [k=v] suffix and extra arguments into the order's edits. */
    static List<Edit> render(WorkOrder o, Fill fill) {
        List<Edit> out = new ArrayList<>();
        List<String> extra = fill == null ? List.of() : fill.args();
        for (Edit e : o.edits()) {
            String text = e.text();
            for (Map.Entry<String, Slot> s : o.slots().entrySet()) {
                String written = fill == null || fill.slots().get(s.getKey()) == null ? "" : fill.slots().get(s.getKey()).strip();
                // #231: nobody wrote a text: the generated one, marked so MESSAGE_SUGGESTED asks for better words
                boolean generated = written.isEmpty() && s.getValue().generated() != null;
                String value = generated ? s.getValue().generated() : written;
                List<String> keys = new ArrayList<>(s.getValue().keys());
                if (s.getKey().equals(o.context().argsSlot())) {
                    keys.addAll(extra);
                }
                String rendered = Text.javaString(value);
                rendered = rendered.substring(1, rendered.length() - 1) + MessageTemplate.suffix(keys);
                String placeholder = "{{" + s.getKey() + "}}";
                int at = text.indexOf(placeholder);
                text = text.replace(placeholder, rendered);
                if (generated && at >= 0) {
                    text = markWording(text, at + rendered.length());
                }
            }
            text = text.replace("{{ARGS}}", String.join("", extra.stream().map(a -> ", " + a).toList()));
            out.add(new Edit(e.file(), e.kind(), e.start(), e.end(), text));
        }
        return out;
    }

    /** #231: {@code // logast:wording} after the statement that ends on the line of {@code from}, when it ends there. */
    static String markWording(String text, int from) {
        int eol = text.indexOf('\n', from);
        int end = eol < 0 ? text.length() : eol;
        if (!text.substring(from, end).stripTrailing().endsWith(";")) {
            return text;
        }
        return text.substring(0, end).stripTrailing() + " " + Slot.WORDING_MARKER + text.substring(end);
    }

    /**
     * The new text of every file the edits touch (descending offsets), computed in memory: nothing is written. A file
     * mapped to null is deleted. Java files that no longer parse go to {@code broken} instead.
     */
    static Map<String, String> contents(Path work, List<Edit> edits, Map<String, String> broken) {
        Map<String, List<Edit>> byFile = new TreeMap<>();
        edits.forEach(e -> byFile.computeIfAbsent(e.file(), k -> new ArrayList<>()).add(e));
        Map<String, String> out = new TreeMap<>();
        for (var entry : byFile.entrySet()) {
            Path p = work.resolve(entry.getKey());
            try {
                List<Edit> fileEdits = entry.getValue();
                if (fileEdits.stream().anyMatch(e -> e.kind().equals("delete"))) {
                    out.put(entry.getKey(), null);
                    continue;
                }
                List<Edit> merges = fileEdits.stream().filter(Edit::merge).toList();
                Optional<Edit> create = fileEdits.stream().filter(e -> e.kind().equals("create")).findFirst();
                if (create.isPresent() || merges.size() == fileEdits.size() && !Files.exists(p)) {
                    String text = create.map(Edit::text).orElse("");
                    for (Edit m : merges) {
                        text = text.isBlank() ? m.text() : mergeInto(text, m);
                    }
                    out.put(entry.getKey(), text);
                    continue;
                }
                String before = dev.logast.parse.SourceText.read(p);
                StringBuilder sb = new StringBuilder(before);
                List<Edit> sorted = new ArrayList<>(fileEdits.stream().filter(e -> !e.merge()).toList());
                // descending start; at equal start apply ranges before inserts so inserted text lands in front
                sorted.sort(Comparator.comparingInt(Edit::start).reversed()
                        .thenComparing(e -> e.start() == e.end() ? 1 : 0));
                for (Edit e : sorted) {
                    sb.replace(e.start(), e.end(), e.text());
                }
                String after = sb.toString();
                for (Edit m : merges) {   // against the text as it is now, so several orders can touch one config file per round
                    after = after.isBlank() ? m.text() : mergeInto(after, m);
                }
                if (p.toString().endsWith(".java")) {
                    after = ImportFixer.fix(before, after, ImportFixer.learn(edits.stream().map(Edit::text).toList()), siblingTypes(p));
                }
                if (p.toString().endsWith(".java") && !ProjectParser.parsesCleanly(work, work.relativize(p), after)) {
                    broken.put(entry.getKey(), "does not parse");
                    continue;
                }
                out.put(entry.getKey(), after);
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        }
        return out;
    }

    /** #248: the types of the file's package declared in its other files (one top-level type per file, named after it). */
    static Set<String> siblingTypes(Path file) {
        Path dir = file.getParent();
        if (dir == null) {
            return Set.of();
        }
        try (var s = Files.list(dir)) {
            String own = file.getFileName().toString();
            return s.map(x -> x.getFileName().toString()).filter(n -> n.endsWith(".java") && !n.equals(own))
                    .map(n -> n.substring(0, n.length() - ".java".length())).collect(java.util.stream.Collectors.toSet());
        } catch (java.io.IOException e) {
            return Set.of();
        }
    }

    static String mergeInto(String text, Edit m) {
        return m.kind().equals("properties-merge") ? dev.logast.rules.ServiceYaml.mergeProperties(text, m.text(), m.start() == 1)
                : dev.logast.rules.YamlMerge.mergeYaml(text, m.text(), m.start() == 1);
    }

    static void write(Path work, Map<String, String> contents) {
        try {
            for (var e : contents.entrySet()) {
                Path p = work.resolve(e.getKey());
                if (e.getValue() == null) {
                    Files.deleteIfExists(p);
                } else {
                    Files.createDirectories(p.getParent());
                    dev.logast.parse.SourceText.write(p, e.getValue());   // in the file's charset and line ending
                }
            }
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}

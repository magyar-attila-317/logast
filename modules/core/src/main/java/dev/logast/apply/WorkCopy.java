package dev.logast.apply;

import dev.logast.catalog.RuleCatalog;
import org.openrewrite.internal.InMemoryDiffEntry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/** the working copy apply edits: copied from the service, compared with it, copied back; stale copies swept. */
final class WorkCopy {
    private WorkCopy() {
    }

    static final Set<String> SKIP = Set.of("build", "target", ".git", ".gradle", ".idea", "node_modules", "out");

    /** The scratch folder's owner, so a later run can tell a dead run's leftover from a live run's copy (#283). */
    static final String PID_FILE = ".logast-pid";
    /** The project the scratch folder is a copy of (#293: one run per project). */
    static final String ROOT_FILE = ".logast-root";
    /** The step running and the heap in use, rewritten as the run goes (#293: what a killed run was doing). */
    static final String STEP_FILE = ".logast-step";

    /**
     * @param removed   scratch folders removed
     * @param killed    one line per removed folder whose run was stopped mid-way: its step and heap
     * @param busyOwner the pid of a live run working on the same project, or null
     */
    record Sweep(int removed, List<String> killed, Long busyOwner) {
    }
    /** A scratch folder without a pid file (logast 0.4 and earlier) counts as left over after this long. */
    static final java.time.Duration STALE_WITHOUT_PID = java.time.Duration.ofHours(6);

    /**
     * Removes scratch folders earlier runs left in {@code tmp} (#283): killed with SIGKILL, the shutdown hook never ran.
     * A folder goes when the process its pid file names is gone, or when it has no pid file and is older than
     * {@code withoutPid}. A live run's folder, and anything unreadable, stays.
     *
     * @param root the project about to be applied (null: none), to find a live run on it
     */
    static Sweep sweepStale(Path tmp, java.time.Duration withoutPid, Path root) {
        int removed = 0;
        List<String> killed = new ArrayList<>();
        Long busy = null;
        String project = root == null ? null : root.toAbsolutePath().normalize().toString();
        try (var dirs = Files.newDirectoryStream(tmp, "logast-apply-*")) {
            for (Path d : dirs) {
                if (!Files.isDirectory(d, LinkOption.NOFOLLOW_LINKS)) {
                    continue;
                }
                boolean stale;
                try {
                    Path pid = d.resolve(PID_FILE);
                    if (Files.exists(pid)) {
                        long owner = Long.parseLong(Files.readString(pid).strip());
                        stale = owner != ProcessHandle.current().pid() && ProcessHandle.of(owner).map(h -> !h.isAlive()).orElse(true);
                        Path of = d.resolve(ROOT_FILE);
                        if (!stale && owner != ProcessHandle.current().pid() && project != null && Files.exists(of)
                                && Files.readString(of).strip().equals(project)) {
                            busy = owner;
                        }
                        Path step = d.resolve(STEP_FILE);
                        if (stale && Files.exists(step)) {
                            killed.add("an earlier apply (pid " + owner + ") was stopped during " + Files.readString(step).strip()
                                    + ": if the system ran out of memory, give logast more (LOGAST_OPTS=-Xmx4g) or run fewer packs (--pack)");
                        }
                    } else {
                        stale = Files.getLastModifiedTime(d).toInstant().isBefore(java.time.Instant.now().minus(withoutPid));
                    }
                } catch (IOException | NumberFormatException e) {
                    stale = false;
                }
                if (stale) {
                    deleteTree(d);
                    removed++;
                }
            }
        } catch (IOException ignored) {
            // no temp folder to sweep
        }
        return new Sweep(removed, killed, busy);
    }

    /** #293: the step now running and the heap in use, for the note a later run prints if this one gets killed. */
    static void recordStep(Path scratch, RuleCatalog.Step step) {
        Runtime rt = Runtime.getRuntime();
        long usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);
        try {
            Files.writeString(scratch.resolve(STEP_FILE), "step " + step.name().toLowerCase(Locale.ROOT) + " with "
                    + usedMb + " MB of " + rt.maxMemory() / (1024 * 1024) + " MB heap in use");
        } catch (IOException ignored) {
            // only a note
        }
    }

    /** Content hash of the scratch copy's source and resource files. */
    static String treeHash(Path work) {
        try (var s = Files.walk(work)) {
            StringBuilder sb = new StringBuilder();
            for (Path p : s.filter(Files::isRegularFile).filter(p -> !p.toString().contains("/.logast/")).sorted().toList()) {
                sb.append(work.relativize(p)).append('\0')
                        .append(dev.logast.parse.Hashing.sha256(new String(Files.readAllBytes(p), java.nio.charset.StandardCharsets.ISO_8859_1)))
                        .append('\n');
            }
            return dev.logast.parse.Hashing.sha256(sb.toString());
        } catch (IOException | java.io.UncheckedIOException e) {
            return String.valueOf(System.nanoTime());   // unreadable (binary): no oscillation check
        }
    }

    // ---- scratch copy -------------------------------------------------------------------------

    static Path copy(Path root) {
        try {
            // the copy keeps the project's folder name: what is derived from it (the service name when no
            // settings.gradle names it) must come out the same as on the project itself
            Path name = root.toAbsolutePath().normalize().getFileName();
            Path scratch = Files.createTempDirectory("logast-apply-");
            Files.writeString(scratch.resolve(PID_FILE), String.valueOf(ProcessHandle.current().pid()));
            Files.writeString(scratch.resolve(ROOT_FILE), root.toAbsolutePath().normalize().toString());
            Path work = scratch.resolve(name == null ? "project" : name.toString());
            Files.createDirectories(work);
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (!dir.equals(root) && skipped(root, dir)) {
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Files.createDirectories(work.resolve(root.relativize(dir).toString()));
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    // sockets, pipes and devices (e.g. a tool's daemon.sock) cannot be copied and are never edited
                    if ((attrs.isRegularFile() || attrs.isSymbolicLink())
                            && (inSource(root.relativize(file).toString()) || !BUILD_OUTPUT.contains(String.valueOf(file.getParent().getFileName())))) {
                        Files.copy(file, work.resolve(root.relativize(file).toString()),
                                StandardCopyOption.COPY_ATTRIBUTES, LinkOption.NOFOLLOW_LINKS);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;   // unreadable entry: not something logast edits
                }
            });
            return work;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static final Set<String> BUILD_OUTPUT = Set.of("build", "target");

    /**
     * Left out of the scratch copy: build output and tool folders, except the generated sources in build/ and target/
     * (#51: their types resolve the analysis; they are never compared or written back).
     */
    /** Inside a source tree ({@code …/src/…}): a "build" or "out" folder there is a package (…common.build), not output. */
    static boolean inSource(String rel) {
        String[] segs = rel.replace('\\', '/').split("/");
        for (int i = 0; i < segs.length - 1; i++) {
            if (segs[i].equals("src")) {
                return true;
            }
        }
        return false;
    }

    static boolean skipped(Path root, Path dir) {
        if (inSource(root.relativize(dir).toString())) {
            return false;
        }
        String name = dir.getFileName().toString();
        if (BUILD_OUTPUT.contains(String.valueOf(dir.getParent().getFileName()))) {
            return !name.equals("generated") && !name.equals("generated-sources");
        }
        return SKIP.contains(name) && !BUILD_OUTPUT.contains(name);
    }

    static void compare(Path root, Path work, List<String> changed, StringBuilder diff) {
        Set<String> rels = new TreeSet<>();
        for (Path base : List.of(root, work)) {
            try (var s = Files.walk(base)) {
                s.filter(Files::isRegularFile)
                        .map(p -> base.relativize(p).toString().replace('\\', '/'))
                        .filter(r -> inSource(r) || Arrays.stream(r.split("/")).noneMatch(SKIP::contains))
                        .forEach(rels::add);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        for (String rel : rels) {
            byte[] a = bytes(root.resolve(rel));
            byte[] b = bytes(work.resolve(rel));
            if (Arrays.equals(a, b)) {
                continue;
            }
            changed.add(rel);
            String ta = text(a);
            String tb = text(b);
            if ((a != null && ta == null) || (b != null && tb == null)) {
                diff.append("Binary file ").append(rel).append(" changed\n");
                continue;
            }
            Path p = Path.of(rel);
            try (InMemoryDiffEntry d = new InMemoryDiffEntry(a == null ? null : p, b == null ? null : p, null,
                    ta == null ? "" : ta, tb == null ? "" : tb, Set.of())) {
                diff.append(d.getDiff());
            }
        }
    }

    /** Unified diff of the files a step touched: their content before the step against their content now. */
    static String diffOf(Path work, Map<String, String> before) {
        StringBuilder sb = new StringBuilder();
        for (var e : before.entrySet()) {
            Path p = work.resolve(e.getKey());
            String now = Files.exists(p) ? text(bytes(p)) : null;
            if (Objects.equals(now, e.getValue())) {
                continue;
            }
            Path rel = Path.of(e.getKey());
            try (InMemoryDiffEntry d = new InMemoryDiffEntry(e.getValue() == null ? null : rel, now == null ? null : rel, null,
                    e.getValue() == null ? "" : e.getValue(), now == null ? "" : now, Set.of())) {
                sb.append(d.getDiff());
            }
        }
        return sb.toString();
    }

    static byte[] bytes(Path p) {
        try {
            return Files.exists(p) ? Files.readAllBytes(p) : null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** The text logast works on, or null for binary content (fonts, PDFs, images in resources). */
    static String text(byte[] b) {
        return dev.logast.parse.SourceText.textOrNull(b);
    }

    static void copyBack(Path root, Path work, List<String> changed) {
        try {
            for (String rel : changed) {
                Path src = work.resolve(rel);
                Path dst = root.resolve(rel);
                if (Files.exists(src)) {
                    Files.createDirectories(dst.getParent());
                    Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
                } else {
                    Files.deleteIfExists(dst);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    static void deleteTree(Path dir) {
        try (var s = Files.walk(dir)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException ignored) {
            // best effort cleanup of the scratch copy
        }
    }
}

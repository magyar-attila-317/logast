package dev.logast;

import java.nio.file.Files;
import java.nio.file.Path;

/** What any part of logast needs to know about a checked-out repo: its commit, its name, whether it is a fleet. */
public final class Repos {
    private Repos() {
    }

    /** The short HEAD commit of {@code root}, or null outside a git work tree. */
    public static String commit(Path root) {
        String sha = Git.output(root, "rev-parse", "--short", "HEAD");
        return sha == null || sha.isEmpty() ? null : sha;
    }

    /** The name a root goes by: its folder name. */
    public static String name(Path root) {
        Path n = root.toAbsolutePath().normalize().getFileName();
        return n == null ? "root" : n.toString();
    }

    /** True when {@code dir} is a fleet folder: its member list, or (#147) a fleet repo's repos.yaml. */
    public static boolean isFleet(Path dir) {
        return Files.isRegularFile(dir.resolve("members.yaml")) || Files.isRegularFile(dir.resolve("repos.yaml"));
    }
}

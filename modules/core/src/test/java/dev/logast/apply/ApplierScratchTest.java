package dev.logast.apply;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** #283: scratch folders a killed apply left behind are swept by the next run; a live run's folder stays. */
class ApplierScratchTest {
    @TempDir
    Path tmp;

    private Path scratch(String name, Long pid) throws Exception {
        Path d = Files.createDirectories(tmp.resolve(name).resolve("project/src"));
        Files.writeString(d.resolve("A.java"), "class A {}");
        if (pid != null) {
            Files.writeString(tmp.resolve(name).resolve(WorkCopy.PID_FILE), String.valueOf(pid));
        }
        return tmp.resolve(name);
    }

    @Test
    void foldersOfDeadRunsGoLiveOnesStay() throws Exception {
        Process gone = new ProcessBuilder("java", "-version").redirectErrorStream(true).start();
        gone.getInputStream().readAllBytes();
        gone.waitFor();
        long live = ProcessHandle.current().parent().orElseThrow().pid();

        Path dead = scratch("logast-apply-1", gone.pid());
        Path running = scratch("logast-apply-2", live);
        Path mine = scratch("logast-apply-3", ProcessHandle.current().pid());
        Path oldWithoutPid = scratch("logast-apply-4", null);
        Files.setLastModifiedTime(oldWithoutPid, FileTime.from(Instant.now().minus(Duration.ofHours(7))));
        Path freshWithoutPid = scratch("logast-apply-5", null);
        Path other = scratch("something-else", gone.pid());

        assertThat(WorkCopy.sweepStale(tmp, Duration.ofHours(6), null).removed()).isEqualTo(2);
        assertThat(dead).as("its process is gone").doesNotExist();
        assertThat(oldWithoutPid).as("an earlier logast's leftover, older than 6 h").doesNotExist();
        assertThat(running).as("another live run").exists();
        assertThat(mine).as("this run").exists();
        assertThat(freshWithoutPid).as("maybe an earlier logast still running").exists();
        assertThat(other).as("not logast's").exists();
    }

    /** #293: a dead run's last step and heap come back as a note; a live run on the same project is reported busy. */
    @Test
    void aKilledRunLeavesANoteAndALiveOneOnTheSameProjectIsBusy() throws Exception {
        Process gone = new ProcessBuilder("java", "-version").redirectErrorStream(true).start();
        gone.getInputStream().readAllBytes();
        gone.waitFor();
        long live = ProcessHandle.current().parent().orElseThrow().pid();
        Path project = tmp.resolve("work/shop");
        Files.createDirectories(project);

        Path killed = scratch("logast-apply-1", gone.pid());
        Files.writeString(killed.resolve(WorkCopy.STEP_FILE), "step lines with 3900 MB of 4096 MB heap in use");
        Path other = scratch("logast-apply-2", live);
        Files.writeString(other.resolve(WorkCopy.ROOT_FILE), tmp.resolve("work/other").toString());
        WorkCopy.Sweep s = WorkCopy.sweepStale(tmp, Duration.ofHours(6), project);
        assertThat(s.killed()).singleElement().asString().contains("pid " + gone.pid(), "step lines with 3900 MB", "--pack");
        assertThat(s.busyOwner()).as("a live run on another project").isNull();

        Path same = scratch("logast-apply-3", live);
        Files.writeString(same.resolve(WorkCopy.ROOT_FILE), project.toAbsolutePath().normalize().toString());
        assertThat(WorkCopy.sweepStale(tmp, Duration.ofHours(6), project).busyOwner()).isEqualTo(live);
    }
}

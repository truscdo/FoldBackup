package io.github.truscdo.foldbackup.tui;

import io.github.truscdo.foldbackup.core.archive.ArchiveSnapshot;
import io.github.truscdo.foldbackup.core.archive.ArchiveSnapshotCodec;
import io.github.truscdo.foldbackup.core.archive.TarWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ArchiveTuiTest {

    @TempDir
    Path archive;

    @Test
    void selectingDiffAutomaticallyUsesMatchingFull() throws Exception {
        writeTar("S-20260914_120000[full].tar", full(100, "S-20260914_120000"));
        writeTar("S-20260914_120000[S-20260914_130000].tar",
                diff(200, 100, "S-20260914_130000"));

        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("2\n"),
                    new PrintStream(output, true))).verifyArchives();
        } finally {
            System.setOut(previous);
        }

        String text = output.toString();
        assertTrue(text.contains("diff"));
        assertTrue(text.contains("OK — no errors"));
    }

    @Test
    void selectingDiffWithoutFullExplainsHowToRecover() throws Exception {
        writeTar("S-20260914_120000[S-20260914_130000].tar",
                diff(200, 100, "S-20260914_130000"));

        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n"),
                    new PrintStream(output, true))).verifyArchives();
        } finally {
            System.setOut(previous);
        }

        String text = output.toString();
        assertTrue(text.contains("Put the full archive"), text);
        assertTrue(text.contains(io.github.truscdo.foldbackup.core.archive.ArchiveFormatUtil.expectedFullName(100)),
                text);
    }

    @Test
    void restoreUsesTargetSnapshotInDefaultOutputPath() throws Exception {
        writeTar("S-20260914_120000[full].tar", full(100, "S-20260914_120000"));

        var output = new ByteArrayOutputStream();
        // Select the full, accept the default path, then cancel at the summary.
        new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n\n2\n"),
                new PrintStream(output, true))).exportArchive();

        assertTrue(output.toString().contains("world-export"));
        assertTrue(output.toString().contains("S-20260914_120000"));
    }

    @Test
    void importUsesSnapshotRootWhenBothRootsAreTheSame() throws Exception {
        String snapshotId = "S-20260914_120000";
        writeTar(snapshotId + "[full].tar", full(100, snapshotId));

        new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n\n"),
                new PrintStream(new ByteArrayOutputStream(), true))).importArchives();

        var imported = new io.github.truscdo.foldbackup.core.store.SnapshotStore(archive).loadSnapshot(100);
        assertTrue(imported != null, "archive-only import should rebuild the snapshot index in archive-root");
    }

    @Test
    void importThreadBackReturnsToConfirmationAndCanCancelOrProceed() throws Exception {
        writeTar("full.tar", full(100, "S-20260914_120000"));
        Path target = archive.resolve("online");
        new ArchiveTui(archive, target, new ConsolePrompt(new StringReader("1\n0\n2\n"), System.out))
                .importArchives();
        assertFalse(Files.exists(target));
        new ArchiveTui(archive, target, new ConsolePrompt(new StringReader("1\n0\n1\n\n"), System.out))
                .importArchives();
        assertNotNull(new io.github.truscdo.foldbackup.core.store.SnapshotStore(target).loadSnapshot(100));
    }

    @Test
    void restoreThreadBackKeepsOutputAndReturnsToConfirmation() throws Exception {
        writeTar("full.tar", full(100, "S-20260914_120000"));
        Path target = archive.resolve("world");
        String selection = "1\n" + target + "\n1\n0\n";
        new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader(selection + "2\n"), System.out))
                .exportArchive();
        assertFalse(Files.exists(target));
        new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader(selection + "1\n\n"), System.out))
                .exportArchive();
        assertTrue(Files.isDirectory(target));
    }

    @Test
    void checkProgressIsShownAndBlankDecisionReturnsToPath() throws Exception {
        writeTar("full.tar", full(100, "S-20260914_120000"));
        Path target = archive.resolve("not-created");
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n" + target + "\n\n0\n0\n"),
                    new PrintStream(output, true))).exportArchive();
        } finally {
            System.setOut(previous);
        }
        String text = output.toString();
        assertTrue(text.contains("Checking"), "the check phase reports progress: " + text);
        assertTrue(text.contains("Target:"), text);
        assertFalse(Files.exists(target), text);
    }

    @Test
    void cancelDecisionReturnsToMainMenuWithoutWriting() throws Exception {
        writeTar("full.tar", full(100, "S-20260914_120000"));
        Path target = archive.resolve("cancelled");
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n" + target + "\n3\n"),
                    new PrintStream(output, true))).exportArchive();
        } finally {
            System.setOut(previous);
        }
        String text = output.toString();
        assertTrue(text.contains("Restore cancelled."), text);
        assertFalse(Files.exists(target), text);
    }

    @Test
    void overwriteDecisionCreatesOutput() throws Exception {
        writeTar("full.tar", full(100, "S-20260914_120000"));
        Path target = archive.resolve("created");
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n" + target + "\n1\n\n"),
                    new PrintStream(output, true))).exportArchive();
        } finally {
            System.setOut(previous);
        }
        String text = output.toString();
        assertTrue(Files.isDirectory(target), text);
        assertTrue(text.contains("Done: "), text);
    }

    @Test
    void selectingDiffWithDuplicateFullsAllowsIdenticalAndRejectsConflicts() throws Exception {
        writeTar("a-full.tar", full(100, "S-20260914_120000"));
        writeTar("b-full.tar", full(100, "S-20260914_120000"));
        writeTar("diff.tar", diff(200, 100, "S-20260914_130000"));

        var okOut = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(okOut, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n"),
                    new PrintStream(okOut, true))).verifyArchives();
        } finally {
            System.setOut(previous);
        }
        assertTrue(okOut.toString().contains("OK — no errors"), okOut.toString());

        ArchiveSnapshot conflict = full(100, "S-20260914_120000");
        conflict.world = "other-world";
        writeTar("b-full.tar", conflict);

        var badOut = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(badOut, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("1\n"),
                    new PrintStream(badOut, true))).verifyArchives();
        } finally {
            System.setOut(previous);
        }
        String text = badOut.toString();
        assertTrue(text.contains("a-full.tar"), text);
        assertTrue(text.contains("b-full.tar"), text);
        assertFalse(text.contains("OK — no errors"), text);
    }

    @Test
    void restoreInteractionCatchesRuntimeExceptionFromOpener() {
        var err = new ByteArrayOutputStream();
        PrintStream previousErr = System.err;
        try {
            System.setErr(new PrintStream(err, true));
            var flow = RestoreInteraction.run(
                    new ConsolePrompt(new StringReader(""), new PrintStream(new ByteArrayOutputStream(), true)),
                    () -> { throw new IllegalArgumentException("corrupt metadata"); },
                    archive.resolve("out"),
                    3,
                    "Restoring...",
                    "Restore failed: ");
            assertEquals(RestoreInteraction.Flow.CANCEL, flow);
        } finally {
            System.setErr(previousErr);
        }
        assertTrue(err.toString().contains("Restore failed: corrupt metadata"), err.toString());
    }

    @Test
    void archiveSelectionPaginatesPreservesPageAndSelectsSecondPageArchive() throws Exception {
        writeTar("S-20260914_100000[full].tar", full(100, "S-20260914_100000"));
        writeTar("S-20260914_110000[full].tar", full(200, "S-20260914_110000"));
        writeTar("S-20260914_120000[full].tar", full(300, "S-20260914_120000"));

        var verifyOut = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(verifyOut, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("n\n3\n"),
                    new PrintStream(verifyOut, true)), 2).verifyArchives();
        } finally {
            System.setOut(previous);
        }
        String verifyText = verifyOut.toString();
        assertTrue(verifyText.contains("Page 1/2 (showing #1-#2 of 3):"), verifyText);
        assertTrue(verifyText.contains("Page 2/2 (showing #3-#3 of 3):"), verifyText);
        assertTrue(verifyText.contains("OK — no errors"), verifyText);

        var exportOut = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(exportOut, true));
            new ArchiveTui(archive, archive, new ConsolePrompt(new StringReader("n\n3\n0\n0\n"),
                    new PrintStream(exportOut, true)), 2).exportArchive();
        } finally {
            System.setOut(previous);
        }
        String exportText = exportOut.toString();
        int afterPrompt = exportText.indexOf("World save directory");
        assertTrue(exportText.indexOf("Page 2/2 (showing #3-#3 of 3):", afterPrompt) > afterPrompt,
                "exportArchive must preserve page 2 when backing out of path prompt: " + exportText);
    }

    private void writeTar(String name, ArchiveSnapshot metadata) throws Exception {
        try (var output = Files.newOutputStream(archive.resolve(name));
                var writer = new TarWriter(output)) {
            writer.putEntry("snapshot.bin", ArchiveSnapshotCodec.encode(metadata));
        }
    }

    private static ArchiveSnapshot full(long epoch, String sourceId) {
        ArchiveSnapshot metadata = new ArchiveSnapshot();
        metadata.type = "full";
        metadata.epoch = epoch;
        metadata.sourceSnapshotId = sourceId;
        return metadata;
    }

    private static ArchiveSnapshot diff(long epoch, long baseEpoch, String sourceId) {
        ArchiveSnapshot metadata = new ArchiveSnapshot();
        metadata.type = "diff";
        metadata.epoch = epoch;
        metadata.baseEpoch = baseEpoch;
        metadata.sourceSnapshotId = sourceId;
        return metadata;
    }
}

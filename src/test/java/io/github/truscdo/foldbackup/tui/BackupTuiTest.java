package io.github.truscdo.foldbackup.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.StringReader;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class BackupTuiTest {
    @TempDir
    Path root;

    @Test
    void createSnapshotRefreshesPreviouslyInitializedList() throws Exception {
        Path world = Files.createDirectory(root.resolve("world"));
        Files.writeString(world.resolve("level.dat"), "world data");
        Path store = root.resolve("store");
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            String input = "1\n6\n" + world + "\n\n\n1\n0\n";
            new BackupTui(store, store, new ConsolePrompt(new StringReader(input), System.out)).run();
        } finally { System.setOut(previous); }
        assertTrue(output.toString().contains("No snapshots found."));
        assertTrue(output.toString().contains("Created snapshot"));
        assertTrue(output.toString().contains("Snapshots (1):"), output.toString());
    }

    @Test
    void cancellingSnapshotCreationDoesNotInitializeStore() throws Exception {
        Path store = root.resolve("store");
        for (String input : new String[] {
                "6\n\n0\n",
                "6\n",
                "6\nworld\n0\n\n0\n",
                "6\nworld\n",
                "6\nworld\n\n0\n0\n\n0\n",
                "6\nworld\n\n"
        }) {
            new BackupTui(store, store, new ConsolePrompt(new StringReader(input), System.out)).run();
            assertFalse(Files.exists(store), "store should not exist for input: " + input.replace("\n", "\\n"));
        }
    }

    @Test
    void createSnapshotSupportsExtraExcludesInvalidRetryAndBackNavigation() throws Exception {
        Path world = Files.createDirectory(root.resolve("world-tui-excludes"));
        Files.writeString(world.resolve("level.dat"), "world data");
        Files.writeString(world.resolve("session.lock"), "lock");
        Files.createDirectories(world.resolve("data"));
        Files.writeString(world.resolve("data/DistantHorizons.sqlite"), "dh");
        Files.writeString(world.resolve("data/foo.tmp"), "foo");
        Files.writeString(world.resolve("data/bar.tmp"), "bar");
        Files.writeString(world.resolve("data/keep.dat"), "keep");
        Files.createDirectories(world.resolve("data/cache/nested"));
        Files.writeString(world.resolve("data/cache/nested/file.bin"), "ignored dir");
        Files.writeString(world.resolve("cache"), "file named cache");
        Path store = root.resolve("store-tui-excludes");

        // Enter 6 -> enter wrong world -> 0 at extra excludes (back to world) -> enter real world
        // -> invalid excludes (/region, {a,b) -> enter first exclude list -> 0 at threads (back to excludes)
        // -> enter final comma-separated excludes -> Enter (auto threads) -> exit (0)
        String input = "6\nwrong-world\n0\n"
                + world + "\n"
                + "/region\n{a,b\n"
                + "**/DistantHorizons.sqlite\n"
                + "0\n"
                + "**/DistantHorizons.sqlite, **/{foo,bar}.tmp, **/cache/\n"
                + "\n0\n";
        String text = runTui(store, input);

        assertTrue(text.contains("Default excludes: **/session.lock, **/backups, **/.backups, **/*.wip"), text);
        assertTrue(text.contains("Extra excludes: **/DistantHorizons.sqlite, **/{foo,bar}.tmp, **/cache/"), text);
        assertTrue(text.contains("Created snapshot"), text);

        var latest = new io.github.truscdo.foldbackup.core.store.SnapshotStore(store).loadLatestSnapshot();
        assertNotNull(latest);
        var files = latest.getExtraFiles().stream()
                .map(io.github.truscdo.foldbackup.core.store.FileEntry::getFilename)
                .collect(java.util.stream.Collectors.toSet());
        assertEquals(java.util.Set.of("level.dat", "data/keep.dat", "cache"), files);
    }

    @Test
    void diffThreadSelectionValidatesInputAndReturnsToBaseSelection() throws Exception {
        Path online = Files.createDirectory(root.resolve("online-diff"));
        Path archive = Files.createDirectory(root.resolve("archive-diff"));
        var store = new io.github.truscdo.foldbackup.core.store.SnapshotStore(online);
        store.saveSnapshot(new io.github.truscdo.foldbackup.core.store.SnapshotManifest("S-20260917_100000", 1000, "world"));
        store.saveSnapshot(new io.github.truscdo.foldbackup.core.store.SnapshotManifest("S-20260917_110000", 2000, "world"));
        // Newest target, diff, base, back from threads, base again, invalid values, two threads, confirm.
        String input = "5\n1\n1\n1\n0\n1\nbad\n-1\n2\n1\n0\n";
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new BackupTui(online, archive, new ConsolePrompt(new StringReader(input), System.out)).run();
        } finally { System.setOut(previous); }
        assertTrue(output.toString().contains("Threads must be a positive integer."));
        assertTrue(output.toString().contains("Threads: 2"));
        assertTrue(Files.exists(archive.resolve("S-20260917_100000[S-20260917_110000].tar")), output.toString());
    }

    @Test
    void archiveCreationWritesIntoArchiveRoot() throws Exception {
        Path online = Files.createDirectory(root.resolve("online"));
        Path archive = Files.createDirectory(root.resolve("archive"));
        var store = new io.github.truscdo.foldbackup.core.store.SnapshotStore(online);
        store.saveSnapshot(new io.github.truscdo.foldbackup.core.store.SnapshotManifest(
                "S-20260914_120000", 1789358400L, "world"));
        // Create archive -> target -> full -> verbatim -> confirm -> exit.
        String input = "5\n1\n2\n2\n\n1\n0\n";
        new BackupTui(online, archive, new ConsolePrompt(new StringReader(input), System.out)).run();
        assertEquals(1, io.github.truscdo.foldbackup.core.archive.ArchiveTarScanner.fulls(
                io.github.truscdo.foldbackup.core.archive.ArchiveTarScanner.scan(archive)).size());
    }

    @Test
    void menuPlacesArchiveCreationUnderSnapshotRepositoryAndShowsNoDisabledEntries() throws Exception {
        Path snapshotRepo = Files.createDirectory(root.resolve("snapshot-menu"));
        Path archive = Files.createDirectory(root.resolve("archive-menu"));
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new BackupTui(snapshotRepo, archive, new ConsolePrompt(new StringReader("0\n"), System.out)).run();
        } finally {
            System.setOut(previous);
        }

        String text = output.toString();
        int snapshotMenu = text.indexOf("Snapshot repository");
        int menuSeparator = text.indexOf("----------------------------------------", snapshotMenu);
        int pinSnapshot = text.indexOf("4. Pin / unpin snapshot");
        int createArchive = text.indexOf("5. Create archive");
        int createSnapshot = text.indexOf("6. Create snapshot from world save");
        assertTrue(snapshotMenu >= 0 && pinSnapshot > snapshotMenu && pinSnapshot < createArchive
                && createArchive < createSnapshot && createSnapshot < menuSeparator,
                "pin, archive creation and snapshot creation belong to the snapshot repository menu");
        assertTrue(text.contains("Archive directory"));
        assertTrue(text.contains("7. Export archive as world save"));
        assertTrue(text.contains("8. Import all archives into snapshot repository"));
        assertFalse(text.contains("[disabled]"), "both roots are always configured");
    }

    @Test
    void archiveOperationsNeverInitializeOnlineStoreUntilConfirmed() throws Exception {
        Path online = Files.createDirectory(root.resolve("online"));
        Path archive = Files.createDirectory(root.resolve("archive"));
        // Import cancelled at the confirmation prompt; verify an empty archive root.
        new BackupTui(online, archive, new ConsolePrompt(new StringReader("8\n0\n"), System.out)).run();
        new BackupTui(online, archive, new ConsolePrompt(new StringReader("9\n0\n"), System.out)).run();
        try (var entries = Files.list(online)) {
            assertEquals(0, entries.count());
        }
        try (var entries = Files.list(archive)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void invalidInputAndExitDoNotInitializeStore() throws Exception {
        var prompt = new ConsolePrompt(new StringReader("invalid\n10\n0\n"), System.out);
        new BackupTui(root, root, prompt).run();
        try (var entries = Files.list(root)) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void pinAndUnpinMenuTogglesSnapshotPinnedState() throws Exception {
        Path store = createSnapshotStore();
        String snapId = new io.github.truscdo.foldbackup.core.store.SnapshotStore(store)
                .loadLatestSnapshot().getSnapshotId();

        String text = runTui(store, "4\n1\n1\n4\n1\n0\n");

        assertTrue(text.contains("Pinned snapshot " + snapId), text);
        assertTrue(text.contains(snapId + " [PIN]"), text);
        assertTrue(text.contains("Unpinned snapshot " + snapId), text);
        assertFalse(new io.github.truscdo.foldbackup.core.store.SnapshotStore(store)
                .loadLatestSnapshot().isPinned());
    }

    @Test
    void selectingOnlineOperationInitializesStore() throws Exception {
        var prompt = new ConsolePrompt(new StringReader("1\n0\n"),
                new PrintStream(new ByteArrayOutputStream()));
        new BackupTui(root, root, prompt).run();
        try (var entries = Files.list(root)) {
            assertTrue(entries.findAny().isPresent(), "online operation must open the store");
        }
    }

    // ──────────────────────────────────────────────
    // 目录导出（检查 → 统计 → 决策 → 执行）
    // ──────────────────────────────────────────────

    /** Creates a store with one real snapshot: level.dat plus one Region file. */
    private Path createSnapshotStore() throws Exception {
        Path world = Files.createDirectory(root.resolve("export-source"));
        Files.createDirectories(world.resolve("region"));
        Files.writeString(world.resolve("level.dat"), "world metadata");
        var region = new io.github.truscdo.foldbackup.core.format.Region(0, 0, 0);
        region.setChunk(0, new io.github.truscdo.foldbackup.core.format.ChunkData(new byte[] {1, 2, 3}, 0, 0));
        io.github.truscdo.foldbackup.core.format.AnvilTestSupport.writeRegionAnvil(
                world.resolve("region/r.0.0.mca"), region, 6);
        Path store = root.resolve("export-store");
        io.github.truscdo.foldbackup.cli.SnapshotCreation.create(world, store, 1, event -> { });
        return store;
    }

    private String runTui(Path store, String input) {
        return runTui(store, PagedConsoleList.DEFAULT_PAGE_SIZE, input);
    }

    private String runTui(Path store, int pageSize, String input) {
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            new BackupTui(store, root.resolve("export-archive"),
                    new ConsolePrompt(new StringReader(input), System.out), pageSize).run();
        } finally {
            System.setOut(previous);
        }
        return output.toString();
    }

    @Test
    void exportDirectoryShowsCheckProgressAndWritesSave() throws Exception {
        Path store = createSnapshotStore();
        Path output = root.resolve("exported-world");

        String text = runTui(store, "2\n1\n2\n" + output + "\n1\n\n0\n");

        assertTrue(Files.isRegularFile(output.resolve("level.dat")), text);
        assertTrue(Files.isRegularFile(output.resolve("region/r.0.0.mca")), text);
        assertTrue(text.contains("Checking"), "the check phase reports progress: " + text);
        assertTrue(text.contains("Changes:  1 region(s), 1 file(s)"), text);
        assertTrue(text.contains("Done: "), text);
    }

    @Test
    void blankAtDecisionReturnsToPathWithoutExporting() throws Exception {
        Path store = createSnapshotStore();
        Path output = root.resolve("not-exported");

        String text = runTui(store, "2\n1\n2\n" + output + "\n\n0\n0\n0\n");

        assertFalse(Files.exists(output), text);
        assertTrue(text.contains("Target:"), text);
        assertFalse(text.contains("Done: "), text);
    }

    @Test
    void decisionTwoDeletesUnlistedContentAndDecisionOneKeepsIt() throws Exception {
        Path store = createSnapshotStore();
        Path output = root.resolve("existing-world");
        runTui(store, "2\n1\n2\n" + output + "\n1\n\n0\n");

        Path extra = output.resolve("data/extra.txt");
        Files.createDirectories(extra.getParent());
        Files.writeString(extra, "extra");

        String deleted = runTui(store, "2\n1\n2\n" + output + "\n2\n\n0\n");
        assertFalse(Files.exists(extra), deleted);
        assertTrue(deleted.contains("Deletion: 1 candidate(s)"), deleted);
        assertTrue(deleted.contains("deleted extra: true"), deleted);

        Path kept = output.resolve("data-kept/keep.txt");
        Files.createDirectories(kept.getParent());
        Files.writeString(kept, "keep");
        String keeping = runTui(store, "2\n1\n2\n" + output + "\n1\n\n0\n");
        assertTrue(Files.exists(kept), keeping);
        assertTrue(keeping.contains("deleted extra: false"), keeping);
    }

    @Test
    void deleteMenuSupportsMultiSelectWithPinInterceptionAndReclamationEstimate() throws Exception {
        Path online = Files.createDirectory(root.resolve("online-multi-delete"));
        var store = new io.github.truscdo.foldbackup.core.store.SnapshotStore(online);
        long mb = 1024L * 1024L;
        String h1 = io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex("b1".getBytes());
        String hs = io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex("bs".getBytes());
        String h2 = io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex("b2".getBytes());
        String h3 = io.github.truscdo.foldbackup.core.HashUtil.xxHash128Hex("b3".getBytes());
        var s1 = new io.github.truscdo.foldbackup.core.store.SnapshotManifest("S-20260917_100000", 1000L, "world");
        s1.addExtraFile(new io.github.truscdo.foldbackup.core.store.FileEntry("a", h1, "blobs/" + h1.substring(0, 2) + "/" + h1 + ".zst", 10 * mb, 20 * mb));
        s1.addExtraFile(new io.github.truscdo.foldbackup.core.store.FileEntry("shared", hs, "blobs/" + hs.substring(0, 2) + "/" + hs + ".zst", 15 * mb, 30 * mb));
        s1.getSummary().setExtraFilesTotal(2);
        s1.getSummary().setTotalCompressedBytes(25 * mb);
        var s2 = new io.github.truscdo.foldbackup.core.store.SnapshotManifest("S-20260917_110000", 2000L, "world");
        s2.addExtraFile(new io.github.truscdo.foldbackup.core.store.FileEntry("b", h2, "blobs/" + h2.substring(0, 2) + "/" + h2 + ".zst", 5 * mb, 10 * mb));
        s2.addExtraFile(new io.github.truscdo.foldbackup.core.store.FileEntry("shared", hs, "blobs/" + hs.substring(0, 2) + "/" + hs + ".zst", 15 * mb, 30 * mb));
        s2.getSummary().setExtraFilesTotal(2);
        s2.getSummary().setTotalCompressedBytes(20 * mb);
        var s3 = new io.github.truscdo.foldbackup.core.store.SnapshotManifest("S-20260917_120000", 3000L, "world");
        s3.addExtraFile(new io.github.truscdo.foldbackup.core.store.FileEntry("c", h3, "blobs/" + h3.substring(0, 2) + "/" + h3 + ".zst", 8 * mb, 16 * mb));
        s3.getSummary().setExtraFilesTotal(1);
        s3.getSummary().setTotalCompressedBytes(8 * mb);
        store.saveSnapshot(s1);
        store.saveSnapshot(s2);
        store.saveSnapshot(s3);
        store.setPinned(3000L, true); // Row #1 is pinned

        // Enter delete (3) -> try 1-3 (blocked by pinned #1, stays in loop) -> enter 2-3 -> confirm (1) -> exit (0)
        String text = runTui(online, "3\n1-3\n2-3\n1\n0\n");

        assertTrue(text.contains("Cannot delete pinned snapshot(s):"), text);
        assertTrue(text.contains("#1 S-20260917_120000 [PIN]"), text);
        assertTrue(text.contains("Individual unique sum:    15.0M"), text);
        assertTrue(text.contains("Shared only among them:   15.0M"), text);
        assertTrue(text.contains("Total space to reclaim:   30.0M"), text);
        assertTrue(text.contains("Deleted 2 snapshot(s): S-20260917_110000, S-20260917_100000"), text);
        assertEquals(java.util.List.of("S-20260917_120000"),
                new io.github.truscdo.foldbackup.core.store.SnapshotStore(online).listSnapshots());
    }

    @Test
    void listSnapshotsSupportsPagingNavigationAndShowAll() throws Exception {
        Path store = createMultiSnapshotStore("tui-list-paged", 5, -1);

        // Browse pages: 1 -> n -> p -> g 3 -> 0 (back to menu) -> 1 -> a (show all) -> 0 (exit)
        String text = runTui(store, 2, "1\nn\np\ng 3\n0\n1\na\n0\n");

        assertTrue(text.contains("Snapshots (5) - Page 1/3 (showing #1-#2):"), text);
        assertTrue(text.contains("Snapshots (5) - Page 2/3 (showing #3-#4):"), text);
        assertTrue(text.contains("Snapshots (5) - Page 3/3 (showing #5-#5):"), text);
        assertTrue(text.contains("Snapshots (5):"), text);
        assertTrue(text.contains("5  S-20260917_100001"), text);
    }

    @Test
    void deleteMenuPaginatesSupportsCrossPageSelectionAndPreservesPageOnPinBlock() throws Exception {
        // #1=100005, #2=100004, #3=100003, #4=100002 (PIN), #5=100001
        Path store = createMultiSnapshotStore("tui-delete-paged", 5, 2000L);

        // Enter delete (3) -> next page (n -> Page 2/3) -> try 3-4 (blocked by pinned #4, stays on Page 2/3)
        // -> cross-page selection 2,5 -> confirm (1) -> exit (0)
        String text = runTui(store, 2, "3\nn\n3-4\n2,5\n1\n0\n");

        assertTrue(text.contains("Cannot delete pinned snapshot(s):"), text);
        assertTrue(text.contains("#4 S-20260917_100002 [PIN]"), text);
        int blockIdx = text.indexOf("Cannot delete pinned snapshot(s):");
        assertTrue(text.indexOf("Page 2/3 (showing #3-#4 of 5):", blockIdx) > blockIdx,
                "must stay on page 2 after pin block: " + text);
        assertTrue(text.contains("Deleted 2 snapshot(s): S-20260917_100004, S-20260917_100001"), text);
        assertEquals(java.util.List.of("S-20260917_100005", "S-20260917_100003", "S-20260917_100002"),
                new io.github.truscdo.foldbackup.core.store.SnapshotStore(store).listSnapshots());
    }

    @Test
    void exportPinAndArchiveCreateSupportPagingAndGlobalIndices() throws Exception {
        // #1=100005, #2=100004, #3=100003, #4=100002, #5=100001
        Path online = createMultiSnapshotStore("tui-actions-paged", 5, -1);
        Path archive = Files.createDirectory(root.resolve("tui-actions-archive"));
        var output = new ByteArrayOutputStream();
        PrintStream previous = System.out;
        try {
            System.setOut(new PrintStream(output, true));
            // 1) Pin (#4 on page 2): 4 -> n -> 4
            // 2) Export back-navigation preserves page 3: 2 -> n -> n -> 5 -> 1(zip) -> 0(zip choice) -> 0(select) -> 0(menu)
            // 3) Create diff archive (target #1 picked from page 3, base #4 picked from base page 2):
            //    5 -> g 3 -> 1(#1) -> 1(diff) -> n -> 4(base #4 = 100001) -> \n -> 1 -> 0
            String input = "4\nn\n4\n2\nn\nn\n5\n1\n0\n0\n0\n5\ng 3\n1\n1\nn\n4\n\n1\n0\n";
            new BackupTui(online, archive, new ConsolePrompt(new StringReader(input), System.out), 2).run();
        } finally {
            System.setOut(previous);
        }

        String text = output.toString();
        assertTrue(text.contains("Pinned snapshot S-20260917_100002"), text);
        assertTrue(new io.github.truscdo.foldbackup.core.store.SnapshotStore(online)
                .loadSnapshot(2000L).isPinned());

        int afterZipBack = text.indexOf("Package as zip?");
        assertTrue(text.indexOf("Page 3/3 (showing #5-#5 of 5):", afterZipBack) > afterZipBack,
                "export must stay on page 3 when backing out of zip choice: " + text);

        assertTrue(text.contains("Page 2/2 (showing #3-#4 of 4):"), text);
        assertTrue(Files.exists(archive.resolve("S-20260917_100001[S-20260917_100005].tar")), text);
    }

    private Path createMultiSnapshotStore(String name, int count, long pinnedEpoch) throws Exception {
        Path storeDir = Files.createDirectory(root.resolve(name));
        var store = new io.github.truscdo.foldbackup.core.store.SnapshotStore(storeDir);
        long mb = 1024L * 1024L;
        for (int i = 1; i <= count; i++) {
            long epoch = i * 1000L;
            String id = String.format("S-20260917_%06d", 100000 + i);
            var sn = new io.github.truscdo.foldbackup.core.store.SnapshotManifest(id, epoch, "world");
            sn.getSummary().setTotalCompressedBytes(i * mb);
            store.saveSnapshot(sn);
            if (epoch == pinnedEpoch) {
                store.setPinned(epoch, true);
            }
        }
        return storeDir;
    }
}

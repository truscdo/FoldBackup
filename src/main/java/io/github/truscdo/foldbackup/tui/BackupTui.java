package io.github.truscdo.foldbackup.tui;

import io.github.truscdo.foldbackup.cli.SnapshotCreation;
import io.github.truscdo.foldbackup.core.BackupExporter;
import io.github.truscdo.foldbackup.core.FormatUtil;
import io.github.truscdo.foldbackup.core.backup.BackupFilter;
import io.github.truscdo.foldbackup.core.store.BlobMaintenance;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotReclamationEstimator;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.core.archive.ArchiveDefaults;
import io.github.truscdo.foldbackup.core.archive.ArchiveCreator;

import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.console.ProgressPrinter;
import io.github.truscdo.foldbackup.core.console.SnapshotTablePrinter;
import io.github.truscdo.foldbackup.core.export.SnapshotZipExport;
import io.github.truscdo.foldbackup.core.restore.SnapshotRestoreSource;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 交互式 TUI（终端用户界面），用于备份管理。
 * <p>
 * 提供编号菜单界面，用于列出和导出快照，无需记住 CLI 参数。
 * 可由用户按 README 提供的内容创建启动脚本，或直接运行 {@code tui} 子命令。
 * <p>
 * 快照仓库目录与归档目录均由调用方显式指定且不允许为空，
 * 仓库在选择操作后才初始化。
 */
public class BackupTui {

    private final Path snapshotRoot;
    private final Path archiveRoot;
    private final ArchiveTui archiveOperations;
    private final ConsolePrompt prompt;
    private final int pageSize;

    private record StoreContext(SnapshotStore snapshotManager, BlobStore blobStore, BackupExporter exporter) {}

    public BackupTui(Path snapshotRoot, Path archiveRoot, ConsolePrompt prompt) {
        this(snapshotRoot, archiveRoot, prompt, PagedConsoleList.DEFAULT_PAGE_SIZE);
    }

    BackupTui(Path snapshotRoot, Path archiveRoot, ConsolePrompt prompt, int pageSize) {
        if (pageSize < 1) {
            throw new IllegalArgumentException("pageSize must be >= 1: " + pageSize);
        }
        this.snapshotRoot = Objects.requireNonNull(snapshotRoot, "snapshotRoot");
        this.archiveRoot = Objects.requireNonNull(archiveRoot, "archiveRoot");
        this.prompt = Objects.requireNonNull(prompt, "prompt");
        this.pageSize = pageSize;
        this.archiveOperations = new ArchiveTui(archiveRoot, snapshotRoot, prompt, pageSize);
    }

    private StoreContext openStore() throws IOException {
        var store = new SnapshotStore(snapshotRoot);
        var blobs = new BlobStore(snapshotRoot, ArchiveDefaults.EXPORT_LEVEL);
        var backupExporter = new BackupExporter(store);
        return new StoreContext(store, blobs, backupExporter);
    }

    private void runStoreTask(Consumer<StoreContext> task) {
        try {
            task.accept(openStore());
        } catch (IOException e) {
            System.err.println("Error loading snapshot repository: " + e.getMessage());
        }
    }


    // ──────────────────────────────────────────────
    // 入口
    // ──────────────────────────────────────────────

    /**
     * TUI 入口——接收调用方指定的快照仓库目录与归档目录，两者都必须提供。
     * 由 {@code BackupCli} 在 {@code tui} 分发时调用。
     */
    public static void launch(Path snapshotRoot, Path archiveRoot) {
        LogUtil.setPlatform(LogUtil.Platform.TUI);

        var prompt = new ConsolePrompt(new java.io.InputStreamReader(System.in), System.out);
        new BackupTui(snapshotRoot, archiveRoot, prompt).run();
    }

    // ──────────────────────────────────────────────
    // 主循环
    // ──────────────────────────────────────────────

    public void run() {
        System.out.println();
        System.out.println("========================================");
        System.out.println("  FoldBackup - Backup Management Tool");
        printRootStatus();
        System.out.println("========================================");
        System.out.println();

        while (true) {
            printMenu();
            System.out.println("  0. Exit");
            System.out.print("Enter a number: ");

            String line = prompt.readLine("");
            if (line == null) { // EOF：stdin 关闭，优雅退出
                System.out.println("Goodbye!");
                return;
            }
            line = line.trim();
            int choice;
            try {
                choice = Integer.parseInt(line);
            } catch (NumberFormatException e) {
                System.out.println("Please enter a number.\n");
                continue;
            }

            switch (choice) {
                case 1 -> runStoreTask(this::listSnapshots);
                case 2 -> runStoreTask(this::exportWorld);
                case 3 -> runStoreTask(this::deleteSnapshot);
                case 4 -> runStoreTask(this::togglePinSnapshot);
                case 5 -> runStoreTask(this::createArchive);
                case 6 -> createSnapshot();
                case 7 -> archiveOperations.exportArchive();
                case 8 -> archiveOperations.importArchives();
                case 9 -> archiveOperations.verifyArchives();
                case 0 -> {
                    System.out.println("Goodbye!");
                    return;
                }
                default -> System.out.println("Invalid choice. Choose a displayed option or 0 to exit.\n");
            }
        }
    }

    private void printRootStatus() {
        System.out.println("  Snapshot repository: " + snapshotRoot.toAbsolutePath().normalize());
        System.out.println("  Archive directory:   " + archiveRoot.toAbsolutePath().normalize());
    }

    private void printMenu() {
        System.out.println("Snapshot repository");
        System.out.println("  1. List snapshots");
        System.out.println("  2. Export snapshot as world save");
        System.out.println("  3. Delete snapshot");
        System.out.println("  4. Pin / unpin snapshot");
        System.out.println("  5. Create archive");
        System.out.println("  6. Create snapshot from world save");
        System.out.println();
        System.out.println("----------------------------------------");
        System.out.println();
        System.out.println("Archive directory");
        System.out.println("  7. Export archive as world save");
        System.out.println("  8. Import all archives into snapshot repository");
        System.out.println("  9. Verify archives");
        System.out.println();
    }

    // ──────────────────────────────────────────────
    // 列表
    // ──────────────────────────────────────────────

    private void createSnapshot() {
        while (true) {
            String input = prompt.readLine("World save directory (Enter = back): ");
            if (input == null || input.isBlank()) return;
            String worldInput = input.trim();

            while (true) {
                ConsolePrompt.ExcludeInput excludes = prompt.readExtraExcludes();
                if (excludes.eof()) return;
                if (excludes.back()) break;

                int threads = prompt.readThreadCount();
                if (threads == ConsolePrompt.EOF) return;
                if (threads == ConsolePrompt.BACK) continue;

                BackupFilter filter = BackupFilter.defaultsWith(excludes.patterns());
                System.out.println("Snapshot repository: " + snapshotRoot);
                if (!excludes.patterns().isEmpty()) {
                    System.out.println("Extra excludes: " + String.join(", ", excludes.patterns()));
                }
                System.out.println("The world save must be closed before creating a snapshot.");
                try {
                    SnapshotManifest snapshot;
                    try (var progress = new ProgressPrinter(System.out)) {
                        snapshot = SnapshotCreation.create(
                                Path.of(worldInput), snapshotRoot, filter, threads, progress.onProgress());
                    }
                    System.out.println(SnapshotCreation.summary(snapshot, snapshotRoot));
                } catch (IOException | RuntimeException e) {
                    System.err.println("Error creating snapshot: " + e.getMessage());
                }
                return;
            }
        }
    }

    private void listSnapshots(StoreContext store) {
        BackupExporter.SnapshotListView view = store.exporter().listSnapshotsWithSummary();
        List<BackupExporter.SnapshotInfo> snapshots = view.snapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots found.\n");
            return;
        }

        PagedConsoleList.browse(
                prompt,
                System.out,
                snapshots,
                pageSize,
                slice -> {
                    System.out.println();
                    if (slice.isMultiPage()) {
                        System.out.println("Snapshots (" + slice.totalItems() + ") - Page "
                                + slice.page() + "/" + slice.totalPages()
                                + " (showing #" + slice.startIndex() + "-#" + slice.endIndex() + "):");
                    } else {
                        System.out.println("Snapshots (" + slice.totalItems() + "):");
                    }
                    SnapshotTablePrinter.printSummary(view.summary(), System.out);
                    System.out.println();
                },
                (slice, out) -> SnapshotTablePrinter.printListPage(snapshots, slice, out),
                out -> SnapshotTablePrinter.printList(snapshots, out));
    }

    // ──────────────────────────────────────────────
    // 导出
    // ──────────────────────────────────────────────

    private void exportWorld(StoreContext store) {
        List<BackupExporter.SnapshotInfo> snapshots = store.exporter().listSnapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots to export.\n");
            return;
        }

        int currentPage = 1;
        while (true) {
            var picked = PagedConsoleList.selectSingle(
                    prompt,
                    System.out,
                    snapshots,
                    pageSize,
                    currentPage,
                    "Select a snapshot by number (0 = back): ",
                    "Select a snapshot by number",
                    (slice, out) -> SnapshotTablePrinter.printSelectionPage(snapshots, slice, out));
            if (picked.eof() || picked.back()) {
                return;
            }
            currentPage = picked.currentPage();
            BackupExporter.SnapshotInfo selected = snapshots.get(picked.index() - 1);

            // 0 here returns to snapshot selection.
            while (true) {
                System.out.println();
                int zipChoice = prompt.readInt(
                        "Package as zip? (1 = yes, 2 = no, 0 = back): ", 0, 2);
                if (zipChoice <= 0) {
                    break;
                }
                boolean zip = zipChoice == 1;

                // 0 here returns to the ZIP choice.
                while (true) {
                    Path defaultOutput = zip
                            ? ArchiveDefaults.worldExportZip(selected.id)
                            : ArchiveDefaults.worldExport(selected.id);
                    RestoreInteraction.OutputPath choice = RestoreInteraction.promptOutputPath(
                            prompt, zip ? "Output zip path" : "Output directory", defaultOutput);
                    if (choice.isEof()) {
                        return;
                    }
                    if (choice.isBack()) {
                        break;
                    }
                    Path outputPath = choice.path();

                    if (!zip) {
                        var flow = exportDirectory(store, selected, outputPath);
                        if (flow == RestoreInteraction.Flow.CANCEL) {
                            System.out.println("Export cancelled.\n");
                            return;
                        }
                        if (flow == RestoreInteraction.Flow.DONE) return;
                        continue;
                    }

                    Path zipTarget;
                    try {
                        zipTarget = SnapshotZipExport.resolveTarget(outputPath);
                    } catch (IOException e) {
                        System.out.println("Invalid output path: " + e.getMessage() + "\n");
                        continue;
                    }

                    int threads = prompt.readThreadCount();
                    if (threads == ConsolePrompt.EOF) return;
                    if (threads == ConsolePrompt.BACK) continue;

                    System.out.println();
                    System.out.println("Summary:");
                    System.out.println("  Snapshot: " + selected.id);
                    System.out.println("  Format:   MCA (.mca)");
                    System.out.println("  Zip:      yes");
                    System.out.println("  Threads:  " + (threads > 0 ? threads : "auto"));
                    System.out.println("  Output:   " + zipTarget);
                    System.out.println();

                    int confirm = prompt.readInt(
                            "Proceed? (1 = confirm, 2 = cancel to main menu, 0 = back): ", 0, 2);
                    if (confirm == 2) {
                        System.out.println("Export cancelled.\n");
                        return;
                    }
                    if (confirm <= 0) {
                        continue;
                    }

                    System.out.println("Exporting...");
                    try {
                        Path result;
                        try (var progress = new ProgressPrinter(System.out)) {
                            result = SnapshotZipExport.export(store.snapshotManager(), store.blobStore(),
                                    selected.id, zipTarget, threads, progress.onProgress());
                        }
                        System.out.println("Done: " + result.toAbsolutePath().normalize() + "\n");
                    } catch (IOException | RuntimeException e) {
                        System.err.println("Export failed: " + e.getMessage() + "\n");
                    }
                    return;
                }
            }
        }
    }

    // ──────────────────────────────────────────────
    // 目录导出（检查 → 统计 → 决策 → 线程数 → 执行）
    // ──────────────────────────────────────────────

    private RestoreInteraction.Flow exportDirectory(
            StoreContext store, BackupExporter.SnapshotInfo selected, Path outputPath) {
        SnapshotManifest manifest;
        try {
            manifest = store.snapshotManager().loadSnapshot(selected.epochSeconds);
        } catch (IOException e) {
            System.err.println("Export failed: " + e.getMessage() + "\n");
            return RestoreInteraction.Flow.CANCEL;
        }
        if (manifest == null) {
            System.err.println("Snapshot not found: " + selected.id + "\n");
            return RestoreInteraction.Flow.CANCEL;
        }
        return RestoreInteraction.run(prompt, () -> new SnapshotRestoreSource(manifest, store.blobStore()),
                outputPath, ArchiveDefaults.EXPORT_LEVEL, "Exporting...", "Export failed: ");
    }

    // ──────────────────────────────────────────────
    // 删除
    // ──────────────────────────────────────────────

    private void deleteSnapshot(StoreContext store) {
        List<BackupExporter.SnapshotInfo> snapshots = store.exporter().listSnapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots to delete.\n");
            return;
        }

        int currentPage = 1;
        while (true) {
            var picked = PagedConsoleList.selectMultiple(
                    prompt,
                    System.out,
                    snapshots,
                    pageSize,
                    currentPage,
                    "Select snapshot(s) to delete (e.g. 5, 4-5, 2,4-5; 0 = back): ",
                    (slice, out) -> SnapshotTablePrinter.printSelectionPage(snapshots, slice, out));
            currentPage = picked.currentPage();
            ConsolePrompt.MultiSelection selection = picked.selection();
            if (selection.eof() || selection.back()) {
                return;
            }

            List<Integer> pinnedIndices = new ArrayList<>();
            List<BackupExporter.SnapshotInfo> selectedSnapshots = new ArrayList<>(selection.indices().size());
            List<Long> selectedEpochs = new ArrayList<>(selection.indices().size());
            for (int rowIndex : selection.indices()) {
                BackupExporter.SnapshotInfo info = snapshots.get(rowIndex - 1);
                if (info.pinned) {
                    pinnedIndices.add(rowIndex);
                }
                selectedSnapshots.add(info);
                selectedEpochs.add(info.epochSeconds);
            }

            if (!pinnedIndices.isEmpty()) {
                System.out.println();
                System.out.println("Cannot delete pinned snapshot(s):");
                for (int rowIndex : pinnedIndices) {
                    BackupExporter.SnapshotInfo info = snapshots.get(rowIndex - 1);
                    System.out.println("  - #" + rowIndex + " " + info.id + " [PIN]");
                }
                System.out.println("Please unpin them first or exclude them from your selection.");
                continue;
            }

            SnapshotReclamationEstimator.SubsetDeletionEstimate estimate =
                    store.exporter().estimateDeletion(selectedEpochs);

            System.out.println();
            System.out.println("WARNING: This will permanently delete " + selectedSnapshots.size() + " snapshot(s):");
            for (SnapshotReclamationEstimator.SnapshotDeletionItem item : estimate.snapshots()) {
                System.out.println("  - " + item.snapshotId()
                        + " (Unique: " + FormatUtil.formatSize(item.uniqueBytes()) + ")");
            }
            System.out.println();
            System.out.println("Space reclamation estimate:");
            System.out.println("  Individual unique sum:    " + FormatUtil.formatSize(estimate.individualUniqueSumBytes()));
            System.out.println("  Shared only among them:   " + FormatUtil.formatSize(estimate.sharedOnlyAmongSelectedBytes()));
            System.out.println("  Total space to reclaim:   " + FormatUtil.formatSize(estimate.totalReclaimBytes())
                    + "  (Repository: " + FormatUtil.formatSize(estimate.repositoryBeforeBytes())
                    + " -> " + FormatUtil.formatSize(estimate.repositoryAfterBytes()) + ")");
            System.out.println();

            int confirm = prompt.readInt(
                    "Are you sure? (1 = confirm, 2 = cancel to main menu, 0 = back): ", 0, 2);
            if (confirm == ConsolePrompt.EOF) {
                return;
            }
            if (confirm == 2) {
                System.out.println("Delete cancelled.\n");
                return;
            }
            if (confirm <= 0) {
                continue;
            }

            System.out.println("Deleting...");
            try {
                BlobMaintenance.GcResult gc = store.snapshotManager().deleteSnapshots(selectedEpochs);
                if (selectedSnapshots.size() == 1) {
                    System.out.println("Snapshot deleted: " + selectedSnapshots.getFirst().id);
                } else {
                    String ids = String.join(", ", selectedSnapshots.stream().map(sn -> sn.id).toList());
                    System.out.println("Deleted " + selectedSnapshots.size() + " snapshot(s): " + ids);
                }
                if (!gc.isClean()) {
                    System.out.println("Warning: cleanup of unused backup files was incomplete (failed="
                            + gc.failedFiles() + ", scanComplete=" + gc.scanComplete() + ").");
                }
                System.out.println();
            } catch (IOException e) {
                System.err.println("Delete failed: " + e.getMessage() + "\n");
            }
            return;
        }
    }

    // ──────────────────────────────────────────────
    // 开启 / 取消快照保护
    // ──────────────────────────────────────────────

    private void togglePinSnapshot(StoreContext store) {
        List<BackupExporter.SnapshotInfo> snapshots = store.exporter().listSnapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots found.\n");
            return;
        }

        var picked = PagedConsoleList.selectSingle(
                prompt,
                System.out,
                snapshots,
                pageSize,
                1,
                "Select a snapshot to pin/unpin by number (0 = back): ",
                "Select a snapshot to pin/unpin by number",
                (slice, out) -> SnapshotTablePrinter.printSelectionPage(snapshots, slice, out));
        if (picked.eof() || picked.back()) {
            return;
        }
        BackupExporter.SnapshotInfo selected = snapshots.get(picked.index() - 1);
        boolean targetPinned = !selected.pinned;
        try {
            store.snapshotManager().setPinned(selected.epochSeconds, targetPinned);
            System.out.println((targetPinned ? "Pinned snapshot " : "Unpinned snapshot ") + selected.id + "\n");
        } catch (IOException e) {
            System.err.println("Failed to update pin state: " + e.getMessage() + "\n");
        }
    }

    private void createArchive(StoreContext store) {
        List<BackupExporter.SnapshotInfo> snapshots = store.exporter().listSnapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots available for archive creation.\n");
            return;
        }

        int currentPage = 1;
        while (true) {
            // 1. Select target snapshot.
            var picked = PagedConsoleList.selectSingle(
                    prompt,
                    System.out,
                    snapshots,
                    pageSize,
                    currentPage,
                    "Select target snapshot by number (0 = back): ",
                    "Select target snapshot by number",
                    (slice, out) -> SnapshotTablePrinter.printSelectionPage(snapshots, slice, out));
            if (picked.eof() || picked.back()) {
                return;
            }
            currentPage = picked.currentPage();
            BackupExporter.SnapshotInfo target = snapshots.get(picked.index() - 1);

            // 0 returns to target selection.
            while (true) {
                System.out.println();
                int typeChoice = prompt.readInt(
                        "Archive type (1 = diff, 2 = full, 0 = back): ", 0, 2);
                if (typeChoice <= 0) {
                    break;
                }

                boolean exitMenu = typeChoice == 1
                        ? selectAndCreateDiff(store, target)
                        : selectAndCreateFull(store, target);
                if (exitMenu) return;
            }
        }
    }

    /** Returns true when the caller should leave the archive create menu. */
    private boolean selectAndCreateDiff(StoreContext store, BackupExporter.SnapshotInfo target) {
        List<BackupExporter.SnapshotInfo> bases = store.exporter().diffBaseCandidates(target.epochSeconds);
        if (bases.isEmpty()) {
            System.out.println("No earlier snapshots can be used as a diff base.\n");
            return false;
        }

        int currentPage = 1;
        while (true) {
            System.out.println();
            System.out.println("Base snapshots earlier than target " + target.id + ":");
            var picked = PagedConsoleList.selectSingle(
                    prompt,
                    System.out,
                    bases,
                    pageSize,
                    currentPage,
                    "Select base snapshot by number (0 = back): ",
                    "Select base snapshot by number",
                    (slice, out) -> SnapshotTablePrinter.printSelectionPage(bases, slice, out));
            if (picked.eof()) return true;
            if (picked.back()) return false;
            currentPage = picked.currentPage();

            BackupExporter.SnapshotInfo base = bases.get(picked.index() - 1);
            var decision = confirmArchiveCreate(threads -> List.of(
                    "  Type:   diff",
                    "  Base:   " + base.id,
                    "  Target: " + target.id,
                    "  Threads: " + (threads > 0 ? threads : "auto"),
                    "  Output: " + archiveRoot));
            if (decision.action() == ArchiveConfirm.BACK) continue;
            if (decision.action() == ArchiveConfirm.LEAVE) return true;

            runArchiveCreate(store, base.epochSeconds, base.id, target.epochSeconds, target.id, true, decision.threads());
            return true;
        }
    }

    /** Returns true when the caller should leave the archive create menu. */
    private boolean selectAndCreateFull(StoreContext store, BackupExporter.SnapshotInfo target) {
        while (true) {
            System.out.println();
            int recompressChoice = prompt.readInt(
                    "Recompress regions at level 19? (1 = yes, 2 = no, 0 = back): ", 0, 2);
            if (recompressChoice <= 0) return false;

            boolean recompress = recompressChoice == 1;
            var decision = confirmArchiveCreate(threads -> List.of(
                    "  Type:       full",
                    "  Target:     " + target.id,
                    "  Recompress: " + (recompress ? "yes (level 19)" : "no (verbatim)")
                            + (recompress && threads > 0 ? ", threads=" + threads : ""),
                    "  Output:     " + archiveRoot));
            if (decision.action() == ArchiveConfirm.BACK) continue;
            if (decision.action() == ArchiveConfirm.LEAVE) return true;

            runArchiveCreate(store, null, null, target.epochSeconds, target.id, recompress, decision.threads());
            return true;
        }
    }

    private enum ArchiveConfirm { PROCEED, BACK, LEAVE }
    private record ArchiveCreateDecision(ArchiveConfirm action, int threads) {}

    /** 提示线程数、打印摘要并读取归档创建最终确认。 */
    private ArchiveCreateDecision confirmArchiveCreate(java.util.function.IntFunction<List<String>> summaryLines) {
        int threads = prompt.readThreadCount();
        if (threads == ConsolePrompt.EOF) return new ArchiveCreateDecision(ArchiveConfirm.LEAVE, 0);
        if (threads == ConsolePrompt.BACK) return new ArchiveCreateDecision(ArchiveConfirm.BACK, 0);

        System.out.println();
        System.out.println("Summary:");
        for (String line : summaryLines.apply(threads)) {
            System.out.println(line);
        }
        System.out.println();
        int confirm = prompt.readInt(
                "Proceed? (1 = confirm, 2 = cancel to main menu, 0 = back): ", 0, 2);
        if (confirm == 2) {
            System.out.println("Archive cancelled.\n");
            return new ArchiveCreateDecision(ArchiveConfirm.LEAVE, 0);
        }
        if (confirm <= 0) return new ArchiveCreateDecision(ArchiveConfirm.BACK, 0);
        return new ArchiveCreateDecision(ArchiveConfirm.PROCEED, threads);
    }

    private void runArchiveCreate(StoreContext store, Long baseEpoch, String baseId,
            long targetEpoch, String targetId, boolean recompress, int threads) {
        var archiveCreator = new ArchiveCreator(
                store.snapshotManager(), store.blobStore(), ArchiveDefaults.ARCHIVE_LEVEL);
        Path outputRoot = archiveRoot;
        try {
            Path result;
            try (var progress = new ProgressPrinter(System.out)) {
                if (baseId != null) {
                    System.out.println("Creating diff archive " + baseId + " → " + targetId + " ...");
                    result = archiveCreator.createDiffWithProgress(baseEpoch, targetEpoch, outputRoot, threads,
                            progress.onProgress());
                } else {
                    System.out.println("Creating full archive " + targetId + " ...");
                    result = archiveCreator.createFullWithProgress(targetEpoch, outputRoot, recompress, threads,
                            progress.onProgress());
                }
            }
            System.out.println("Done: " + result.toAbsolutePath().normalize() + "\n");
        } catch (IOException | RuntimeException e) {
            System.err.println("Archive creation failed: " + e.getMessage() + "\n");
        }
    }
}

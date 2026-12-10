package io.github.truscdo.foldbackup.cli;

import io.github.truscdo.foldbackup.core.BackupExporter;
import io.github.truscdo.foldbackup.core.FormatUtil;
import io.github.truscdo.foldbackup.core.LogUtil;
import io.github.truscdo.foldbackup.core.backup.BackupFilter;
import io.github.truscdo.foldbackup.core.console.ArchiveVerifyReporter;
import io.github.truscdo.foldbackup.core.console.ProgressPrinter;
import io.github.truscdo.foldbackup.core.console.SnapshotTablePrinter;
import io.github.truscdo.foldbackup.core.archive.ArchiveDefaults;
import io.github.truscdo.foldbackup.core.archive.ArchiveVerifier;
import io.github.truscdo.foldbackup.core.export.SnapshotZipExport;
import io.github.truscdo.foldbackup.core.format.ChunkCoordinates;
import io.github.truscdo.foldbackup.core.rollback.ChunkRollbackCoordinator;
import io.github.truscdo.foldbackup.core.rollback.ChunkRollbackSupport;
import io.github.truscdo.foldbackup.core.rollback.RollbackScope;
import io.github.truscdo.foldbackup.core.restore.SnapshotRestoreSource;
import io.github.truscdo.foldbackup.core.store.BlobMaintenance;
import io.github.truscdo.foldbackup.core.store.BlobStore;
import io.github.truscdo.foldbackup.core.store.SnapshotHeader;
import io.github.truscdo.foldbackup.core.store.SnapshotManifest;
import io.github.truscdo.foldbackup.core.store.SnapshotReclamationEstimator;
import io.github.truscdo.foldbackup.core.store.SnapshotStore;
import io.github.truscdo.foldbackup.tui.BackupTui;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Offline command-line entry point for snapshot and archive management. */
public class BackupCli {
    private static final Path WORKING_DIRECTORY = Path.of(".").toAbsolutePath().normalize();

    public static void main(String[] args) {
        runBootstrapped(args);
    }

    /** Business entry called by {@link Bootstrap} after runtime libraries are loaded. */
    public static void runBootstrapped(String[] args) {
        LogUtil.setPlatform(LogUtil.Platform.CLI);
        try {
            execute(args);
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            System.exit(1);
        }
    }

    static void execute(String... args) throws IOException {
        Invocation invocation = Invocation.parse(args);
        if (invocation.command().isEmpty()) {
            printUsage();
            return;
        }
        dispatch(invocation);
    }

    private static void dispatch(Invocation invocation) throws IOException {
        List<String> args = invocation.command();
        String top = args.getFirst();
        switch (top) {
            case "tui" -> {
                requireCount(args, 1, "tui");
                BackupTui.launch(invocation.snapshotRoot(), invocation.archiveRoot());
            }
            case "snapshot" -> dispatchSnapshot(invocation, args);
            case "archive" -> dispatchArchive(invocation, args);
            case "extract" -> throw new IOException("extract is available from the bundled foldbackup jar entry point");
            default -> throw new IOException("Unknown command: " + top + "\n\n" + BootstrapSupport.usageText());
        }
    }

    private static void dispatchSnapshot(Invocation invocation, List<String> args) throws IOException {
        if (args.size() < 2) throw new IOException("snapshot requires a subcommand");
        String subcommand = args.get(1);
        switch (subcommand) {
            case "list" -> {
                requireCount(args, 2, "snapshot list");
                SnapshotStore snapshots = snapshotStore(invocation.snapshotRoot());
                runList(new BackupExporter(snapshots));
            }
            case "create" -> runCreate(invocation.snapshotRoot(), args);
            case "import" -> runImport(invocation, args);
            case "export" -> runExport(invocation, args);
            case "delete" -> runDelete(invocation, args);
            case "pin" -> runPin(invocation, args, true);
            case "unpin" -> runPin(invocation, args, false);
            case "rollback" -> runRollback(invocation, args);
            default -> throw new IOException("Unknown snapshot subcommand: " + subcommand);
        }
    }

    private static void dispatchArchive(Invocation invocation, List<String> args) throws IOException {
        if (args.size() < 2) throw new IOException("archive requires a subcommand");
        switch (args.get(1)) {
            case "create" -> ArchiveCli.runArchiveCreate(invocation.snapshotRoot(), invocation.archiveRoot(), args);
            case "export" -> ArchiveCli.runArchiveExport(invocation.archiveRoot(), args);
            case "verify" -> runVerify(invocation.archiveRoot(), args);
            default -> throw new IOException("Unknown archive subcommand: " + args.get(1));
        }
    }

    static void runCreate(Path root, List<String> args) throws IOException {
        Path world = null;
        Integer threads = null;
        List<String> excludes = new ArrayList<>();
        for (int i = 2; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--world" -> {
                    if (world != null) throw new IOException("Duplicate --world");
                    world = Path.of(CliArgs.requireValue(args, ++i, "--world"));
                }
                case "--exclude" -> {
                    String raw = CliArgs.requireValue(args, ++i, "--exclude");
                    try {
                        excludes.add(BackupFilter.validatePattern(raw));
                    } catch (IllegalArgumentException e) {
                        throw new IOException(e.getMessage(), e);
                    }
                }
                case "--threads" -> {
                    if (threads != null) throw new IOException("Duplicate --threads");
                    threads = CliArgs.requirePositiveInt(args, ++i, "--threads");
                }
                default -> throw new IOException("Unknown snapshot create option: " + args.get(i));
            }
        }
        if (world == null) throw new IOException("snapshot create requires --world <directory>");
        BackupFilter filter = BackupFilter.defaultsWith(excludes);
        SnapshotManifest snapshot;
        try (var progress = new ProgressPrinter(System.err)) {
            snapshot = SnapshotCreation.create(
                    world, root, filter, threads == null ? 0 : threads, progress.onProgress());
        }
        System.out.println(SnapshotCreation.summary(snapshot, root));
    }

    private static void runImport(Invocation invocation, List<String> args) throws IOException {
        if (args.size() < 3 || !"--all-archive".equals(args.get(2)))
            throw new IOException("Usage: snapshot import --all-archive [--threads <N>]");
        int threads = parseThreads(args, 3);
        var importer = new io.github.truscdo.foldbackup.core.archive.ArchiveImporter(
                invocation.archiveRoot(), invocation.snapshotRoot(), threads);
        int imported;
        try (var progress = new ProgressPrinter(System.err)) {
            imported = importer.importAll(progress.onProgress());
        }
        System.out.println("Imported " + imported + " snapshot(s) into " + invocation.snapshotRoot());
    }

    private static void runExport(Invocation invocation, List<String> args) throws IOException {
        if (args.size() < 3) throw new IOException("Usage: snapshot export <snapshot-id> --output <path> "
                + "[--zip] [--delete-extra] [--dry-run] [--threads <N>]");
        String snapshotId = args.get(2);
        Path output = null;
        boolean zip = false;
        boolean deleteExtra = false;
        boolean dryRun = false;
        int threads = 0;
        boolean outputSeen = false;
        for (int i = 3; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--output" -> {
                    if (outputSeen) throw new IOException("Duplicate --output");
                    output = Path.of(CliArgs.requireValue(args, ++i, "--output"));
                    outputSeen = true;
                }
                case "--zip" -> {
                    if (zip) throw new IOException("Duplicate --zip");
                    zip = true;
                }
                case "--delete-extra" -> {
                    if (deleteExtra) throw new IOException("Duplicate --delete-extra");
                    deleteExtra = true;
                }
                case "--dry-run" -> {
                    if (dryRun) throw new IOException("Duplicate --dry-run");
                    dryRun = true;
                }
                case "--threads" -> {
                    if (threads != 0) throw new IOException("Duplicate --threads");
                    threads = CliArgs.requirePositiveInt(args, ++i, "--threads");
                }
                default -> throw new IOException("Unknown snapshot export option: " + args.get(i));
            }
        }
        if (output == null) throw new IOException("snapshot export requires --output <path>");
        if (zip && (deleteExtra || dryRun))
            throw new IOException("--zip cannot be combined with --delete-extra or --dry-run");

        SnapshotStore snapshots = snapshotStore(invocation.snapshotRoot());
        var blobs = new BlobStore(invocation.snapshotRoot(), ArchiveDefaults.EXPORT_LEVEL);
        if (zip) {
            System.out.println("Exporting " + snapshotId + " to " + output + " ...");
            Path result;
            try (var progress = new ProgressPrinter(System.err)) {
                result = SnapshotZipExport.export(snapshots, blobs, snapshotId, output, threads,
                        progress.onProgress());
            }
            System.out.println("Done: " + result);
            return;
        }

        SnapshotManifest manifest = snapshots.requireSnapshot(snapshotId);
        CliRestore.run(() -> new SnapshotRestoreSource(manifest, blobs),
                snapshotId, output, dryRun, deleteExtra, threads, ArchiveDefaults.EXPORT_LEVEL);
    }

    private static void runDelete(Invocation invocation, List<String> args) throws IOException {
        boolean dryRun = false;
        boolean yes = false;
        Set<String> idSet = new LinkedHashSet<>();
        for (int i = 2; i < args.size(); i++) {
            String arg = args.get(i);
            if ("--dry-run".equals(arg)) {
                if (dryRun) throw new IOException("Duplicate --dry-run");
                dryRun = true;
            } else if ("--yes".equals(arg)) {
                if (yes) throw new IOException("Duplicate --yes");
                yes = true;
            } else if (arg.startsWith("--")) {
                throw new IOException("Unknown snapshot delete option: " + arg);
            } else {
                idSet.add(arg);
            }
        }
        if (idSet.isEmpty()) {
            throw new IOException("Usage: snapshot delete <snapshot-id>... [--dry-run] [--yes]");
        }

        SnapshotStore snapshots = snapshotStore(invocation.snapshotRoot());
        List<String> ids = new ArrayList<>(idSet);
        List<Long> epochs = new ArrayList<>(ids.size());
        for (String snapshotId : ids) {
            long epoch = snapshots.resolveEpoch(snapshotId);
            SnapshotHeader header = snapshots.findSnapshotHeader(epoch);
            if (header == null) {
                throw new SnapshotStore.MissingSnapshotManifestException(snapshotId);
            }
            if (header.pinned()) {
                throw new SnapshotStore.SnapshotPinnedException(snapshotId);
            }
            epochs.add(epoch);
        }

        SnapshotReclamationEstimator.SubsetDeletionEstimate estimate =
                SnapshotReclamationEstimator.estimateSubsetDeletion(
                        snapshots.getIndex(), epochs, snapshots.indexFileSizeBytes());

        String header = dryRun
                ? "Dry-run: snapshots to delete (" + estimate.snapshots().size() + "):"
                : "Snapshots to delete (" + estimate.snapshots().size() + "):";
        System.out.println(header);
        for (SnapshotReclamationEstimator.SnapshotDeletionItem item : estimate.snapshots()) {
            System.out.println("  - " + item.snapshotId()
                    + " (" + item.regions() + " regions, " + item.files() + " files, unique: "
                    + FormatUtil.formatSize(item.uniqueBytes()) + ")");
        }
        System.out.println("  Individual unique sum:      " + FormatUtil.formatSize(estimate.individualUniqueSumBytes()));
        System.out.println("  Shared only among selected: " + FormatUtil.formatSize(estimate.sharedOnlyAmongSelectedBytes()));
        System.out.println("  Estimated space to reclaim: " + FormatUtil.formatSize(estimate.totalReclaimBytes())
                + " (Repository: " + FormatUtil.formatSize(estimate.repositoryBeforeBytes())
                + " -> " + FormatUtil.formatSize(estimate.repositoryAfterBytes()) + ")");

        if (dryRun) {
            return;
        }

        String promptText = ids.size() == 1
                ? "Delete this snapshot?"
                : "Delete these " + ids.size() + " snapshots?";
        if (!confirm(promptText, yes)) {
            System.out.println("Delete cancelled.");
            return;
        }
        BlobMaintenance.GcResult gc = snapshots.deleteSnapshots(epochs);
        if (ids.size() == 1) {
            System.out.println("Snapshot deleted: " + ids.getFirst());
        } else {
            System.out.println("Deleted " + ids.size() + " snapshot(s): " + String.join(", ", ids));
        }
        if (!gc.isClean()) {
            System.err.println("Warning: snapshot deleted, but cleanup of unused backup files was incomplete (failed="
                    + gc.failedFiles() + ", scanComplete=" + gc.scanComplete() + ").");
        }
    }

    private static void runPin(Invocation invocation, List<String> args, boolean pinned) throws IOException {
        String action = pinned ? "pin" : "unpin";
        if (args.size() != 3) throw new IOException("Usage: snapshot " + action + " <snapshot-id>");
        String snapshotId = args.get(2);
        SnapshotStore snapshots = snapshotStore(invocation.snapshotRoot());
        long epoch = snapshots.resolveEpoch(snapshotId);
        boolean changed = snapshots.setPinned(epoch, pinned);
        if (pinned) {
            System.out.println(changed
                    ? "Pinned snapshot " + snapshotId
                    : "Snapshot " + snapshotId + " is already pinned");
        } else {
            System.out.println(changed
                    ? "Unpinned snapshot " + snapshotId
                    : "Snapshot " + snapshotId + " is not pinned");
        }
    }

    private static void runRollback(Invocation invocation, List<String> args) throws IOException {
        if (args.size() < 3) throw new IOException(
                "Usage: snapshot rollback <snapshot-id> --world <dir> --chunk <x> <z> [--scope <all|blocks|entities>] [--yes]");
        String snapshotId = args.get(2);
        Path world = null;
        Integer chunkX = null;
        Integer chunkZ = null;
        RollbackScope scope = RollbackScope.ALL;
        boolean yes = false;
        boolean worldSeen = false;
        boolean chunkSeen = false;
        boolean scopeSeen = false;
        for (int i = 3; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--world" -> {
                    if (worldSeen) throw new IOException("Duplicate --world");
                    world = Path.of(CliArgs.requireValue(args, ++i, "--world"));
                    worldSeen = true;
                }
                case "--chunk" -> {
                    if (chunkSeen) throw new IOException("Duplicate --chunk");
                    chunkX = parseCoordinate(CliArgs.requireValue(args, ++i, "--chunk"));
                    chunkZ = parseCoordinate(CliArgs.requireValue(args, ++i, "--chunk"));
                    chunkSeen = true;
                }
                case "--scope" -> {
                    if (scopeSeen) throw new IOException("Duplicate --scope");
                    scope = RollbackScope.parse(CliArgs.requireValue(args, ++i, "--scope"));
                    scopeSeen = true;
                }
                case "--yes" -> {
                    if (yes) throw new IOException("Duplicate --yes");
                    yes = true;
                }
                default -> throw new IOException("Unknown snapshot rollback option: " + args.get(i));
            }
        }
        if (world == null || chunkX == null || chunkZ == null)
            throw new IOException("snapshot rollback requires --world and --chunk <x> <z>");
        if (!Files.isDirectory(world)) throw new IOException("World dimension directory not found: " + world);

        SnapshotStore snapshots = snapshotStore(invocation.snapshotRoot());
        BlobStore blobs = new BlobStore(invocation.snapshotRoot(), ArchiveDefaults.EXPORT_LEVEL);
        long epoch = snapshots.resolveEpoch(snapshotId);
        String dimension = ChunkRollbackSupport.deriveDimensionSubPath(world);
        var requestedChunk = ChunkRollbackSupport.resolveChunk(
                snapshots, blobs, chunkX, chunkZ, epoch, dimension);
        if (requestedChunk.chunk() == null)
            throw new IOException("Requested chunk is empty in snapshot " + snapshotId);

        ChunkRollbackSupport.EntityCountPreview entityPreview = null;
        if (scope.includesEntities()) {
            entityPreview = ChunkRollbackSupport.previewEntities(
                    requestedChunk, blobs, world, chunkX, chunkZ, dimension);
            if (scope == RollbackScope.ENTITIES && entityPreview.snapshotUnrecoverable()) {
                throw new IOException("Historical entities cannot be recovered for chunk ["
                        + chunkX + ", " + chunkZ + "]: " + entityPreview.snapshotError());
            }
        }

        System.out.println("Rollback target:");
        System.out.println("  Snapshot:  " + snapshotId);
        System.out.println("  Dimension: " + (dimension.isEmpty() ? "overworld" : dimension));
        System.out.println("  Chunk:     [" + chunkX + ", " + chunkZ + "]");
        System.out.println("  Region:    r." + ChunkCoordinates.chunkToRegion(chunkX)
                + "." + ChunkCoordinates.chunkToRegion(chunkZ) + ".mca");
        printRollbackScopeSummary(scope, entityPreview);
        if (!confirm("Apply this chunk rollback?", yes)) {
            System.out.println("Rollback cancelled.");
            return;
        }

        Path regionDir = world.resolve("region");
        if (scope.includesBlocks() && !Files.isDirectory(regionDir))
            throw new IOException("Region directory not found: " + regionDir);

        var coordinator = new ChunkRollbackCoordinator(snapshots, blobs, ArchiveDefaults.EXPORT_LEVEL);
        var result = coordinator.rollbackChunk(regionDir, chunkX, chunkZ, dimension, requestedChunk, scope);
        if (!result.success()) throw new IOException(result.message());
        System.out.println("Rollback complete: " + result.message());
    }

    private static void printRollbackScopeSummary(
            RollbackScope scope, ChunkRollbackSupport.EntityCountPreview entityPreview) {
        switch (scope) {
            case ALL -> {
                System.out.println("  Scope:     terrain, block entities, entity data, and this chunk's POI column");
                System.out.println("  Excludes:  player data and world-level configuration");
            }
            case BLOCKS -> {
                System.out.println("  Scope:     terrain, block entities, and this chunk's POI column");
                System.out.println("  Excludes:  entities, player data, and world-level configuration");
            }
            case ENTITIES -> {
                System.out.println("  Scope:     entity data only");
                System.out.println("  Excludes:  terrain, block entities, POI, player data, and world-level configuration");
            }
        }
        if (entityPreview != null) {
            String snapshotText;
            if (entityPreview.snapshotUnrecoverable()) {
                snapshotText = "unrecoverable (" + entityPreview.snapshotError()
                        + "; current entities will be preserved)";
            } else if (entityPreview.snapshotState() != ChunkRollbackSupport.EntitySnapshotState.PRESENT) {
                snapshotText = "0 in snapshot (missing entity column treated as empty)";
            } else {
                snapshotText = entityPreview.snapshotCount() + " in snapshot"
                        + (entityPreview.snapshotSkippedTrees() > 0
                                ? " (" + entityPreview.snapshotSkippedTrees() + " skipped)"
                                : "");
            }
            String currentText = entityPreview.currentError() != null
                    ? "current count unreadable (" + entityPreview.currentError() + ")"
                    : entityPreview.currentCount() + " currently in chunk";
            System.out.println("  Entities:  " + snapshotText + "; " + currentText);
        }
    }

    private static void runVerify(Path archiveRoot, List<String> args) throws IOException {
        if (args.size() > 3) throw new IOException("Usage: archive verify [<archive-file>]");
        ArchiveVerifier.Result result;
        try (var progress = new ProgressPrinter(System.err)) {
            ArchiveVerifier verifier = new ArchiveVerifier();
            if (args.size() == 2) result = verifier.verifyAll(archiveRoot, progress.onProgress());
            else {
                Path archiveFile = resolveArchiveFile(archiveRoot, args.get(2));
                result = verifier.verifyArchive(archiveRoot, archiveFile, progress.onProgress());
            }
        }
        ArchiveVerifyReporter.print(result, System.out);
        if (!result.ok()) throw new IOException("Archive verification failed");
    }

    private static void runList(BackupExporter exporter) {
        BackupExporter.SnapshotListView view = exporter.listSnapshotsWithSummary();
        List<BackupExporter.SnapshotInfo> snapshots = view.snapshots();
        if (snapshots.isEmpty()) {
            System.out.println("No snapshots found.");
            return;
        }
        System.out.println("Snapshots (" + snapshots.size() + "):");
        SnapshotTablePrinter.printSummary(view.summary(), System.out);
        System.out.println();
        SnapshotTablePrinter.printList(snapshots, System.out);
    }

    private static SnapshotStore snapshotStore(Path root) throws IOException {
        if (!Files.isDirectory(root)) throw new IOException("Snapshot root not found: " + root);
        return new SnapshotStore(root);
    }

    private static int parseThreads(List<String> args, int start) throws IOException {
        int threads = 0;
        for (int i = start; i < args.size(); i++) {
            if (!"--threads".equals(args.get(i))) throw new IOException("Unknown option: " + args.get(i));
            if (threads != 0) throw new IOException("Duplicate --threads");
            threads = CliArgs.requirePositiveInt(args, ++i, "--threads");
        }
        return threads;
    }

    private static int parseCoordinate(String value) throws IOException {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IOException("--chunk requires signed integer chunk coordinates", e);
        }
    }

    static Path resolveArchiveFile(Path archiveRoot, String argument) throws IOException {
        Path requested = Path.of(argument);
        if (requested.isAbsolute()) return requested.normalize();
        Path inArchiveRoot = archiveRoot.resolve(requested).normalize();
        if (Files.exists(inArchiveRoot)) return inArchiveRoot;
        return requested.toAbsolutePath().normalize();
    }

    private static boolean confirm(String prompt, boolean yes) throws IOException {
        if (yes) return true;
        java.io.Console console = System.console();
        if (console == null) throw new IOException("Confirmation requires an interactive terminal; pass --yes to confirm");
        String answer = console.readLine("%s [y/N] ", prompt);
        return answer != null && ("y".equalsIgnoreCase(answer.trim()) || "yes".equalsIgnoreCase(answer.trim()));
    }

    private static void requireCount(List<String> args, int count, String usage) throws IOException {
        if (args.size() != count) throw new IOException("Usage: " + usage);
    }

    private static void printUsage() {
        System.out.print(BootstrapSupport.usageText());
    }

    private record Invocation(Path snapshotRoot, Path archiveRoot, List<String> command) {
        static Invocation parse(String[] raw) throws IOException {
            Path snapshotRoot = WORKING_DIRECTORY;
            Path archiveRoot = WORKING_DIRECTORY;
            boolean seenSnapshotRoot = false;
            boolean seenArchiveRoot = false;
            boolean seenLib = false;
            List<String> command = new ArrayList<>();
            for (int i = 0; i < raw.length; i++) {
                String arg = raw[i];
                switch (arg) {
                    case "--snapshot-root", "--online-root" -> {
                        if (seenSnapshotRoot) throw new IOException("Duplicate --snapshot-root");
                        snapshotRoot = Path.of(CliArgs.requireValue(raw, ++i, arg)).toAbsolutePath().normalize();
                        seenSnapshotRoot = true;
                    }
                    case "--archive-root" -> {
                        if (seenArchiveRoot) throw new IOException("Duplicate --archive-root");
                        archiveRoot = Path.of(CliArgs.requireValue(raw, ++i, arg)).toAbsolutePath().normalize();
                        seenArchiveRoot = true;
                    }
                    case "--tui" -> command.add("tui");
                    case "--lib" -> {
                        if (seenLib) throw new IOException("Duplicate --lib");
                        CliArgs.requireValue(raw, ++i, arg); // Bootstrap consumes this option in packaged runs.
                        seenLib = true;
                    }
                    default -> command.add(arg);
                }
            }
            return new Invocation(snapshotRoot, archiveRoot, List.copyOf(command));
        }
    }
}

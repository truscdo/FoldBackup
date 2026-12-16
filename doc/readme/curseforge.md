# FoldBackup

English | [简体中文](https://github.com/truscdo/FoldBackup/blob/HEAD/doc/readme/README.zh.md) | [Español](https://github.com/truscdo/FoldBackup/blob/HEAD/doc/readme/README.es.md) | [Português (Brasil)](https://github.com/truscdo/FoldBackup/blob/HEAD/doc/readme/README.pt-br.md) | [Русский](https://github.com/truscdo/FoldBackup/blob/HEAD/doc/readme/README.ru.md)

FoldBackup is a world backup tool for Minecraft NeoForge servers or clients. It supports **snapshot backups**, **full rollback**, **archive compression**, **historical chunk previews**, and **chunk rollback**.

**Snapshots** use a Git-like content deduplication scheme optimized for Minecraft save characteristics: each backup records only new or changed files, excluding parts whose binary data changes when the game rewrites them without changing the actual content; Region files are compressed in LRH format, and non-region files are compressed with Zstd. On a Minecraft 1.21.1 NeoForge survival server with more than 80 mods, using the default settings saves half the snapshot storage space on average.

The same JAR can be installed as a NeoForge mod or run as a standalone tool. It provides a command-line interface (CLI) and an interactive menu (TUI), so you can use its features while the game is offline.

- **Environment**: Each JAR targets its specific Minecraft version.

  | Minecraft | NeoForge | Java |
  | --- | --- | --- |
  | `1.21.1` | `21.1.1+` | `21+` |
  | `1.21.11` | `21.11.42+` | `21+` |
  | `26.1.2` | `26.1.2.71+` | `25+` |
  | `26.2` | `26.2.0.57+` | `25+` |
  | `26.3` | `26.3.0.76+` | `25+` |

  Standalone CLI / TUI mode runs on Java `21+` and is compatible with most Minecraft versions.
- **Installation**: Only required on the **server** (or singleplayer client); players connecting to the server do **not** need to install this mod on their clients to use all features (including in-game historical chunk previews)

---

## Features

- **Online backups**: Schedule backups based on player online time, trigger them manually, or optionally back up the world when the game starts or stops.
- **Offline backups**: Back up worlds using the TUI or CLI without starting the game.
- **Snapshot compression**: Region files are compressed in LRH format, and non-region files are compressed with Zstd.
- **Content deduplication**: Unchanged content takes no additional space in a new snapshot, and it handles deduplication misses caused by Minecraft chunk sector reordering, chunk migration between `.mca` and `.mcc`, `.mca` chunk header timestamp changes, and similar changes.
- **Snapshot management**: Inspect repository space summaries and each snapshot's unique, shared, and cumulative reclaimable space, and estimate space reclaimed before deleting snapshots.
- **Automatic cleanup**: Supports configurable automatic cleanup (`POWER` / `GFS` active thinning plus snapshot age, repository size, and free-space limits), and lets you enable snapshot protection (`PIN`) on important snapshots to exempt them from cleanup.
- **Chunk previews and rollback**: Preview how a chunk looked in an earlier snapshot and restore a single chunk from a selected snapshot into the world; roll back chunks directly in a save using the CLI without starting the game, helping resolve problematic chunks or crashes caused by too many entities.
- **Fast full rollback**: When exporting a snapshot as a Minecraft world, if a world save already exists at the target location, unchanged parts are skipped to speed up the rollback process.
- **Archive compression**: Create high-compression full or chunk-level differential archives for distribution or storage, and restore them as a Minecraft world or import them into a snapshot repository; for servers, differential archives let you transfer only the changed parts of the world so you can edit the map locally.

<blockquote style="border: 0 solid #2f81f7; border-width: 0 0 0 4px; border-color: #2f81f7; padding-left: 12px;">
  <p><strong style="color: #2f81f7;">Note — Difference between Snapshots and Archives</strong></p>
  <ul>
    <li><strong>Snapshots</strong>: Frequent automatic or manual backups stored with incremental deduplication in a local repository, used for quick rollback, world export, and single-chunk recovery; at the default compression level 6, without considering content deduplication, the total size of a full snapshot is about 40%–50% of the original world save size.</li>
    <li><strong>Archives</strong>: Standalone files optimized for high compression ratios, supporting full and differential archives; a differential archive uses a full archive as its baseline and stores only the changed parts, achieving a slightly better compression ratio than a full archive; suitable for off-site cold backups, cross-machine syncing, or world distribution; at the default compression level 19, the size of a full archive is about 30%–40% of the original world save size.</li>
  </ul>
</blockquote>

### LRH and Linear

**LRH is a streaming implementation based on the Linear region format** and is used to compress and store Region data in FoldBackup. The original project is [xymb-endcrystalme/LinearRegionFileFormatTools](https://github.com/xymb-endcrystalme/LinearRegionFileFormatTools). Thanks to its authors for the format design and implementation.

FoldBackup also introduces the LRHD format to record chunk differences in archives, enabling chunk-level differential backups and storage.

---

## Quick Start

### Create a Backup

1. Place the FoldBackup JAR in the `mods/` directory of the NeoForge server or singleplayer client.
2. Start the game and load the world, then wait for FoldBackup to initialize.
3. In game, run the following commands with permission level 2 or higher:

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">/foldbackup backup --force
/foldbackup list</pre>

   In singleplayer, the world host can use these commands even when cheats are off. Other players joining over LAN cannot use them.

By default, backups are stored under `foldbackups/` in the game's working directory and can be changed with `general.backupPath`. A dedicated server uses this directory directly as the repository, while singleplayer uses `foldbackups/<world-folder-name>` so each world keeps its own repository.

Automatic backups are enabled by default. The interval counts accumulated time while players are online. Manual backups are also subject to the minimum interval between backups; use `/foldbackup backup --force` to bypass it.

Even without installing the mod in game, you can create snapshots offline for any version of a Minecraft world using the standalone CLI or TUI:

**Offline backup instructions (CLI / TUI)**:

<div class="spoiler">

<p><strong>Prerequisite — Export bundled runtime libraries:</strong></p>

<p>Before running the TUI or CLI, you must first export the bundled runtime libraries from the JAR (this design avoids dependency conflicts between the mod and the CLI), and then run the TUI or CLI (you can skip this step if you use the TUI quick-start script).</p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;"># Dedicated server: foldbackups/
java -jar ../mods/foldbackup-‹version›.jar extract

# Singleplayer: foldbackups/‹world-folder-name›
java -jar ../../mods/foldbackup-‹version›.jar extract</pre>

<p>By default, commands assume the current directory is the target world's repository directory (<code>foldbackups/</code> on a dedicated server, <code>foldbackups/‹world-folder-name›</code> in singleplayer). If you run them from a different location, adjust the corresponding arguments.</p>

<p><strong>You must close the game or exit the current world save before creating an offline backup.</strong></p>

<p><strong>Create a snapshot with the CLI:</strong></p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;"># Create a snapshot using the default filter rules
java -jar ../mods/foldbackup-‹version›.jar snapshot create --world ../world

# Append extra exclude rules (quote patterns containing * or ** in your shell to prevent premature expansion)
java -jar ../mods/foldbackup-‹version›.jar snapshot create --world ../world \
  --exclude "**/DistantHorizons.sqlite" \
  --exclude "cache/"</pre>

<ul>
  <li><code>--world ‹directory›</code>: Required; points to the root directory of the world save.</li>
  <li><code>--exclude ‹glob›</code>: Optional and repeatable; appends exclude patterns on top of the default filter rules.</li>
</ul>

<p><strong>Create a snapshot with the TUI:</strong></p>

<p>Run <code>java -jar ../mods/foldbackup-‹version›.jar tui</code> (or the launcher script) in the repository directory, select <strong><code>6. Create snapshot from world save</code></strong>, and follow the prompts:</p>

<ol>
  <li><strong>World save directory</strong>: Enter the path to the world save root directory (press Enter to return to the main menu).</li>
  <li><strong>Extra exclude rules</strong>: The screen lists the default protection rules first; to append more, enter multiple comma-separated patterns on a single line (<code>{a,b}</code> is supported, e.g., <code>**/DistantHorizons.sqlite, cache/</code>). Press Enter to add none, or enter <code>0</code> to go back; invalid rules prompt you to re-enter in place.</li>
  <li><strong>Thread count</strong>: Enter a positive integer, press Enter to choose automatically, or enter <code>0</code> to go back.</li>
</ol>

<p><strong>File filter rules:</strong></p>

<ul>
  <li>Offline snapshot creation always keeps 4 core default rules: <code>**/session.lock</code>, <code>**/backups</code>, <code>**/.backups</code>, and <code>**/*.wip</code> (unlike the mod's default configuration, offline mode does not exclude <code>**/DistantHorizons.sqlite</code> by default; append it manually as shown above if needed).</li>
  <li>Patterns match paths relative to the world directory using <code>/</code> as the separator and <strong>must not start with <code>/</code></strong> (for example, write <code>backups/</code> instead of <code>/backups/</code>); <code>*</code>, <code>**</code>, <code>?</code>, <code>[...]</code>, and <code>{a,b}</code> are supported.</li>
  <li>Matching a directory skips its entire subtree; a pattern ending with <code>/</code> (such as <code>cache/</code>) matches directories only, not files with the same name. Empty rules, leading <code>/</code>, or invalid glob syntax abort immediately with an error.</li>
</ul>

</div>

### Quick Start the TUI

If you prefer a launcher, save one of the scripts below into the repository directory as `foldbackup-tui.bat` or `foldbackup-tui.sh` (then `chmod +x` it on Linux). The script looks for the JAR beside itself, then in `../mods`, then in `../../mods`, and automatically exports the bundled runtime libraries.

**Windows launcher script (`foldbackup-tui.bat`)**:

<div class="spoiler">

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">@echo off
setlocal DisableDelayedExpansion
set "SCRIPT_DIR=%~dp0"
set "JAR="
call :find "%SCRIPT_DIR%."
call :find "%SCRIPT_DIR%..\mods"
call :find "%SCRIPT_DIR%..\..\mods"
if not defined JAR (
    echo Error: foldbackup jar not found beside this script, in ..\mods, or in ..\..\mods.
    pause
    exit /b 1
)
java -jar "%JAR%" extract --output "%SCRIPT_DIR%.foldbackup-cli"
if errorlevel 1 (
    echo Error: failed to export bundled libraries ^(read-only repository directory?^).
    pause
    exit /b 1
)
java -jar "%JAR%" tui --snapshot-root "%SCRIPT_DIR%." --archive-root "%SCRIPT_DIR%." --lib "%SCRIPT_DIR%.foldbackup-cli"
set "RESULT=%ERRORLEVEL%"
if not "%RESULT%"=="0" pause
exit /b %RESULT%

:find
if defined JAR exit /b 0
if exist "%~1\foldbackup.jar" set "JAR=%~1\foldbackup.jar"
if defined JAR exit /b 0
for %%f in ("%~1\foldbackup-*.jar") do if not defined JAR if exist "%%~ff" set "JAR=%%~ff"
exit /b 0</pre>

</div>

**Linux / macOS launcher script (`foldbackup-tui.sh`)**:

<div class="spoiler">

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">#!/bin/sh
SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
JAR=
for dir in "$SCRIPT_DIR" "$SCRIPT_DIR/../mods" "$SCRIPT_DIR/../../mods"; do
    if [ -f "$dir/foldbackup.jar" ]; then
        JAR="$dir/foldbackup.jar"
        break
    fi
    for candidate in "$dir"/foldbackup-*.jar; do
        if [ -f "$candidate" ]; then
            JAR="$candidate"
            break
        fi
    done
    if [ -n "$JAR" ]; then
        break
    fi
done
if [ -z "$JAR" ]; then
    echo "Error: foldbackup jar not found beside this script, in ../mods, or in ../../mods." >&2
    exit 1
fi
java -jar "$JAR" extract --output "$SCRIPT_DIR/.foldbackup-cli" || {
    echo "Error: failed to export bundled libraries (read-only repository directory?)." >&2
    exit 1
}
exec java -jar "$JAR" tui --snapshot-root "$SCRIPT_DIR" --archive-root "$SCRIPT_DIR" --lib "$SCRIPT_DIR/.foldbackup-cli"</pre>

</div>

### Roll Back a Chunk

You can preview and roll back a single chunk in game, or use the CLI to roll back a chunk directly in an offline world.

In game, use `/foldbackup preview from <snapshot-id>` (defaults to the chunk you are standing in) or `/foldbackup preview from <snapshot-id> at <x> <z>` to preview a chunk from a snapshot. This changes how the target chunk appears on the client to show its state at the time of that snapshot; it does not modify the actual chunk. `x` and `z` are chunk coordinates. You can find them on the F3 screen, or divide the block coordinates by 16 and round down. A blue particle effect marks the previewed chunk. Use `/foldbackup preview exit` to end the preview.

To roll back a chunk in game, use `/foldbackup rollback chunk from <snapshot-id>` to restore the chunk you are currently in. To target specific coordinates, append `at <x> <z>` or `in <dimension> at <x> <z>` (required when running from the server console or RCON), and optionally narrow the scope with `blocks` (terrain, block entities, and POI only, preserving current entities) or `entities` (entities only, leaving terrain and block entities untouched): e.g. `/foldbackup rollback chunk blocks from <snapshot-id> at <x> <z>` or `/foldbackup rollback chunk entities from <snapshot-id> in <dimension> at <x> <z>`. The target chunk must already be loaded in memory. For an unloaded chunk, use the offline CLI method below:

**CLI offline rollback instructions**:

<div class="spoiler">

<p><strong>Prerequisite — Export bundled runtime libraries:</strong></p>

<p>Before running the TUI or CLI, you must first export the bundled runtime libraries from the JAR (this design avoids dependency conflicts between the mod and the CLI), and then run the TUI or CLI (you can skip this step if you use the TUI quick-start script).</p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;"># Dedicated server: foldbackups/
java -jar ../mods/foldbackup-‹version›.jar extract

# Singleplayer: foldbackups/‹world-folder-name›
java -jar ../../mods/foldbackup-‹version›.jar extract</pre>

<p>By default, commands assume the current directory is the target world's repository directory (<code>foldbackups/</code> on a dedicated server, <code>foldbackups/‹world-folder-name›</code> in singleplayer). If you run them from a different location, adjust the corresponding arguments.</p>

<p><strong>Close the game or exit the current world save before performing an offline rollback.</strong></p>

<p>List the snapshots:</p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">java -jar ../mods/foldbackup-‹version›.jar snapshot list</pre>

<p>Copy the target snapshot ID from the list, then roll back the chunk. The following command restores chunk <code>[x, z]</code> in the Overworld directory <code>world</code> to its state in that snapshot:</p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">java -jar ../mods/foldbackup-‹version›.jar snapshot rollback ‹snapshot-id› --world ../world --chunk ‹chunk-x› ‹chunk-z› [--scope ‹all|blocks|entities›]</pre>

<p><code>--world</code> points to the target dimension directory: for <code>1.21.x</code> and earlier, use the world root for the Overworld, <code>../world/DIM-1</code> for the Nether, and <code>../world/DIM1</code> for the End; for <code>26.1+</code>, vanilla dimensions live under <code>../world/dimensions/minecraft/overworld</code> (or <code>the_nether</code> / <code>the_end</code>), and custom dimensions use <code>dimensions/‹namespace›/‹path›</code>. <code>--chunk</code> takes signed integer chunk coordinates, not block coordinates. <code>--scope</code> defaults to <code>all</code>, or can be set to <code>blocks</code> (terrain, block entities, and POI only) or <code>entities</code> (entities only). The CLI asks for confirmation before proceeding; append <code>--yes</code> to skip the prompt.</p>

<p>By default, the CLI restores the target chunk's terrain, block entities, recoverable entity data, and that chunk's points of interest exactly as recorded in the snapshot, including ticket occupancy. It does not restore player data or world-level configuration.</p>

</div>

### Restore an Entire World

Due to performance reasons, in-game full world rollback is not currently supported, but you can restore an entire world using the TUI or CLI.

**Prerequisite — Export bundled runtime libraries:**

Before running the TUI or CLI, you must first export the bundled runtime libraries from the JAR (this design avoids dependency conflicts between the mod and the CLI), and then run the TUI or CLI (you can skip this step if you use the TUI quick-start script).

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;"># Dedicated server: foldbackups/
java -jar ../mods/foldbackup-&lt;version&gt;.jar extract

# Singleplayer: foldbackups/&lt;world-folder-name&gt;
java -jar ../../mods/foldbackup-&lt;version&gt;.jar extract</pre>

By default, commands assume the current directory is the target world's repository directory (`foldbackups/` on a dedicated server, `foldbackups/<world-folder-name>` in singleplayer). If you run them from a different location, adjust the corresponding arguments.

Start the TUI:

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;"># Dedicated server: foldbackups/
java -jar ../mods/foldbackup-&lt;version&gt;.jar tui

# Singleplayer: foldbackups/&lt;world-folder-name&gt;
java -jar ../../mods/foldbackup-&lt;version&gt;.jar tui</pre>

In the menu, select "2. Export snapshot as world save" and follow the prompts to choose a snapshot, a directory or a ZIP, and the output path. Press Enter to accept the default path (`world-export/<snapshot-id>`, or the same name with `.zip` for a ZIP).

<blockquote style="border: 0 solid #a371f7; border-width: 0 0 0 4px; border-color: #a371f7; padding-left: 12px;">
  <p><strong style="color: #a371f7;">Important — Close the game or exit the current world save first</strong> before exporting into an active world directory to restore it.</p>
</blockquote>

For a directory export, the target can be an existing game save: FoldBackup updates only the files that differ from the snapshot and skips identical files. A check is performed before exporting; after the check, choose "1 = overwrite" to keep files in the target that the snapshot does not contain, or "2 = delete extra" to remove them so the target matches the snapshot exactly. The thread-count prompt can be accepted with Enter.

The CLI can do the same export: `snapshot export <snapshot-id> --output <directory>`. `--zip` writes a ZIP; for a directory export, `--delete-extra` removes content that is not in the snapshot; `--dry-run` prints the statistics without writing or deleting.

### Full and Differential Archives

Archives are intended for storing and distributing worlds, with high compression ratios as a priority. Because creating them uses substantial resources, archive operations are available only through the CLI and TUI.

Archives are created from snapshots, so you need a snapshot before creating an archive. You can create one in game or through the TUI or CLI. In the TUI, select "5. Create archive", choose a snapshot and the archive type. A differential archive requires choosing an earlier snapshot to compare against, so it stores only what changed.

An archive can be restored as a Minecraft world ("7. Export archive as world save" in the TUI) or imported as a snapshot into a snapshot repository. When restoring as a world, if a game save already exists at the target location, FoldBackup likewise updates it in place, and choosing "delete extra" removes files that are not in the archive. If you distribute a world using archives, you can package the mod and the TUI launcher script together (the script content is shown above).

The archive format is independent of the Minecraft version. You can use the CLI or TUI to compress worlds from versions that the mod does not support.

### Automatic Snapshot Cleanup

Automatic cleanup supports simple snapshot expiration and space limits, as well as active thinning to keep snapshots dense in the near term and sparse in the long term.

Each time a new snapshot is committed, automatic cleanup runs **active thinning** first, followed by **hard limits** (age, capacity, and free-space limits, evicting oldest first) on the remaining snapshots.

By default, `retention.thinning.mode = "OFF"`, which disables active thinning. If you want to reduce the density of older snapshots and reserve space for recent ones, set the mode to `POWER` or `GFS`:

- **`POWER` (Smooth plateau + power-law min-gap thinning)**: Preserves snapshots nearly intact inside the near-term plateau window (default `d0 = 2.0` days), then smoothly thins the most crowded intermediate snapshots according to a power law as snapshots age; in addition to the newest `keepRecentSnapshots` snapshots and `PIN` snapshots, the oldest historical anchor snapshot is also preserved.
- **`GFS` (Hourly / daily / weekly / monthly multi-tier retention, i.e., Grandfather-Father-Son)**: Divides time into natural hours, days, weeks (Monday-start), and months in the game's local timezone, keeping the newest N **hours, days, weeks, or months that actually have snapshots** (**only the latest 1 snapshot per period**). Idle offline periods with no snapshots are skipped automatically without consuming quota; any snapshot not selected by any tier and not protected is cleaned up.

Both modes share `keepRecentSnapshots` to protect recent snapshots by count (default `64`, corresponding to roughly the last 32 hours of gameplay at the default 30-minute online backup interval), so even if no one logs in for several days, creating a new backup on return will not immediately thin the fine-grained snapshots from the previous session. The newly committed snapshot and all snapshots with snapshot protection (`PIN`) enabled are always exempt from active thinning.

**Active thinning configuration example and recommended tiers**:

<div class="spoiler">

<p>Adjust the <code>[retention.thinning]</code> section in <code>config/foldbackup-server.toml</code> as needed:</p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">[retention.thinning]
# OFF (disabled, hard-limit fallback only) | POWER (smooth plateau + power-law min-gap) | GFS (hourly/daily/weekly/monthly retention)
mode = "POWER"
# Shared by POWER and GFS: protect the newest N snapshots from active thinning (0 = exempt only the newly committed latest snapshot)
keepRecentSnapshots = 64

[retention.thinning.power]
# Near-term plateau target density (snapshots/day); 0.0 = automatically computed as 1440 / scheduling.intervalMinutes
r0 = 0.0
# Plateau knee age in days (0.01–365.0); default 2.0 days, kept nearly intact inside this window before smooth power-law decay
d0 = 2.0
# Far-term power-law decay exponent (1.05–3.00; recommended 1.5)
p = 1.5
# Knee transition sharpness (1.0–12.0; recommended 4.0)
q = 4.0
# Maximum allowed gap cap for old snapshots in days (default 30, ensuring at least 1 per month; 0 = uncapped)
maxGapDays = 30

[retention.thinning.gfs]
# Number of snapshots to retain per period tier (keeps only the latest 1 per period; 0 = disable that tier, not unlimited)
hourly = 72
daily = 14
weekly = 8
monthly = 12</pre>

<ul>
  <li><strong><code>POWER</code> parameter notes</strong>: The ideal density curve is <code>ρ(d) = r0 / (1 + (d / d0)^q)^(p / q)</code>. When <code>r0 = 0.0</code>, it automatically follows <code>scheduling.intervalMinutes</code> (for example, <code>48/day</code> at 30 minutes, <code>72/day</code> at 20 minutes); <code>d0</code> directly controls the near-term full-retention window in days (default <code>2.0</code> days); a larger <code>p</code> makes older snapshots sparser faster.</li>
  <li><strong><code>GFS</code> parameter notes</strong>: <code>hourly</code> / <code>daily</code> / <code>weekly</code> / <code>monthly</code> count only <strong>periods that actually produced snapshots</strong>, so offline idle periods with no snapshots are skipped automatically without using quota; if a period already contains a <code>keepRecentSnapshots</code> or <code>PIN</code> snapshot, it counts toward the quota without keeping another duplicate in that period; setting any tier to <code>0</code> disables that tier rather than making it unlimited.</li>
</ul>

<p><strong>Recommended tiers and snapshot count upper bounds (measured at the default <code>scheduling.intervalMinutes = 30</code>):</strong></p>

<blockquote style="border: 0 solid #2f81f7; border-width: 0 0 0 4px; border-color: #2f81f7; padding-left: 12px;">
  <p>The upper bounds below assume <strong>24/7 continuous online activity</strong> (48 backups per day) and exclude <code>PIN</code> snapshots. Because FoldBackup accumulates player online time, most worlds will not reach these ceilings (<code>POWER</code> often holds around half the ceiling when players are online a few hours a day; <code>GFS</code> skips idle periods, so long-term quotas still fill up over time). If <code>maxSizeGB</code> / <code>minFreeSpaceGB</code> / <code>maxAgeDays</code> hard limits are exceeded, hard-limit cleanup still continues evicting from the oldest unprotected snapshots.</p>
</blockquote>

<p><strong><code>POWER</code> recommended tiers:</strong></p>

<table>
  <thead>
    <tr>
      <th>Tier</th>
      <th><code>keepRecentSnapshots</code></th>
      <th><code>r0</code></th>
      <th><code>d0</code></th>
      <th><code>p</code></th>
      <th><code>q</code></th>
      <th><code>maxGapDays</code></th>
      <th>3 Days (72h)</th>
      <th>1 Week (7d)</th>
      <th>1 Month (30d)</th>
      <th>1 Year (365d)</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td>High-Density (1 tier up)</td>
      <td><code>96</code> <em>(48h)</em></td>
      <td><code>0.0</code></td>
      <td><code>3.0</code></td>
      <td><code>1.25</code></td>
      <td><code>4.0</code></td>
      <td><code>14</code></td>
      <td><strong>144</strong> <em>(all kept)</em></td>
      <td><strong>249</strong></td>
      <td><strong>387</strong></td>
      <td><strong>539</strong></td>
    </tr>
    <tr>
      <td>Balanced (current default)</td>
      <td><code>64</code> <em>(32h)</em></td>
      <td><code>0.0</code></td>
      <td><code>2.0</code></td>
      <td><code>1.5</code></td>
      <td><code>4.0</code></td>
      <td><code>30</code></td>
      <td><strong>124</strong></td>
      <td><strong>178</strong> <em>(peak 179)</em></td>
      <td><strong>231</strong> <em>(peak 232)</em></td>
      <td><strong>268</strong> <em>(peak 271)</em></td>
    </tr>
    <tr>
      <td>Compact (1 tier down)</td>
      <td><code>24</code> <em>(12h)</em></td>
      <td><code>0.0</code></td>
      <td><code>1.0</code></td>
      <td><code>1.65</code></td>
      <td><code>4.0</code></td>
      <td><code>30</code></td>
      <td><strong>83</strong></td>
      <td><strong>98</strong></td>
      <td><strong>111</strong></td>
      <td><strong>128</strong> <em>(peak 129)</em></td>
    </tr>
  </tbody>
</table>

<ul>
  <li><em>Peak</em> refers to the ±1–3 snapshot local sawtooth ceiling caused by discrete power-of-two spacing transitions during continuous 24/7 operation.</li>
</ul>

<p><strong><code>GFS</code> recommended tiers:</strong></p>

<table>
  <thead>
    <tr>
      <th>Tier</th>
      <th><code>keepRecentSnapshots</code></th>
      <th><code>hourly</code></th>
      <th><code>daily</code></th>
      <th><code>weekly</code></th>
      <th><code>monthly</code></th>
      <th>3 Days (72h)</th>
      <th>1 Week (7d)</th>
      <th>1 Month (30d)</th>
      <th>1 Year (365d)</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td>High-Density (1 tier up)</td>
      <td><code>96</code> <em>(48h)</em></td>
      <td><code>168</code></td>
      <td><code>30</code></td>
      <td><code>12</code></td>
      <td><code>24</code></td>
      <td><strong>120</strong></td>
      <td><strong>216</strong></td>
      <td><strong>239</strong> <em>(238–239)</em></td>
      <td><strong>258</strong> <em>(253–258)</em></td>
    </tr>
    <tr>
      <td>Balanced (current default)</td>
      <td><code>64</code> <em>(32h)</em></td>
      <td><code>72</code></td>
      <td><code>14</code></td>
      <td><code>8</code></td>
      <td><code>12</code></td>
      <td><strong>104</strong></td>
      <td><strong>108</strong></td>
      <td><strong>119</strong> <em>(116–119)</em></td>
      <td><strong>132</strong> <em>(128–132)</em></td>
    </tr>
    <tr>
      <td>Compact (1 tier down)</td>
      <td><code>24</code> <em>(12h)</em></td>
      <td><code>24</code></td>
      <td><code>7</code></td>
      <td><code>4</code></td>
      <td><code>12</code></td>
      <td><strong>38</strong></td>
      <td><strong>42</strong> <em>(41–42)</em></td>
      <td><strong>46</strong> <em>(43–46)</em></td>
      <td><strong>56</strong> <em>(53–56)</em></td>
    </tr>
  </tbody>
</table>

<ul>
  <li>The Compact tier lowers <code>keepRecentSnapshots</code> to <code>24</code> (12 hours) so the default <code>64</code> (32 hours) does not completely shadow <code>hourly = 24</code>; if you only change <code>[retention.thinning.gfs]</code> to <code>24 / 7 / 4 / 12</code> while keeping <code>keepRecentSnapshots = 64</code>, the 3-day / 1-week / 1-month / 1-year upper bounds are <strong>66</strong> <em>(65–66)</em> / <strong>70</strong> <em>(68–70)</em> / <strong>73</strong> <em>(70–73)</em> / <strong>83</strong> <em>(81–83)</em>.</li>
  <li>Ranges in parentheses reflect alignment differences when the start time crosses different calendar week or month boundaries; the upper bound is the maximum.</li>
</ul>

</div>

---

## Common In-Game Commands

| Command | Purpose |
| --- | --- |
| `/foldbackup backup` | Create a snapshot manually |
| `/foldbackup backup --force` | Create a backup without waiting for the minimum interval |
| `/foldbackup list [page]` | List snapshots (10 per page) with repository space summary (unique, shared, and cumulative reclaimable space) |
| `/foldbackup status` | Show task status |
| `/foldbackup info <snapshot-id>` | Show snapshot details and current unique/shared space breakdown |
| `/foldbackup delete [--dry-run]`<br>`<id1> [id2 ...]` | Delete one or more snapshots, or estimate reclaimed space with `--dry-run` |
| `/foldbackup pin <snapshot-id>` | Pin a snapshot to protect it from automatic cleanup and manual deletion |
| `/foldbackup unpin <snapshot-id>` | Remove pin protection from a snapshot |
| `/foldbackup preview from <snapshot-id>`<br>`[at <x> <z>]` | Preview a historical chunk in the current dimension (defaults to current chunk) |
| `/foldbackup preview exit` | End the preview |
| `/foldbackup rollback chunk`<br>`from <snapshot-id> [at <x> <z>]` | Roll back a single chunk in the current dimension (defaults to current chunk) |
| `/foldbackup rollback chunk`<br>`from <snapshot-id>`<br>`in <dimension> at <x> <z>` | Roll back a single chunk in a specified dimension |
| `/foldbackup rollback chunk blocks`<br>`from <snapshot-id>`<br>`[at <x> <z>]` or `[in <dimension> at <x> <z>]` | Roll back only blocks, block entities, and POI of a chunk (preserving current entities) |
| `/foldbackup rollback chunk entities`<br>`from <snapshot-id>`<br>`[at <x> <z>]` or `[in <dimension> at <x> <z>]` | Roll back only entities of a chunk (leaving blocks and block entities untouched) |

**Snapshot list and space statistics guide & example (Mod / TUI / CLI)**:

<div class="spoiler">

<p>The snapshot list is displayed <strong>newest first</strong>. The in-game mod displays a compact chat layout with the same English labels, while the TUI (<code>1. List snapshots</code>) and CLI (<code>snapshot list</code>) share the same full table output, with each metric corresponding one-to-one.</p>

<table>
  <thead>
    <tr>
      <th>Mod</th>
      <th>TUI / CLI</th>
      <th>Meaning</th>
    </tr>
  </thead>
  <tbody>
    <tr>
      <td><code>Stored</code></td>
      <td><code>Stored</code></td>
      <td>Actual repository disk usage (deduplicated data blocks + <code>index.db</code> index file)</td>
    </tr>
    <tr>
      <td><code>Unique</code> / <code>Shared (All)</code></td>
      <td><code>Unique</code> / <code>Shared [All]</code></td>
      <td>Space referenced by a single snapshot only / shared across multiple snapshots; <code>All</code> is baseline data referenced by every snapshot</td>
    </tr>
    <tr>
      <td><code>Pinned (Unique)</code></td>
      <td><code>Pinned (Unique)</code></td>
      <td>Number of pinned snapshots, plus space held exclusively by the pinned snapshot set</td>
    </tr>
    <tr>
      <td>—</td>
      <td><code>Logical (saved %)</code></td>
      <td>Total compressed snapshot size without cross-snapshot deduplication, and the space savings percentage</td>
    </tr>
    <tr>
      <td><code>Size</code></td>
      <td><code>Size</code></td>
      <td>Compressed size of that snapshot itself (not equal to the space freed by deleting it)</td>
    </tr>
    <tr>
      <td><code>Unique</code> (in row)</td>
      <td><code>Unique</code> (column)</td>
      <td>Space immediately freed by deleting that snapshot alone</td>
    </tr>
    <tr>
      <td><code>Reclaim</code> / <code>[PIN]</code></td>
      <td><code>Reclaim</code> / <code>-</code></td>
      <td>Total space freed by deleting continuously from the oldest unpinned snapshot up to the current row in automatic cleanup order (skipping <code>[PIN]</code>)</td>
    </tr>
  </tbody>
</table>

<p><strong>TUI <code>1. List snapshots</code> (identical to CLI <code>snapshot list</code>) example:</strong></p>

<pre style="background-color: #1f1f1f; border: 1px solid #3a3a3a; border-radius: 4px; padding-left: 12px;">Snapshots (5):
Stored: 601.0M (Unique: 350.0M + Shared: 250.0M [All: 50.0M], index: 1.0M) | Logical: 1000.0M (saved 40.0%) | Pinned: 1 (Unique: 80.0M)

#  ID                       Date                 Regions  Files    Size  Unique  Reclaim
----------------------------------------------------------------------------------------
1  S-20260901_120000        2026-09-01 12:00:00      145     88  230.0M  120.0M   410.0M
2  S-20260901_113000        2026-09-01 11:30:00      135     85  210.0M   40.0M   230.0M
3  S-20260901_110000 [PIN]  2026-09-01 11:00:00      125     82  190.0M   80.0M        -
4  S-20260901_103000        2026-09-01 10:30:00      125     82  190.0M   60.0M   190.0M
5  S-20260901_100000        2026-09-01 10:00:00      120     80  180.0M   50.0M    50.0M</pre>

<ul>
  <li><strong>Interaction and pagination</strong>: The mod displays 10 entries per page; hovering over a snapshot row in chat shows its timestamp, region count, and extra file count, clicking it runs <code>/foldbackup info ‹snapshot-id›</code>, and a clickable pagination bar appears at the bottom when there are multiple pages. The TUI displays 15 entries per page and shows pagination key prompts at the bottom when there is more than 1 page (selection screens for export, delete, pin, and archive creation use the compact <code># / ID / Date / Size / Unique</code> table).</li>
  <li><strong>Batch deletion estimate</strong>: When you need to delete any combination of snapshots, use <code>/foldbackup delete --dry-run</code>, CLI <code>snapshot delete --dry-run</code>, or the TUI deletion confirmation screen to see the exact space reclaimed.</li>
</ul>

</div>

---

## Key Configuration Options

The configuration file is located at `config/foldbackup-server.toml` in the working directory by default (both singleplayer clients and dedicated servers use this filename). Names in the table use the form `group.key`.

| Option | Default | Description |
| --- | --- | --- |
| `general.enabled` | `true` | Enable automatic backups (scheduled, startup, and shutdown; manual `/foldbackup backup` commands remain available) |
| `general.backupPath` | `./foldbackups` | Backup root relative to the game's working directory; absolute paths are also supported. A dedicated server uses it as the repository; singleplayer creates one repository per world folder under it |
| `general.compressionLevel` | `6` | Zstd compression level, from 1 to 22 |
| `scheduling.intervalMinutes` | `30` | Accumulated player online time between automatic backups, in minutes |
| `scheduling.minIntervalMinutes` | `10` | Minimum wall-clock time between backups, in minutes |
| `scheduling.savePauseStallSeconds` | `300` | Abort the backup and restore world auto-saving when the world scan makes no progress for this many seconds; 0 disables the check |
| `scheduling.backupOnStart` | `false` | Back up on startup |
| `scheduling.backupOnStop` | `false` | Back up on shutdown |
| `retention.enabled` | `true` | Enable automatic cleanup (including active thinning and age, size, and free-space limits) |
| `retention.maxSizeGB` | `50` | Target repository size after cleanup, in GiB; 0 means unlimited |
| `retention.minFreeSpaceGB` | `5` | Target free space on the file system, in GiB; 0 disables this limit |
| `retention.maxAgeDays` | `0` | Maximum snapshot retention age, in days; 0 means unlimited |
| `retention.thinning.mode` | `OFF` | Active thinning mode; one of `OFF` (disabled, age/size/free-space limits only), `POWER` (power-law min-gap thinning), `GFS` (hourly/daily/weekly/monthly retention) |
| `retention.thinning.keepRecentSnapshots` | `64` | Shared by `POWER` and `GFS`: protect the newest N snapshots from active thinning; 0 exempts only the newly committed latest snapshot |
| `retention.thinning.power.r0` | `0.0` | `POWER` mode: near-term plateau target density (snapshots/day, range 0.0–1440.0); `0.0` automatically follows `1440 / scheduling.intervalMinutes` |
| `retention.thinning.power.d0` | `2.0` | `POWER` mode: plateau knee age in days (range 0.01–365.0); kept nearly intact inside this window before smooth power-law decay |
| `retention.thinning.power.p` | `1.5` | `POWER` mode: far-term power-law decay exponent (range 1.05–3.00, recommended 1.25–1.65; larger values make older snapshots sparser) |
| `retention.thinning.power.q` | `4.0` | `POWER` mode: knee transition sharpness (range 1.0–12.0; larger values make the plateau boundary closer to a hard cutoff) |
| `retention.thinning.power.maxGapDays` | `30` | `POWER` mode: maximum allowed gap for old snapshots in days (range 0–36500); 0 means uncapped |
| `retention.thinning.gfs.hourly` | `72` | `GFS` mode: divide by natural hours and keep the latest 1 snapshot for each hour with snapshots, retaining the newest N; 0 disables this tier |
| `retention.thinning.gfs.daily` | `14` | `GFS` mode: divide by natural days and keep the latest 1 snapshot for each day with snapshots, retaining the newest N; 0 disables this tier |
| `retention.thinning.gfs.weekly` | `8` | `GFS` mode: divide by natural weeks (Monday-start) and keep the latest 1 snapshot for each week with snapshots, retaining the newest N; 0 disables this tier |
| `retention.thinning.gfs.monthly` | `12` | `GFS` mode: divide by natural months and keep the latest 1 snapshot for each month with snapshots, retaining the newest N; 0 disables this tier |
| `performance.regionThreads` | `0` | Number of worker threads; 0 selects automatically |
| `performance.regionMemoryLimitMB` | `0` | Memory budget for streaming tasks, in MiB; 0 selects automatically |
| `logging.progressLogIntervalSeconds` | `3` | Seconds between progress log messages (1 is most verbose, 300 is least) |
| `localization.defaultLanguage` | `en_us` | Language used when player language detection is disabled or the reported language is unsupported; one of `zh_cn`, `en_us`, `es_es`, `pt_br`, `ru_ru` |
| `localization.autoDetectPlayerLanguage` | `true` | Use each player's reported language when it is supported |

<blockquote style="border: 0 solid #d29922; border-width: 0 0 0 4px; border-color: #d29922; padding-left: 12px;">
  <p><strong style="color: #d29922;">Warning — Automatic cleanup may delete all unpinned snapshots.</strong> Active thinning is off by default (<code>retention.thinning.mode = "OFF"</code>), leaving only repository size (50 GiB) and free space (5 GiB) bounds, so automatic cleanup can delete recent snapshots to satisfy those targets; even with active thinning enabled, <code>keepRecentSnapshots</code> only shields snapshots from active thinning, while hard limits still evict oldest first when age, capacity, or free-space limits trigger.</p>
  <p>Pin important snapshots with <code>/foldbackup pin &lt;snapshot-id&gt;</code> (or via CLI/TUI) to enable snapshot protection and exempt them from both active thinning and hard-limit cleanup; setting <code>maxSizeGB</code>, <code>minFreeSpaceGB</code>, and <code>maxAgeDays</code> to 0 disables only the age/capacity/free-space limits—to disable all automatic cleanup completely, set <code>retention.enabled</code> to <code>false</code> (or also keep <code>retention.thinning.mode = "OFF"</code>).</p>
</blockquote>

`general.excludePatterns` matches paths relative to the world directory, using `/` as the path separator without a leading `/`. By default, it excludes `**/session.lock`, `**/backups`, `**/.backups`, `**/*.wip`, and `**/DistantHorizons.sqlite`. If a directory matches, its entire subtree is excluded, and a trailing `/` (such as `backups/`) matches directories only. For filtering options when creating offline snapshots via the CLI / TUI, see "Create a Backup" above.

---

## License and Acknowledgments

FoldBackup's project metadata declares the LGPL v3 license.

LRH is based on the Linear region format. The original project, [LinearRegionFileFormatTools](https://github.com/xymb-endcrystalme/LinearRegionFileFormatTools), is licensed under BSD-2-Clause. Thanks to its original author and contributors.

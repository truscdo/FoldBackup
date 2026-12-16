# FoldBackup

[English](../../README.md) | 简体中文 | [Español](README.es.md) | [Português (Brasil)](README.pt-br.md) | [Русский](README.ru.md)

FoldBackup 是面向 Minecraft NeoForge 服务端或客户端的世界备份工具，支持`快照备份`、`全量回档`、`归档压缩`、`历史区块预览`和`区块回档`。

`快照`的储存使用与 Git 类似的内容去重方案并针对 MC 存档特性优化：每次备份仅记录新增或变更的文件，排除因游戏重写导致的内容不变二进制改变的部分；region文件以 LRH 格式压缩、非region文件以 Zstd 压缩。在 1.21.1 NeoForge 80+ Mod 生存服中使用默认参数时，平均可以节约一半大小的快照储存空间。

同一个 JAR 既可以安装为 NeoForge 模组，也可以作为独立工具运行，提供独立命令行（CLI）和交互菜单（TUI），方便在游戏关闭时使用功能。

- **运行环境**：按游戏版本分别提供适配构建，每个 JAR 仅适配其对应的 Minecraft 版本。

  | Minecraft | NeoForge | Java |
  | --- | --- | --- |
  | `1.21.1` | `21.1.1+` | `21+` |
  | `1.21.11` | `21.11.42+` | `21+` |
  | `26.1.2` | `26.1.2.71+` | `25+` |
  | `26.2` | `26.2.0.57+` | `25+` |
  | `26.3` | `26.3.0.76+` | `25+` |

  独立 CLI / TUI 模式可在 Java `21+` 上运行，不受游戏版本限制，兼容大部分 MC 版本
- **安装要求**：仅需安装在**服务端**（或单机客户端）；连入服务器的玩家客户端**无需**安装本模组即可使用全部功能（包括游戏内区块历史预览）

## 主要功能

- **在线备份**：按玩家在线时间定时备份，支持手动触发，以及可选的启动、关闭时备份
- **离线备份**：可以在不启动游戏的情况下使用 TUI 或者 CLI 备份游戏存档
- **快照压缩**：region文件以 LRH 格式压缩、非region文件以 Zstd 压缩
- **内容去重**：新建快照的未变化内容不占用空间，并且处理了 MC 区块扇区重排、区块在 .mca 与 .mcc 之间迁移、.mca 区块头时间戳改变等导致的命中失效
- **快照管理**：可查看快照仓库空间摘要及每个快照的独占空间、共享空间与累计可清空间，预估快照删除释放空间
- **自动清理**：支持可配置的自动清理（支持 `POWER` / `GFS` 主动抽稀与快照时间、占用空间、剩余空间限制），可以为重要快照开启快照保护（`PIN`）以豁免自动清理
- **区块预览与回档**：在游戏中预览区块历史景象，允许指定快照中的单个区块恢复到世界中；可以在不启动游戏的情况下使用 CLI 对游戏存档进行区块回档，用于解决异常区块或者实体过多导致游戏崩溃的问题
- **快速全量回档**：将快照导出为 Minecraft 游戏存档时，如果指定的位置已存在游戏存档，会跳过不变的部分加速回档过程
- **归档压缩**：可以创建高压缩率的完整归档或区块级的差异归档用于分发或储存，归档文件可以回档为游戏存档或导入归档到快照仓库；对于服务器场景，可以通过差异归档仅传输游戏存档的更改部分，在本地实现地图编辑

> [!NOTE]
> **快照（Snapshot）与归档（Archive）的区别**：
>
> - **快照**：日常高频自动/手动备份，增量去重存储在本地仓库中，用于快速回档、导出和单区块恢复；在默认压缩等级 6 时，不考虑内容去重，一个完整快照的总大小大约为原始存档的40%-50%。
> - **归档**：面向高压缩率的独立压缩文件，支持完整归档和差异归档；差异归档以一个完整归档作为基准，仅保存变更部分，压缩率略优于完整归档；适合异地冷备、跨机器同步或分发游戏存档；在默认压缩等级 19 时，一个完整归档的大小大约为原始存档的30%-40%。

### LRH 与 Linear

**LRH 是基于 Linear region 格式的流式实现版本**，用于 FoldBackup 的 Region 数据压缩与存储。原始项目为 [xymb-endcrystalme/LinearRegionFileFormatTools](https://github.com/xymb-endcrystalme/LinearRegionFileFormatTools)，感谢其提供的格式设计与实现。

另外新增了 LRHD 格式用于记录归档中的区块差异，实现区块级差异备份与储存。

## 快速开始

### 创建备份

1. 将 FoldBackup JAR 放入 NeoForge 服务端或单机客户端的 `mods/` 目录。
2. 启动游戏并加载世界，等待 FoldBackup 初始化完成。
3. 在游戏内以权限等级 2 或更高的身份执行：

   ```text
   /foldbackup backup --force
   /foldbackup list
   ```

   单机游戏存档即使未开启作弊，主机玩家也能使用这些命令；通过局域网加入的其它玩家不能使用。

默认快照仓库目录是游戏运行目录下的 `foldbackups/`，可以通过 `general.backupPath` 修改。专用服务器直接以此目录作为快照仓库，单机则使用 `foldbackups/<游戏存档目录名>`，每个游戏存档各自持有独立快照仓库。

默认开启自动备份，间隔按有玩家在线时的累计时间计算。手动备份也受最小备份间隔限制，需要跳过该间隔时可以使用 `/foldbackup backup --force`。

即使不在游戏内安装mod，也可以通过独立 CLI 或 TUI 对任意版本的 Minecraft 存档离线创建快照：

<details>
<summary>点击展开使用 CLI / TUI 离线创建备份的说明</summary>

> TUI 或者 CLI 运行前需要先导出随 JAR 打包的运行库（这个设计是为了避免 Mod 与 CLI 的依赖冲突），然后再运行 TUI 或者 CLI （如果使用 TUI 快速启动脚本，则可以忽略）。
>
> ```bash
> # 服务器 foldbackups/
> java -jar ../mods/foldbackup-<版本>.jar extract
>
> # 单机 foldbackups/<游戏存档目录名>
> java -jar ../../mods/foldbackup-<版本>.jar extract
> ```
>
> 命令默认参数都是以当前目录为目标游戏存档的快照仓库目录（专用服务器为 `foldbackups/`，单机为 `foldbackups/<游戏存档目录名>`）为默认值，如果运行位置不同，需要修改对应参数。

**离线备份前必须先关闭游戏或退出当前游戏存档。**

**使用 CLI 创建快照：**

```bash
# 使用默认过滤规则创建快照
java -jar ../mods/foldbackup-<版本>.jar snapshot create --world ../world

# 追加额外排除规则（含 * / ** 的规则在 Shell 中需加引号以防提前展开）
java -jar ../mods/foldbackup-<版本>.jar snapshot create --world ../world \
  --exclude "**/DistantHorizons.sqlite" \
  --exclude "cache/"
```

- `--world <目录>`：必填，指向游戏存档目录。
- `--exclude <glob>`：可选，可重复传入，在默认过滤规则基础上追加排除项。

**使用 TUI 创建快照：**

在快照仓库目录运行 `java -jar ../mods/foldbackup-<版本>.jar tui`（或启动脚本），选择菜单 **`6. Create snapshot from world save`**，按提示依次输入：

1. **游戏存档目录**：输入游戏存档目录路径（直接回车返回主菜单）。
2. **额外排除规则**：界面会先列出默认保护规则；如需追加，可在单行以逗号分隔输入多条规则（兼容 `{a,b}`，例如 `**/DistantHorizons.sqlite, cache/`），直接回车表示不追加，`0` 返回上一步，规则非法时会原地提示重输。
3. **线程数**：输入正整数，直接回车自动选择，`0` 返回上一步。

**文件过滤规则说明：**

- 离线创建快照固定保留 4 条核心默认规则：`**/session.lock`、`**/backups`、`**/.backups`、`**/*.wip`（与 Mod 默认配置不同，离线模式默认不排除 `**/DistantHorizons.sqlite`，如需排除请按上述方式手动追加）。
- 规则按游戏存档目录内的相对路径匹配，路径分隔符使用 `/` 且**不能以 `/` 开头**（例如写 `backups/` 而非 `/backups/`）；支持 `*`、`**`、`?`、`[...]`、`{a,b}`。
- 匹配目录时会跳过整个子目录树；以 `/` 结尾的规则（如 `cache/`）仅匹配目录，不匹配同名文件。空规则、前导 `/` 或非法 glob 语法会直接报错中止。

</details>

### 快速启动 TUI

如果希望少敲命令，可以把下面的脚本保存到快照仓库目录，命名为 `foldbackup-tui.bat` 或 `foldbackup-tui.sh`（Linux 下需 `chmod +x`）。脚本会依次在自身所在目录、`../mods`、`../../mods` 中查找 JAR，并自动导出运行库。

<details>
<summary>点击展开 Windows 启动脚本（<code>foldbackup-tui.bat</code>）</summary>

```bat
@echo off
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
exit /b 0
```

</details>

<details>
<summary>点击展开 Linux / macOS 启动脚本（<code>foldbackup-tui.sh</code>）</summary>

```sh
#!/bin/sh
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
exec java -jar "$JAR" tui --snapshot-root "$SCRIPT_DIR" --archive-root "$SCRIPT_DIR" --lib "$SCRIPT_DIR/.foldbackup-cli"
```

</details>

### 区块回档

支持游戏内使用命令预览与回档单个区块，同时也支持使用 CLI 直接操作游戏存档回档单个区块。

在游戏中可以使用 `/foldbackup preview from <快照ID>`（默认预览脚下所在区块）或 `/foldbackup preview from <快照ID> at <x> <z>` 对目标快照和目标区块进行预览，这条命令会改变目标区块在客户端显示的内容，替换为目标快照时间的区块景象，不会真正地修改区块；
`x` 与 `z` 是区块坐标，可以通过 F3 信息显示，或者将方块坐标除以 16 并向下取整获得；
预览时目标区块会显示蓝色粒子效果进行区分，使用 `/foldbackup preview exit` 即可退出预览。

游戏内回档可使用 `/foldbackup rollback chunk from <快照ID>`（默认回档玩家当前所在区块）；也可以追加 `at <x> <z>` 或 `in <维度> at <x> <z>` 指定坐标和维度（服务端控制台或 RCON 执行时必须显式指定坐标），或使用 `blocks`（仅恢复地形、方块实体与 POI，保留当前实体）与 `entities`（仅恢复实体，不动地形与方块实体）限定范围，例如 `/foldbackup rollback chunk blocks from <快照ID> at <x> <z>` 或 `/foldbackup rollback chunk entities from <快照ID> in <维度> at <x> <z>`。目标区块必须已经加载到内存中；未加载的区块请使用下面的 CLI 离线回档方式：

<details>
<summary>点击展开 CLI 离线回档的说明</summary>

> TUI 或者 CLI 运行前需要先导出随 JAR 打包的运行库（这个设计是为了避免 Mod 与 CLI 的依赖冲突），然后再运行 TUI 或者 CLI （如果使用TUI快速启动脚本，则可以忽略）。
>
> ```bash
> # 服务器 foldbackups/
> java -jar ../mods/foldbackup-<版本>.jar extract
>
> # 单机 foldbackups/<游戏存档目录名>
> java -jar ../../mods/foldbackup-<版本>.jar extract
> ```
>
> 命令默认参数都是以当前目录为目标游戏存档的快照仓库目录（专用服务器为 `foldbackups/`，单机为 `foldbackups/<游戏存档目录名>`）为默认值，如果运行位置不同，需要修改对应参数。

**离线回档前必须先关闭游戏或退出当前游戏存档。**

列出快照：

```bash
java -jar ../mods/foldbackup-<版本>.jar snapshot list
```

从列表中复制目标快照 ID，然后执行区块回档。以下命令会将主世界 `world` 中区块 `[x, z]` 恢复到该快照的状态：

```bash
java -jar ../mods/foldbackup-<版本>.jar snapshot rollback <快照ID> --world ../world --chunk <区块X> <区块Z> [--scope <all|blocks|entities>]
```

`--world` 指向目标维度目录：`1.21.x` 及更早版本中主世界使用游戏存档目录、下界使用 `../world/DIM-1`、末地使用 `../world/DIM1`；`26.1+` 原版维度位于 `../world/dimensions/minecraft/overworld`（或 `the_nether` / `the_end`），自定义维度使用其 `dimensions/<命名空间>/<路径>` 目录。`--chunk` 接收有符号整数区块坐标，不是方块坐标。`--scope` 默认为 `all`，也可指定为 `blocks`（仅地形、方块实体与 POI）或 `entities`（仅实体）。CLI 会在执行前要求确认；可追加 `--yes` 跳过确认。

默认情况下，CLI 会恢复目标区块的地形、方块实体、可恢复的实体数据，以及快照中该区块的兴趣点（POI）数据，包括票据占用状态；不会恢复玩家数据或世界级配置。

</details>

### 整体回档

因为性能问题，暂不支持在游戏内进行整体回档，但是可以使用 TUI 或者 CLI 对整个游戏存档进行回档。

> TUI 或者 CLI 运行前需要先导出随 JAR 打包的运行库（这个设计是为了避免 Mod 与 CLI 的依赖冲突），然后再运行 TUI 或者 CLI （如果使用TUI快速启动脚本，则可以忽略）。
>
> ```bash
> # 服务器 foldbackups/
> java -jar ../mods/foldbackup-<版本>.jar extract
>
> # 单机 foldbackups/<游戏存档目录名>
> java -jar ../../mods/foldbackup-<版本>.jar extract
> ```
>
> 命令默认参数都是以当前目录为目标游戏存档的快照仓库目录（专用服务器为 `foldbackups/`，单机为 `foldbackups/<游戏存档目录名>`）为默认值，如果运行位置不同，需要修改对应参数。

```bash
# 服务器 foldbackups/
java -jar ../mods/foldbackup-<版本>.jar tui

# 单机 foldbackups/<游戏存档目录名>
java -jar ../../mods/foldbackup-<版本>.jar tui
```

在菜单中选择“2. Export snapshot as world save”（导出快照为游戏存档），按提示选择快照、导出为游戏存档目录还是 ZIP，再输入输出路径。路径可以直接回车使用默认值（`world-export/<快照ID>`，ZIP 为同名 `.zip`）。

> [!IMPORTANT]
> 导出到正在使用的游戏存档目录进行回档前，**请先关闭游戏或退出当前游戏存档**。

导出为游戏存档目录时，目标可以指向已有的游戏存档：程序只更新与快照不同的文件，相同的文件会进行跳过。导出前会进行检查，检查完成后选择“1 = overwrite”会保留目标目录中多出的文件，选择“2 = delete extra”会删除这些文件，使游戏存档与快照完全一致。之后的线程数提示可以直接回车使用默认设置。

CLI 也可以完成同样的导出快照为游戏存档：`snapshot export <快照ID> --output <目录>`。`--zip` 导出 ZIP；导出为游戏存档目录可加 `--delete-extra` 删除多出的内容；`--dry-run` 只输出统计，不写入也不删除。

### 完整归档与差异归档

归档用于储存和分发游戏存档，以高压缩率为目标，性能占用较大，因此仅提供CLI和TUI实现。

创建归档前需要有对应的快照，可以在游戏内备份，也可以用TUI或CLI创建。在TUI主菜单选择“5. Create archive”（创建归档），选择快照和归档类型即可；差异归档需要选择一个更早的快照作为对比基准，只保存变化的部分。

归档可以回档为游戏存档（TUI 主菜单为“7. Export archive as world save”）或者导入归档到快照仓库（TUI 主菜单为“8. Import all archives into snapshot repository”）。回档为游戏存档时如果目标位置已有游戏存档，同样会以该游戏存档为基础进行更新，选择“delete extra”会删除归档中不存在的文件。将归档作为游戏存档分发方案时，可以将mod与tui启动脚本一起打包（脚本内容见上方说明）。

归档格式与游戏版本无关，对于mod不支持的版本，也可以使用CLI或者TUI进行压缩。

### 快照自动清理

自动清理支持简单的快照过期和空间限制，同时也支持控制快照“近密远疏”的主动抽稀。

每次提交新快照都会按顺序执行自动清理：先执行**主动抽稀**，再在剩余快照上执行**硬边界限制**（年龄、容量与剩余空间，按最旧优先清理）。

默认 `retention.thinning.mode = "OFF"`，不会进行主动抽稀。如果希望降低旧快照的密度，将空间用于近期快照，可将模式设为 `POWER` 或 `GFS`：

- **`POWER`（平滑平台 + 幂律最小间隔抽稀）**：在近端拐点窗口（默认 `d0 = 2.0` 天）内保持近似全留，随着快照距今时间越久，按幂律平滑淘汰最拥挤的中间快照；除最新 `keepRecentSnapshots` 条快照与 `PIN` 快照外，还会额外保留最旧 1 条历史锚点快照。
- **`GFS`（按小时/日/周/月多级保留，即“祖父-父-子”策略）**：按游戏本地时区划分自然小时、自然日、自然周（周一为界）与自然月，分别保留最近 N 个**实际有快照的**小时、天、周、月（**每个周期只留最新 1 份**）。没有产生快照的停服空闲时段会自动跳过，不占用名额；未被任何层级选中且未开启保护的快照会被清理。

两种模式共用 `keepRecentSnapshots` 按条数保护近期快照（默认 `64` 条，按默认 30 分钟在线备份周期约对应最近 32 小时游玩进度），这样即使多日无人上线，重新上线触发备份时也不会立即抽稀上一次游玩的细粒度快照；刚提交的新快照与所有开启快照保护（`PIN`）的快照始终豁免主动抽稀。

<details>
<summary>点击展开主动抽稀配置示例与推荐参数</summary>

在 `config/foldbackup-server.toml` 中按需调整 `[retention.thinning]` 分组：

```toml
[retention.thinning]
# OFF（关闭，仅超限兜底）| POWER（平滑平台 + 幂律最小间隔）| GFS（按小时/日/周/月多级保留）
mode = "POWER"
# POWER 与 GFS 共用：保护最新 N 条快照免于主动抽稀（0 = 仅豁免刚提交的最新 1 条）
keepRecentSnapshots = 64

[retention.thinning.power]
# 近端平台目标密度（份/天）；0.0 = 自动按 1440 / scheduling.intervalMinutes 计算
r0 = 0.0
# 平台拐点天数（0.01–365.0）；默认 2.0 天，在此窗口内近乎全留，之后平滑幂律降密
d0 = 2.0
# 远期幂律衰减指数（1.05–3.00；推荐 1.5）
p = 1.5
# 拐点过渡锐度（1.0–12.0；推荐 4.0）
q = 4.0
# 远期快照最大间距封顶天数（默认 30，保底每月至少 1 份；0 = 不封顶）
maxGapDays = 30

[retention.thinning.gfs]
# 每个周期级别分别保留多少个快照（每个周期只留最新 1 份；0 = 禁用该层级，非不限）
hourly = 72
daily = 14
weekly = 8
monthly = 12
```

- **`POWER` 参数说明**：理想密度曲线为 $\rho(d) = r_0 / (1 + (d / d_0)^q)^{p / q}$。`r0 = 0.0` 时自动跟随 `scheduling.intervalMinutes`（例如 30 分钟对应 `48 份/天`、20 分钟对应 `72 份/天`）；`d0` 直接控制近端完整保留天数（默认 `2.0` 天）；`p` 越大远期衰减越快。
- **`GFS` 参数说明**：`hourly` / `daily` / `weekly` / `monthly` 仅统计**实际产生过快照的时段**，停服没有快照的空窗期会自动跳过、不占名额；如果某个时段内已包含 `keepRecentSnapshots` 或 `PIN` 保护的快照，则会计入名额且不再重复加留；某一项设为 `0` 表示关闭该层级，而不是不限数量。

**推荐档位与快照数量上限（按默认 `scheduling.intervalMinutes = 30` 测算）：**

> 下表上限按 **24 小时连续满在线**（每天 48 份）且不含 `PIN` 保护快照测算；实际因按玩家在线时间累计触发，多数场景不会填满上限（`POWER` 下日均游玩数小时通常只有上限的一半左右；`GFS` 因跳过空白时段，长期名额仍会逐步占满）。若触及 `maxSizeGB` / `minFreeSpaceGB` / `maxAgeDays` 硬边界限制，仍会按最旧优先继续清理。

**`POWER` 模式推荐档位：**

| 档位 | `keepRecentSnapshots` | `r0` | `d0` | `p` | `q` | `maxGapDays` | 3 天 (72h) | 1 周 (7天) | 1 月 (30天) | 1 年 (365天) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 高密保守（高一级） | `96` *(48h)* | `0.0` | `3.0` | `1.25` | `4.0` | `14` | **144** *(全留)* | **249** | **387** | **539** |
| 标准均衡（当前默认） | `64` *(32h)* | `0.0` | `2.0` | `1.5` | `4.0` | `30` | **124** | **178** *(峰值 179)* | **231** *(峰值 232)* | **268** *(峰值 271)* |
| 紧凑省盘（低一级） | `24` *(12h)* | `0.0` | `1.0` | `1.65` | `4.0` | `30` | **83** | **98** | **111** | **128** *(峰值 129)* |

- *峰值*指 24/7 连续演进过程中因离散跨度倍增切换产生的 ±1~3 份局部波动上限。

**`GFS` 模式推荐档位：**

| 档位 | `keepRecentSnapshots` | `hourly` | `daily` | `weekly` | `monthly` | 3 天 (72h) | 1 周 (7天) | 1 月 (30天) | 1 年 (365天) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 高密保守（高一级） | `96` *(48h)* | `168` | `30` | `12` | `24` | **120** | **216** | **239** *(238–239)* | **258** *(253–258)* |
| 标准均衡（当前默认） | `64` *(32h)* | `72` | `14` | `8` | `12` | **104** | **108** | **119** *(116–119)* | **132** *(128–132)* |
| 紧凑省盘（低一级） | `24` *(12h)* | `24` | `7` | `4` | `12` | **38** | **42** *(41–42)* | **46** *(43–46)* | **56** *(53–56)* |

- 低一级将 `keepRecentSnapshots` 同步调低至 `24`（12 小时），避免默认的 `64`（32 小时）直接覆盖 `hourly = 24`；若仅修改 `[retention.thinning.gfs]` 为 `24 / 7 / 4 / 12` 而保留 `keepRecentSnapshots = 64`，则 3 天 / 1 周 / 1 月 / 1 年上限分别为 **66** *(65–66)* / **70** *(68–70)* / **73** *(70–73)* / **83** *(81–83)*。
- 括号内范围为起始时刻跨越不同自然周、自然月边界时的波动区间，上限取最大值。

</details>

## 常用游戏内命令

| 命令 | 用途 |
| --- | --- |
| `/foldbackup backup` | 手动创建快照 |
| `/foldbackup backup --force` | 跳过最小备份间隔触发备份 |
| `/foldbackup list [页码]` | 分页查看快照列表（每页 10 条）与仓库空间摘要（独占、共享与累计可清空间） |
| `/foldbackup status` | 查看任务状态 |
| `/foldbackup info <快照ID>` | 查看快照详情与当前独占/共享空间分布 |
| `/foldbackup delete [--dry-run] <id1> [id2 ...]` | 删除一个或多个快照，或加 `--dry-run` 预估可释放空间 |
| `/foldbackup pin <快照ID>` | 为快照开启快照保护（`PIN`），防止被自动清理或手动删除 |
| `/foldbackup unpin <快照ID>` | 取消快照的快照保护（`PIN`） |
| `/foldbackup preview from <快照ID> [at <x> <z>]` | 预览当前维度的历史区块（省略坐标时默认当前区块） |
| `/foldbackup preview exit` | 结束预览 |
| `/foldbackup rollback chunk from <快照ID> [at <x> <z>]` | 回档当前维度的单个区块（省略坐标时默认当前区块） |
| `/foldbackup rollback chunk from <快照ID> in <维度> at <x> <z>` | 回档指定维度的单个区块 |
| `/foldbackup rollback chunk blocks from <快照ID> [in <维度> at <x> <z> \| at <x> <z>]` | 仅回档区块的方块、方块实体与 POI（保留当前实体） |
| `/foldbackup rollback chunk entities from <快照ID> [in <维度> at <x> <z> \| at <x> <z>]` | 仅回档区块的实体（不改动方块与方块实体） |

<details>
<summary>点击展开快照列表与空间统计说明及示例（Mod / TUI / CLI）</summary>

快照列表按**最新优先**展示。Mod 在中文环境下显示中文表头，TUI（`1. List snapshots`）与 CLI（`snapshot list`）共用同一套英文输出，各项数据一一对应。

| Mod（中文） | TUI / CLI（英文） | 含义 |
| --- | --- | --- |
| `总占用` | `Stored` | 仓库实际磁盘占用（去重后的数据块 + `index.db` 索引文件） |
| `独占` / `共享 (全局)` | `Unique` / `Shared [All]` | 仅被单个快照引用 / 被多个快照共用的空间；全局(All)为被全部快照共同引用的基础数据 |
| `快照保护 (独占)` | `Pinned (Unique)` | 已开启快照保护（`PIN`）的快照数量，以及仅由受保护快照集合独占的空间 |
| — | `Logical (saved %)` | 未跨快照去重时的压缩体积总和，以及去重节省比例 |
| `大小` | `Size` | 该快照自身的压缩体积（不等于删除它可释放的空间） |
| `独占`（行内） | `Unique`（列） | 单独删除该快照可立即释放的空间 |
| `累计可清` / `[PIN]` | `Reclaim` / `-` | 按自动清理顺序，从最旧的未受保护快照起连续删到当前行（跳过 `[PIN]`）总共可释放的空间 |

**TUI `1. List snapshots`（与 CLI `snapshot list` 相同）示例：**

```text
Snapshots (5):
Stored: 601.0M (Unique: 350.0M + Shared: 250.0M [All: 50.0M], index: 1.0M) | Logical: 1000.0M (saved 40.0%) | Pinned: 1 (Unique: 80.0M)

#  ID                       Date                 Regions  Files    Size  Unique  Reclaim
----------------------------------------------------------------------------------------
1  S-20260901_120000        2026-09-01 12:00:00      145     88  230.0M  120.0M   410.0M
2  S-20260901_113000        2026-09-01 11:30:00      135     85  210.0M   40.0M   230.0M
3  S-20260901_110000 [PIN]  2026-09-01 11:00:00      125     82  190.0M   80.0M        -
4  S-20260901_103000        2026-09-01 10:30:00      125     82  190.0M   60.0M   190.0M
5  S-20260901_100000        2026-09-01 10:00:00      120     80  180.0M   50.0M    50.0M
```

- **交互与分页**：Mod 每页 10 条，玩家在聊天栏中悬停快照行可查看时间、region文件数与额外文件数，点击可直接运行 `/foldbackup info <快照ID>`，多页时底部显示可点击翻页栏；TUI 每页 15 条，超过 1 页时底部提示翻页按键（导出为游戏存档、删除、快照保护、创建归档等选择界面使用 `# / ID / Date / Size / Unique` 精简表）。
- **批量删除预估**：需要删除任意组合的快照时，可用 `/foldbackup delete --dry-run`、CLI `snapshot delete --dry-run` 或 TUI 删除确认界面查看精确释放量。

</details>

## 关键配置

配置文件默认位于运行目录下的 `config/foldbackup-server.toml`（单机客户端与专用服务器均使用此文件名）。下表中的名称使用“分组.键名”表示。

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| `general.enabled` | `true` | 开启自动备份（包括定时、启动时与关闭时备份；关闭后仍可使用手动 `/foldbackup backup` 命令） |
| `general.backupPath` | `./foldbackups` | 相对于游戏运行目录的快照仓库路径，也支持绝对路径。专用服务器直接以它作为快照仓库；单机在其下按游戏存档目录名各建一个快照仓库 |
| `general.compressionLevel` | `6` | Zstd 压缩级别，范围 1–22 |
| `scheduling.intervalMinutes` | `30` | 自动备份的玩家在线时间累计间隔，单位分钟 |
| `scheduling.minIntervalMinutes` | `10` | 两次备份的最小现实时间间隔，单位分钟 |
| `scheduling.savePauseStallSeconds` | `300` | 世界扫描无进展多少秒后中止备份并恢复自动保存；0 表示不检查 |
| `scheduling.backupOnStart` | `false` | 启动时备份 |
| `scheduling.backupOnStop` | `false` | 关闭时备份 |
| `retention.enabled` | `true` | 开启自动清理（包括主动抽稀与年龄、容量、剩余空间限制） |
| `retention.maxSizeGB` | `50` | 清理后的仓库容量目标，单位 GiB；0 表示不限 |
| `retention.minFreeSpaceGB` | `5` | 文件系统剩余空间目标，单位 GiB；0 表示禁用 |
| `retention.maxAgeDays` | `0` | 快照最大保留天数；0 表示不限 |
| `retention.thinning.mode` | `OFF` | 主动抽稀模式；可选 `OFF`（关闭，仅按年龄/容量/剩余空间限制清理）、`POWER`（幂律最小间隔抽稀）、`GFS`（按小时/日/周/月多级保留） |
| `retention.thinning.keepRecentSnapshots` | `64` | `POWER` 与 `GFS` 共用：保护最新 N 条快照免于主动抽稀；0 表示仅豁免刚提交的最新 1 条 |
| `retention.thinning.power.r0` | `0.0` | `POWER` 模式：近端平台目标密度（份/天，范围 0.0–1440.0）；`0.0` 自动按 `1440 / scheduling.intervalMinutes` 跟随备份间隔 |
| `retention.thinning.power.d0` | `2.0` | `POWER` 模式：平台拐点天数（范围 0.01–365.0）；在此窗口内近乎完整保留，之后平滑幂律降密 |
| `retention.thinning.power.p` | `1.5` | `POWER` 模式：远期幂律衰减指数（范围 1.05–3.00，推荐 1.25–1.65；越大远期越稀疏） |
| `retention.thinning.power.q` | `4.0` | `POWER` 模式：拐点过渡锐度（范围 1.0–12.0；越大平台边界越接近硬切换） |
| `retention.thinning.power.maxGapDays` | `30` | `POWER` 模式：远期快照允许的最大间隔天数（范围 0–36500）；0 表示不限制 |
| `retention.thinning.gfs.hourly` | `72` | `GFS` 模式：按自然小时划分，每个有快照的小时保留最新 1 份，共保留最近 N 个；0 表示禁用该层级 |
| `retention.thinning.gfs.daily` | `14` | `GFS` 模式：按自然日划分，每个有快照的日子保留最新 1 份，共保留最近 N 个；0 表示禁用该层级 |
| `retention.thinning.gfs.weekly` | `8` | `GFS` 模式：按自然周（周一为界）划分，每个有快照的周保留最新 1 份，共保留最近 N 个；0 表示禁用该层级 |
| `retention.thinning.gfs.monthly` | `12` | `GFS` 模式：按自然月划分，每个有快照的月保留最新 1 份，共保留最近 N 个；0 表示禁用该层级 |
| `performance.regionThreads` | `0` | 处理工作线程数，0 表示自动 |
| `performance.regionMemoryLimitMB` | `0` | 流式任务内存预算，单位 MiB；0 表示自动 |
| `logging.progressLogIntervalSeconds` | `3` | 进度日志的输出间隔秒数（1 最详细，300 最简略） |
| `localization.defaultLanguage` | `en_us` | 未开启玩家语言检测或上报语言不受支持时使用的语言；可选 `zh_cn`、`en_us`、`es_es`、`pt_br`、`ru_ru` |
| `localization.autoDetectPlayerLanguage` | `true` | 玩家上报的语言受支持时按其显示 |

> [!WARNING]
> **自动清理可能删除全部未受保护的快照。** 默认主动抽稀处于关闭状态（`retention.thinning.mode = "OFF"`），只限制仓库容量（50 GiB）与剩余空间（5 GiB），因此自动清理可能为满足这两个目标而删除较新的快照；即使开启主动抽稀，`keepRecentSnapshots` 也仅保护快照免于主动抽稀，在触发年龄、容量或剩余空间的硬边界限制时仍会按最旧优先继续清理。
>
> 重要快照可使用 `/foldbackup pin <快照ID>`（或通过 CLI / TUI）开启快照保护，可同时豁免主动抽稀与硬边界限制清理；仅将 `maxSizeGB`、`minFreeSpaceGB`、`maxAgeDays` 设为 0 只会关闭年龄/容量/剩余空间限制，如需彻底关闭全部自动清理，请将 `retention.enabled` 设为 `false`（或同时保持 `retention.thinning.mode = "OFF"`）。

`general.excludePatterns` 按游戏存档目录内的相对路径匹配，路径分隔符使用 `/` 且不能带前导 `/`。默认排除 `**/session.lock`、`**/backups`、`**/.backups`、`**/*.wip` 和 `**/DistantHorizons.sqlite`；匹配目录时会排除整个子目录树，以 `/` 结尾的规则（如 `backups/`）仅匹配目录。离线 CLI / TUI 创建快照时的过滤选项见上方「创建备份」。

## 许可证与致谢

FoldBackup 的项目元数据声明采用 LGPL v3 许可证。

LRH 基于 Linear region 格式实现，原始项目 [LinearRegionFileFormatTools](https://github.com/xymb-endcrystalme/LinearRegionFileFormatTools) 采用 BSD-2-Clause 许可证。感谢原作者及贡献者的工作。

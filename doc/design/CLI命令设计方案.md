# CLI 命令设计方案

本文件只定义命令行入口。TUI 的菜单、提示与默认路径见 [TUI 设计方案](TUI设计方案.md)。

## 常用命令

为方便阅读，以下命令均忽略了 `--snapshot-root <dir>`、`--archive-root <dir>`、`--lib <dir>`，实际使用时需要按需添加。

```text
foldbackup extract [--output <dir>]

foldbackup snapshot list
foldbackup snapshot create --world <dir> [--exclude <glob>]... [--threads <N>]
foldbackup snapshot import --all-archive
foldbackup snapshot export <snapshot-id> --output <path> [--zip] [--delete-extra] [--dry-run] [--threads <N>]
foldbackup snapshot delete <snapshot-id>... [--dry-run] [--yes]
foldbackup snapshot pin <snapshot-id>
foldbackup snapshot unpin <snapshot-id>
foldbackup snapshot rollback <snapshot-id> --world <dir> --chunk <x> <z> [--scope <all|blocks|entities>] [--yes]

foldbackup archive create --snapshot <snapshot-id> [--base <snapshot-id>]
foldbackup archive export <archive-file> --output <dir> [--delete-extra] [--dry-run] [--threads <N>]
foldbackup archive verify [<archive-file>]

foldbackup tui
```

## 默认配置

| 参数 | 含义 | 适用命令 | 默认值 |
| --- | --- | --- | --- |
| `--snapshot-root <dir>` | 快照仓库目录 | `snapshot` 全部子命令、`archive create`、`tui` | 工作目录 |
| `--archive-root <dir>` | 归档目录 | `archive` 全部子命令、`snapshot import --all-archive`、`tui` | 工作目录 |
| `--lib <dir>` | 运行库目录 | 除了 `extract` 外的全部命令 | 工作目录下的 `.foldbackup-cli` |

`extract` 用于提取运行库，省略 `--output` 时输出到工作目录下的 `.foldbackup-cli`，与 `--lib` 的默认位置一致。指定其他提取位置后，后续命令需通过 `--lib` 指向该位置。

## 命令语义

以下为目标 CLI 行为约定，不表示所有选项均已实现。

### 导入归档到快照库与创建归档

- `snapshot create --world <dir> [--exclude <glob>]... [--threads <N>]` 直接从游戏存档创建新快照。离线扫描固定保留 `BackupFilter.defaults()` 的 4 条核心保护规则（`**/session.lock`、`**/backups`、`**/.backups`、`**/*.wip`），并支持重复传入 `--exclude <glob>` 追加排除规则。规则使用相对于游戏存档目录、以 `/` 分隔且不含前导 `/` 的 glob 语法（尾 `/` 仅匹配目录，如 `backups/`），空规则、前导 `/` 或非法 glob 语法会立即报错中止；在 Shell 中包含 `*` / `**` 的规则需加引号以防提前展开。
- `snapshot import --all-archive` 扫描归档目录中的全部归档，依据归档依赖关系恢复其中的快照并导入到快照仓库（导入归档到快照库）。缺失依赖或归档损坏时需报告具体文件和原因，不能将不完整的快照标记为导入成功。
- `archive create --snapshot <snapshot-id>` 为指定快照创建完整归档，输出到归档目录。
- 指定 `--base <snapshot-id>` 时，以该快照为基准，与目标快照计算差异并创建差分归档。两个快照都必须存在于快照仓库，`--base` 不接受归档文件路径。
- 差分归档不能独立恢复。导入归档到快照库或导出为游戏存档时，需要归档目录中存在对应基准快照的完整归档；缺失时明确报错，不使用当前快照仓库数据替代归档依赖。

### 导出为游戏存档与输出路径

| 命令 | 导出产物 | `--output` 含义 |
| --- | --- | --- |
| `snapshot export <snapshot-id>` | 指定快照对应的 Minecraft 游戏存档目录 | 最终游戏存档目录路径，不再追加快照名子目录 |
| `snapshot export <snapshot-id> --zip` | 上述游戏存档的 ZIP 包 | 最终 ZIP 文件路径；缺少 `.zip` 时自动补全（`out.tar` 得到 `out.tar.zip`） |
| `archive export <archive-file>` | 目标归档对应的 Minecraft 游戏存档目录 | 最终游戏存档目录路径，不再追加归档名子目录 |

`--output` 为空白或解析后没有文件或目录名（如根路径）时报错，此检查与磁盘状态无关。`--zip` 仅适用于 `snapshot export`。

### 快照保护与多快照删除

- `snapshot pin <snapshot-id>` / `snapshot unpin <snapshot-id>` 为指定快照添加或取消快照保护（幂等操作）。受保护快照豁免自动清理且禁止手动删除，须先 `unpin` 取消快照保护后方可删除。
- `snapshot delete <id1> [id2 ...] [--dry-run] [--yes]` 支持一次删除一个或多个快照，`<id...>` 与 `--dry-run`、`--yes` 允许按任意顺序混排（至少提供 1 个快照 ID）。命令会按输入顺序去重并一次性前置校验全部 ID 的格式、存在性与快照保护状态；任一校验失败直接中止，不执行部分删除。
- `snapshot delete --dry-run` 仅基于内存索引输出各快照独占空间、组合额外释放共享空间及预计总释放空间明细后退出，不要求交互确认，不修改仓库；同时传入 `--dry-run` 与 `--yes` 时按 `--dry-run` 执行。未传 `--dry-run` 时在确认后单次原子提交索引并执行 GC。

### 区块回档

`snapshot rollback` 的作用范围仅为指定维度中的指定区块，不表示整个游戏存档回档。

- `--world <dir>` 指向目标维度目录：`1.21.x` 及更早版本中主世界使用游戏存档目录、下界使用 `<游戏存档目录>/DIM-1`、末地使用 `<游戏存档目录>/DIM1`；`26.1+` 原版维度位于 `<游戏存档目录>/dimensions/minecraft/overworld`（或 `the_nether` / `the_end`），自定义维度使用 `<游戏存档目录>/dimensions/<namespace>/<path>`。程序根据目录确定快照中的维度路径。
- `--chunk <x> <z>` 接收有符号整数区块坐标，不是方块坐标。方块坐标换算为区块坐标时除以 16 并向下取整。
- `--scope <all|blocks|entities>` 控制回档范围（默认 `all`）：
  - `all`：恢复指定区块的地形、方块实体、可恢复的实体数据，以及该区块的 POI 列；实体冲突或跳过情况需在结果中报告。
  - `blocks`：仅恢复地形、方块实体与 POI 列，保留目标游戏存档当前实体（跳过全盘实体扫描）。
  - `entities`：仅恢复目标区块实体（`entities/`），保持 `region/` 与 `poi/` 不变；确认前校验目标方块区块存在于快照且历史实体可恢复，交互摘要一并展示快照与当前槽位的实体计数（缺失实体列按空集处理，历史实体不可恢复时直接报错退出）。
- POI 按快照原样写回（含 `free_tickets` 与列的 `Valid` 标记）。当前范围不包含玩家数据及游戏存档级配置，也不保证与区块外的持票者一致；POI 的处理规则见[单区块回档方案](单区块回档方案.md)。
- 目标游戏存档必须已停止运行，写入前检查游戏存档锁（`session.lock`）；无法取得锁时终止回档。

### 归档校验

`archive verify <archive-file>` 校验指定归档及其恢复所需的依赖；省略文件参数时，校验归档目录中的全部归档。校验包括归档格式、数据完整性和基准依赖是否完整。发现损坏或缺失依赖时报告具体文件并以非零退出码结束；全目录校验应继续检查其余归档，最后汇总结果。

## 已有文件与操作确认

- 两种目录形态的导出为游戏存档（`snapshot export` 与 `archive export`）都采用覆盖语义，目录不存在时自动创建（含缺失的父目录），已存在时就地更新：覆盖与目标清单不同的文件，相同的文件不更改。默认保留目标中不在清单里的内容；指定 `--delete-extra` 时移除它们（`session.lock` 除外），包括不在清单中的整个 region 单元（`.mca` 及其 32×32 范围内的 `.mcc`）。目录非空时必须包含 `level.dat`，写入前取得游戏存档锁。
- `--zip` 输出完整打包。暂存目录建在目标 ZIP 同目录，结束后删除。导出归档为游戏存档只输出目录，没有 ZIP 形态。
- `--dry-run` 只执行检查并输出更改与删除统计，不写入、不删除，但仍取得游戏存档锁，保证统计与随后执行看到同一个游戏存档状态。与 `--zip` 互斥；`--delete-extra` 同样与 `--zip` 互斥。
- 统计始终输出更改、跳过、删除三组；未指定 `--delete-extra` 时删除组只表示目标中将被保留的条目，不执行删除。
- `extract` 允许使用已存在的目录，但遇到同名运行库文件时拒绝覆盖；`archive create` 遇到同名归档也拒绝覆盖。
- 批量导入归档到快照库时，已有且内容一致的快照跳过并报告；相同 ID 对应不同内容时报告冲突，不覆盖已有快照。
- `snapshot delete`（未指定 `--dry-run`）和 `snapshot rollback` 在 CLI 交互式终端中（与 TUI 菜单无关）先显示目标、影响范围与空间释放预估，再要求确认。提供 `--yes` 跳过交互确认；非交互环境未指定 `--yes` 时直接报错，不等待输入。
- `--yes` 仅跳过确认，不跳过游戏存档锁、依赖完整性及数据校验。

## 高级选项

高级选项保留在详细帮助中，不放入常用命令示例。省略时由程序提供合理默认值，具体默认值在实现时确定。`--no-recompress` 只对完整归档有意义，用于差分归档时忽略该选项并提示。

| 选项 | 适用命令 | 用途 |
| --- | --- | --- |
| `--level <N>` | `archive create` | 指定压缩级别 |
| `--exclude <glob>` | `snapshot create` | 追加排除规则（可重复；在默认 4 条核心保护规则基础上追加，相对路径不含前导 `/`） |
| `--no-recompress` | `archive create` | 禁用重新压缩 |
| `--threads <N>` | `archive create`、`archive export`、`snapshot create`、`snapshot export`、`snapshot import --all-archive` | 指定线程数 |
| `--dry-run` | `snapshot export`、`snapshot delete`、`archive export` | 仅预估/检查并输出统计，不写入、不删除 |
| `--yes` | `snapshot delete`、`snapshot rollback` | 跳过交互确认，供脚本或已确认操作使用；默认不启用 |

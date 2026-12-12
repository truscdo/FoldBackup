# LRH 与 LRHD 并行处理方案

本文说明 Mod 在线备份与独立归档工具中 LRH/LRHD 的并行边界。LRH、LRHD 格式定义见[格式设计](LRH与LRHD数据结构.md)。

## 一、整体结构

```text
备份与归档
├─ Minecraft Mod：快照写入 LRH
│  └─ Region 与非region文件任务并行，快照提交由协调线程完成
└─ 独立工具：CLI / TUI 共用归档核心
   ├─ 完整归档 LRH 导出与重压缩
   ├─ 归档回档为游戏存档与导入归档到快照库
   └─ LRHD 差分归档生成
```

Mod 在线备份只写入 LRH blob，不生成 LRHD 差分归档。LRHD 差分归档导出属于独立归档流程。

## 二、Mod 在线备份：LRH

```text
备份任务
├─ Minecraft 主线程：强制保存所有维度并禁用自动保存
├─ foldbackup-worker：执行备份协调流程
│  ├─ RegionProcessor 遍历游戏存档目录并提交有界线程池
│  │  ├─ Region：元数据校验 → 快照复用 / 内容去重 / 流式写入 LRH
│  │  └─ 非region文件：哈希比较 → 复用 / 写入 blob
│  └─ 汇总扫描结果并提交快照索引
└─ Minecraft 主线程：恢复各维度原有保存状态并完成任务
```

- Minecraft API 仅用于主线程上的游戏存档保存与保存状态切换；工作线程通过文件流读取游戏存档文件并处理 LRH。
- Mod 的单线程执行器串行运行备份协调及相关后台操作；并行发生在 `RegionProcessor` 的有界工作池中。

## 三、独立归档工具

CLI 与 TUI 调用同一组归档核心服务。

### 3.1 完整归档 LRH 导出

```text
导出调用线程（协调线程）
├─ 读取快照清单并准备 snapshot.bin 元数据
│  └─ 顺序读取每个 LRH 的 23 B 前缀，统计 chunk_count
├─ 创建临时 TAR 并首先写入 snapshot.bin
├─ 处理 Region
│  ├─ 不重压缩：在调用线程中逐个复制 LRH blob
│  ├─ 重压缩且配额 worker 数 == 1：在调用线程中逐个解压、重压缩并写入 TAR
│  └─ 重压缩且配额 worker 数 > 1
│     ├─ 有界 producer worker pool：每个任务处理一个 .lrh
│     │  └─ 读取 LRH → 解压 NBT → 以 level 19 重压缩 → 输出到共享有界块缓冲
│     └─ 调用线程兼任唯一 TAR writer
│        ├─ 优先选择已完成的 Region 结果，不要求按清单顺序写入
│        ├─ TAR 条目头及 LRH 头使用0占位，完成后回填
│        └─ 缓冲区背压时，选一个未完成的输出改为流式写入以释放缓冲区
├─ 顺序复制非region文件
└─ 完成临时 TAR 后原子提交；失败时删除临时文件
```

- **线程边界：**元数据准备在导出调用线程同步完成。并行分支创建重压缩 worker pool；执行 pipeline 的调用线程同时负责唯一的 TAR 写入。非region文件复制和不重压缩路径也由该调用线程顺序执行。
- **任务粒度：**一个 producer 任务对应一个 `.lrh` Region。worker 领取任务后，从 blob 流式读取并解压 LRH，再把 NBT 流交给 level 19 的压缩器。压缩数据按块送入共享缓冲，不缓存完整 Region 或整个 TAR。
- **writer 的背压协作：**writer 平时先选择已完成的结果写入 TAR。若没有已完成结果、producer 正在等待块缓冲且已用块达到预算边界，它会选择一个已有输出块的未完成 Region，持续将该 Region 当前产生的块写入 TAR 并释放块，使 producer 能继续压缩和产出数据。这是排空输出以解除缓冲区背压。
- **LRH / TAR 收尾：**每个 LRH TAR 条目先写入头部占位，再边消费压缩块边写入条目；对应 producer 完成后，根据摘要补齐 LRH 头部和尾部。所有 Region 与非region文件完成后关闭临时 TAR，再原子移动到目标路径；失败时删除临时 TAR。
- 不重压缩路径和非region文件复制为顺序操作。

### 3.2 归档回档为游戏存档与导入归档到快照库

本文只描述并发结构；回档的检查、统计、决策与删除见[归档到游戏存档](流程/归档到游戏存档.md)，两种回档共用的流程与设计取舍见[离线回档设计方案](离线回档设计方案.md)。

```text
打开归档并建立恢复计划
├─ TarIndex 顺序扫描 TAR 头部，记录条目位置和长度
├─ 校验 snapshot.bin、归档路径及差分归档基准
└─ 建立 Region 与非region文件清单

LRH
├─ 回档为游戏存档
│  ├─ 一个 .lrh Region 对应一个恢复任务
│  ├─ 独立有界输入流 → 流式校验 / 解码 LRH
│  └─ 按区块写出目标同目录临时文件，校验后改名
└─ 导入归档到快照库
   ├─ 一个 .lrh Region 对应一个导入任务
   ├─ 流式校验 LRH 并计算 Region contentHash
   ├─ 按 contentHash 复用或提交 LRH blob
   └─ 保留清单中的源文件属性并生成 RegionEntry

LRHD
├─ LRHD worker pool：每个 LRHD 使用一个顺序 reader 消费单个连续 Zstd 帧
│  ├─ 按索引顺序把当前 Region 的区块变化写入暂存
│  └─ 每完成一个 Region 暂存，就将该 Region 交给 Region worker pool
├─ Region worker pool：并行合并基准 LRH 与对应 Region 的差分
│  └─ 校验替换区块哈希并合并 Region
│     ├─ 回档为游戏存档：校验后写入目标同目录临时文件并改名
│     └─ 导入归档到快照库：暂存完整 LRH blob
└─ 提交
   ├─ 回档为游戏存档: 逐条目落地，不等待整组完成
   └─ 导入归档到快照库: 全部 Region 任务及 LRHD 校验成功后提交清单
```

- **LRH 任务粒度：** 一个待写入的 Region 对应一个任务，以清单中的 Region 路径作为划分。
- **LRH 解码与校验：**`LrhFormat.read` 按长度表顺序流式解压全部 1024 个槽位，并将每槽 NBT 字节交给下游 consumer，不缓存完整 Region。读取过程校验 LRH 签名 / 版本、压缩帧长度、槽位长度、帧是否恰好由长度表覆盖、尾部签名，以及基于 NBT 和长度表计算的 contentHash。
- **回档为游戏存档：**只为需要写入的 Region 建立任务，每个 Region 独立运行。`McaStreamWriter` 逐区块生成标准 MCA，超过 MCA 扇区限制的区块写为 MCC。MCA/MCC 直接写入目标目录下的同目录临时文件，内容哈希校验通过后原子改名落地。已落地的条目不回滚；失败时丢弃当前条目的临时文件。归档整体的完整性校验属于 `archive verify`；回档只校验它实际消费到的帧与区块，不因未写入的区域单独读取归档。
- **导入完整归档到快照库：**完整归档的 Region 按 `contentHash` 共享 LRH 对象。非region文件按内容哈希（`sourceHash`）共享压缩对象。清单中的源文件属性随快照保存；所有对象完成后才提交快照清单。
- **带 LRHD 时：**每个 LRHD reader 按索引顺序消费单个连续 Zstd 帧，将当前 Region 的替换区块暂存到系统临时目录下的独立文件，再交给 Region worker 与基准 LRH 并行合并。reader 与 Region worker 共用有界在途窗口和磁盘 I/O 预算；暂存文件只保留待处理或正在处理的替换区块，不缓存完整 Region。替换区块在消费时逐块校验哈希，失败立即终止。回档为游戏存档只打开存在待写入区域的帧，帧一旦打开就消费到帧尾以完成该帧的校验，未用到的帧不打开；导入归档到快照库仍完整消费并验证所有差分帧。
- **导入差分归档到快照库：**差分清单描述目标快照的全部 Region 和非region文件路径。基准中已有的 `contentHash` 直接复用；缺失的目标 Region 才通过基准 LRH 与 LRHD 合并并编码为 LRH，结果哈希必须与目标清单一致。非region文件按路径覆盖或删除，缺失的内容对象从差分归档导入。LRHD reader 仍完整消费并验证所有差分帧，之后才提交目标快照清单。

## 四、LRHD 差分归档生成

```text
Region 比较与解码任务
├─ 一个目录对应一个比较与解码任务
├─ 解码基准 LRH，仅保留区块哈希
├─ 逐区块解码目标 LRH 并计算哈希
│  ├─ 相同: 释放
│  ├─ 变化: 交给 Zstd 编码器
│  └─ 删除: 仅记录索引
└─ 完成基准与目标 LRH 校验

Zstd 编码器
├─ 一个目录对应一个编码器实例
├─ 由 ZSTDMT 池线程并行压缩，worker 数在帧开始前一次确定
├─ 按 Region 与区块顺序消费变化 NBT
└─ 单帧输出一个连续 Zstd 帧，不另设应用层压缩线程

TAR 写入
├─ 按目录顺序逐个写入，一个目录一个条目
├─ TAR 条目头使用 0 占位，完成后回填
└─ 如果目录内无变化区块则回滚条目（截断占位头）
```

- 每个目标 LRH 只解码一次。
- 由于目录任务大小无法准确估算，如果并行进行，资源分配可能不合理，所以目录任务按顺序处理。
- 解码基准 LRH 在独立线程中运行，因此下一个 Region 的基准 LRH 由一个助手线程提前解码，使压缩任务不因等待而空转。
- 比较与解码任务同一时刻至多持有一个变化区块，写入编码器后所有权转移；反压由编码器内部队列提供
- 每个目录的编码器按当前压缩预算申请尽可能多的 worker，帧内并行度再由 job 数决定。
- lrhd 的写入按照编码布局进行。

## 五、资源分配

区域批处理的线程与内存配额统一由 `BackupResourceBudget` 给出；该范围之外的配额（LRHD reader 线程与预留）由调用点自行计算。

```text
regionQuota(count, budget, reserve, perWorker, cpus, requested)
├─ workers = max(1, min(count, cpus, limit, usable / perWorker))
│  ├─ usable = max(0, budget − max(0, reserve))
│  ├─ limit = requested > 0: requested
│  └─ limit = requested ≤ 0: 离线取 cpus，Mod 在线取 cpus / 2
└─ window  = max(1, min(count, 2 × workers))
```

```text
调用点输入
├─ 完整归档 LRH 导出
│  ├─ count = 去重后的 Region 对象数
│  ├─ budget = 导出内存预算
│  ├─ reserve = 块池容量
│  │  └─ max(2 × 块, min(64 MiB, budget / 8))，块 = 64 KiB
│  ├─ perWorker = 合并重压缩上下文（源帧级别读 blob 头，输出级别 = 导出压缩级别）
│  └─ requested = 命令行线程数
├─ Mod 在线备份
│  ├─ count 不设上限
│  ├─ budget = 已配置限额: min(请求 MB, 剩余堆)
│  │  └─ 未配置限额: Xmx 的 20% 与当前剩余堆的 50% 取小
│  ├─ reserve = 0
│  ├─ perWorker = 单线程压缩上下文（配置的压缩级别）
│  └─ requested = 配置的线程数
├─ 归档回档与校验（LRH / LRHD）
│  ├─ count = 选中的 Region 数
│  ├─ budget = 导出内存预算
│  ├─ reserve = 有差分归档: reader 数 × 144 MiB
│  │  └─ 无差分归档: 0
│  ├─ perWorker = 解码上下文（源帧级别）
│  └─ requested = 线程数 − reader 数
├─ 导入差分归档到快照库
│  ├─ 合并分支: 与回档共用 reader 预留与 requested 扣减
│  │  └─ perWorker = 合并重压缩上下文（源帧级别，输出级别 = 恢复级别）
│  └─ 非合并分支
│     ├─ reserve = 0
│     └─ perWorker = 解码上下文（源帧级别）
├─ 导出快照到游戏存档目录
│  ├─ reserve = 0
│  └─ perWorker = 解码上下文（源帧级别）
└─ LRHD 差分归档生成
   ├─ count 不设上限
   ├─ reserve = 2 × 变化区块缓冲
   └─ perWorker = ZSTDMT 上下文（压缩级别）
```

```text
源帧级别的取法
├─ 一批一值：一次配额服务整批 worker，故取该批源帧级别的最大值
├─ 来源：LRH 头 offset 17 的 short；只读 19 字节前缀，不解码
│  ├─ 归档路径：从计划内 Region 的基准 LRH 条目读（建计划时）
│  ├─ 导出快照到游戏存档：从 blob 文件读（算配额时）
│  └─ 合成 Region（无基准帧，仅 LRHD 载荷）: 计 0，不占解码上下文
└─ 探测失败（如清单指向已删 blob）: 按 zstd 上界计，真实错误由随后的实际读取报告
```

```text
每 worker 内存口径
├─ 单线程压缩上下文
│  ├─ ZSTD 官方逐级推导值 × 1.3
│  │  └─ 取 zstd v1.5.6 参数表：窗口 + 链 + 哈希表 + 额外表 + 流式缓冲
│  └─ 前提：单线程、流式、未显式设置压缩参数；ZSTDMT 不适用
├─ 解码上下文
│  └─ 窗口 + 3 × min(128 KiB, 窗口)，窗口取源帧级别；无余量
├─ 合并重压缩上下文
│  └─ 单线程压缩上下文（目标级别）+ 解码上下文（源帧级别）
├─ ZSTDMT 上下文
│  └─ 级别档常数 + 一份帧窗口；官方估算 API 对多线程不可用，取值偏保守
└─ 级别档常数
   └─ 按级别分档的固定值；仅 ZSTDMT 沿用
```

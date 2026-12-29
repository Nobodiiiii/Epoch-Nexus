# Nexus 工程手册

日常先看[协作规则](../AGENTS.md)。玩家操作见[使用说明](../README.md#简体中文)。以下命令在仓库根目录的 PowerShell 7 执行。

| 活跃实例 | 运行环境 | 开发用途 |
|---|---|---|
| 1.20.1-Forge | Forge 47.4.0，Java 17 | 主要开发与共享层验证 |
| 1.21.1-NeoForge | NeoForge 21.1.234，Java 21 | 现代接口、组件、Sable |
| 1.12.2-Forge | Forge 14.23.5.2860，Java 8 | 旧加载器、Java 8 链接与移动空间材料端 |

[发行列表](../scripts/release-targets.json)决定默认构建和回归的三版矩阵。[手动列表](../scripts/manual-targets.json)还包含 Forge 1.7.10、1.16.5 和 1.18.2。手动版本需要显式指定才能构建或安装。发现前的背包候选只展示其他默认版本。要选择手动版本或 Cleanroom，先让客端停在主菜单，在主端打开 Nexus 面板启动发现。发现在线实例后按实际版本、加载器和实例选择，1.12.2 Forge 和 Cleanroom 分开显示。

| 手动环境 | 运行要求 | QuickPlay 参数 |
|---|---|---|
| 1.7.10 Forge 1614 | Java 21，使用已配置的 LWJGL3ify 和 Angelica OpenGL 环境 | `--only 1.7` |
| 1.16.5 Forge 36.2.42 | Java 8 | `--only 1.16` |
| 1.18.2 Forge 40.3.12 | Java 17 | `--only 1.18` |
| 1.12.2 Cleanroom | 复用 1.12.2 发行包，Java 版本以实例启动清单为准 | `--only cleanroom` |

表中的 QuickPlay 参数供玩家手动启动。直接运行 QuickPlay 会在当前桌面打开游戏。核对启动参数时加 `--dry-run`。获授权的实机测试统一使用[实机验收](../scripts/real-zone-test/README.md)的后台虚拟桌面和独立游戏目录。仅检查主菜单时使用 `python -B -X utf8 scripts/real-zone-test/run.py --startup 1.16 1.18`。只有操作者可以通过托盘和返回按钮切换桌面。

安装时，选择 1.12.2 会同时更新 `1.12.2-Forge` 和 `RLCraft`，无参数安装也包含这两个实例。选择 1.7.10 会同时更新 `1.7.10-Forge` 和 `GT New Horizons`。整合包仅参与安装。若只更新一个实例，使用 `-ProfileName` 指定完整实例名。所选实例缺失或被占用时，整组预检失败。

## 交付流程

1. 改共享代码时覆盖所有受影响版本。改一个适配层时可以指定单版。完成一个可交付变更后一起构建。
2. 查本次构建结果。未覆盖的高风险路径需要单独执行对应的现有审计。若失败，先修根因。实机验收始终由独立流程负责。
3. 关闭所选实例，安装同一批校验过的产物。跨端格式变化时一起更换所有互通端。安装检查版本、源码、验证输入、独立 DLL 和 JAR 的 SHA-256，先锁定整组选中的实例，再逐个替换。文件系统无法使多目录替换成为一个事务。写入途中报错时，核对全部目标后再启动游戏。

```powershell
# 共享层，默认 Quick
./scripts/build.ps1 -Offline
./scripts/install_releases.ps1

# 仅修改 Forge 1.20.1 适配层
./scripts/build.ps1 -Offline -Game 1.20.1
./scripts/install_releases.ps1 -Game 1.20.1

# 两个现代适配层
./scripts/build.ps1 -Offline -Game 1.20.1,1.21.1
./scripts/install_releases.ps1 -Game 1.20.1,1.21.1

# 手动构建并联装 1.7.10
./scripts/build.ps1 -Offline -Game 1.7.10
./scripts/install_releases.ps1 -Game 1.7.10

# 六个版本，安装时显式纳入 Cleanroom
$games = '1.7.10,1.12.2,1.16.5,1.18.2,1.20.1,1.21.1'
./scripts/build.ps1 -Offline -Game $games
./scripts/install_releases.ps1 -Game $games -IncludeCleanroom

# 只检查启动清单和运行时
python -B -X utf8 scripts/quickplay.py --host 1.16 --peer 1.18 --dry-run
python -B -X utf8 scripts/diagnose.py --game 1.7.10 --game 1.16.5 --game 1.18.2
```

Windows x64 需要 Python 3.11+、JDK 17、CMake、Ninja 与可用的 Win64 编译工具。Java 8/21 只在编译对应版本时需要。可设置 `NEXUS_JAVA8_HOME`、`NEXUS_JAVA17_HOME`、`NEXUS_JAVA21_HOME`、`NEXUS_LOCAL_MAVEN`、`GRADLE_USER_HOME`。离线构建需要已有的 Gradle 8.14.3 和相关依赖缓存。首次解析 Maven 依赖可去掉 `-Offline`。发行包在 `build/releases/`，原生桥说明见[可复现构建](../native/gpu_bridge/README.md)。

使用独立工作树时，脚本优先读取本地输入，缺失时尝试使用主目录已有的库、JDK 8、Gradle 缓存和实例。每棵工作树使用自己的编译输出。多个会话必须依次交付到同一批实例。

## 验证分层

| 模式 | 何时运行 | 执行范围 |
|---|---|---|
| Quick | 日常默认，可指定版本 | 原生桥 ABI、目标编译、原生挂接、发行包审计。1.12.2 核对 Forge 与 LWJGL 2 符号。1.21.1 若有本地描述文件，核对实装游戏类，有 Sable 时校验其 API |
| Full | 里程碑、需要三版或跨端验证时 | 全部活跃版本，含共享层、Java 8 链接、原生注册表读回、漏斗与物品组件、六个方向的发行包回环、GPU 与双端画面 |
| Stress | 专项性能与边界排查 | Full 的范围再加地形压力、实体窗口、渲染归属测量、双向调用窗口与重连、1920 像素宽双端帧节奏测试 |

```powershell
./scripts/build.ps1 -Offline -Mode Full
./scripts/build.ps1 -Offline -Mode Stress
```

- Quick 会复用完全匹配的验证记录。源码、关键审计、实装 NeoForge 或 Sable 样本、原生桥和产物哈希变化会使相应记录失效。`-Force` 重新执行验证，Gradle 仍使用增量编译。更换外部工具链或依赖内容后需主动执行一次。Full 和 Stress 会重新运行相应套件。
- 旧开关 `-WithTests` 和 `-WithGpuTests` 映射到 Full。原生桥或 GPU 能力缺失导致必要检查无法完成时，不发布该轮验证记录。可选 Sable 或实装样本不存在时单列跳过。Quick 无法说明跨端实际玩法或显卡输出正确。
- `build/validation.jsonl` 汇总构建验证结果与耗时，按构建调用统计，缓存命中单列。它不统计测试断言次数，也不推断一次失败对应几个真实缺陷。编译或审计失败时保留命令输出定位。压力测量写到 `build/release-pairs/`。
- Java 17 共享套件复用生产分层编译结果，按类加载器隔离。无渲染依赖检查独立启动。完整回环加载发行 JAR，游戏对象由夹具提供。它可验证链接、协议和回执，不能证明完整游戏中的模组行为。
- [实机验收](../scripts/real-zone-test/README.md)与构建完全分开。普通会话只允许登记有真实复现价值的场景。人工观察和程序证据同时满足才通过。

## 定位问题

启动开关、默认值和依赖见[功能配置](FEATURES.md)。

按 **X** 或输入 `/epoch_nexus gui` 打开「时区管理 → 设置」。点击「日志等级」循环选择最低显示等级。Nexus 日志和聊天摘要共用该设置。默认显示 `[Warning]` 和 `[Error]`，选择「信息」会增加 `[Info]`，选择「调试」还会增加 `[Debug]`，选择「错误」只显示 `[Error]`。聊天调试默认关闭，在同一面板中点击「聊天调试」即可切换。两项设置在切换玩家版本时保留，退出世界时重置。开启或调整等级后只汇总新增事件。

窗口竞争、过期预览、查询不到能力提供者、射线或运动查询暂时没有结果等只保留统计，调到「调试」也不会进入聊天。方块调用的 `BLOCK_NO_REPLY` 包括未获窗口的请求，不能据此认定回执丢失。已发出调用后丢失回执会单独计入 `BLOCK_REPLY_LOST`，例如 `[Nexus] [Error] 客端 · 方块调用发出后未取得回执  ×2`。未收到回执时，不能据此断定操作没有执行。

主端和客端分别计数，每端同一原因每四秒最多采集一次增量。前台客户端合并两端记录，优先展示最高等级，同级优先展示新出现的原因。消息至少间隔 2 秒，持续重复时每 15 秒最多显示一条摘要。`+N` 表示还有 N 项，打开聊天栏并悬停可查看整批原因、次数与最近样本。当前客户端状态镜像的 `diagnostics.zoneDebugLast` 保存最近一次显示的详情。交接时清除旧代次的待发样本，保留冷却。`runtime.logLevel` 记录当前等级，各端 `runtime` 计数不受等级影响。

```powershell
python -B -X utf8 scripts/diagnose.py
python -B -X utf8 scripts/diagnose.py --game 1.21.1 --json
python -B -X utf8 scripts/diagnose.py --sync --profile 1.21.1-NeoForge --profile RLCraft
```

从每个实例的 `nexus/control/status.json` 只读采集。常规状态沿用约两秒一次的磁盘镜像，阶段切换可以提前写出。新增的 `runtime` 字段只进入本地镜像。关服后旧文件可能保留。先对照更新时间、PID、版本、构建和安装摘要，`stale` 表示历史快照。`recent` 只表示时间与身份检查通过。进程计数从初始化开始，帧配对和窗口统计按对应运行对象的生命周期计算。诊断不包含历史回放。

| 分组 | 读法 |
|---|---|
| `build`、`protocols` | 生成包时的 Git 提交、源码摘要、实装 JAR 摘要、Java 及协议。源码未变时旧提交的验证包可复用。带 `-dirty` 的构建需要核对源码摘要 |
| `hooks` | `bound` 有标记或字节码绑定证据，`observed` 已从原生入口观察到执行，`unchecked` 尚未核查，`missing` 明确缺失。另看 `executed`，未触发不能当成失败或通过 |
| `render` | 新鲜配对数除以新鲜、复用和未命中之和。无样本时不报比例。检查显示年龄、片元/预混层路径、等待原因和拒绝点击 |
| `world` | 缺页、过期、超范围或未绑定、写入拒绝和具体放置拒绝原因。一次拒绝可能同时出现在总量与原因中 |
| `ports`、`entities` | 请求、所属端调用、拒绝、回复与当前未结算/不确定状态。写请求不等于实际转移量，原生返回 false 仍可以是一次正常执行 |
| `space` | 可选空间适配状态、最近空间 UUID、身份不符、移动空间内代理更新与形状变化。接触和运动结果需实机核对 |
| `timing`、`errors` | 跨端窗口等待、原生执行时间、地形各阶段和 Nexus 世界同步耗时，另列最近错误。等待和执行可能包含在同一段耗时内，不能简单相加 |

### 同步调用耗时

方块盒协议 61 在已认证的原生调用连接上协商传输。两端默认使用 `-Dnexus.capabilityTransport=auto`。可在启动 JVM 时指定 `tcp` 或 `shm` 做同一批发行包的对照。强制 `shm` 时无法绑定或映射将拒绝建立该连接。其他通道不受此选项影响。检查 `runtime.ports.capabilityTransport` 中的传输方式以及 `tx`、`rx` 增量。只有收发计数增长才说明实际传输了消息。

开启详细诊断时，`--sync` 列出 `runtime.timing.sync`。按调用类型和阶段分别统计次数、总毫秒、平均微秒、P95 所在桶的微秒上界和最大微秒。所有统计从进程启动开始累积，采样时仍有在途请求。空阶段不列出。对照两次快照的次数和总耗时之差可以计算区间均值，不能用两个百分位相减。没有定期状态镜像的离屏进程可选用 JVM 参数 `-Dnexus.logSyncTiming=true`，方法连接关闭时由读线程输出当时的进程统计。

| 环节 | 指标与范围 |
|---|---|
| 方向窗口 `WINDOW` | `admission`、`admissionDenied` 和 `release` 分别计准入、未获准入和释放确认。一次准入后可连续调用多次，独立观察的回执已含释放。取物、运动与射线不申请这个窗口 |
| 调用端 | `requestEncode` 为业务参数编码，`requestFrame` 为窗口包头和负载组装。`roundTrip` 计发出至取得回执，含对端执行和本端唤醒。原生空结果和正常拒绝回执也计入。`timeout` 和 `cancelled` 单列 |
| 传输线程 | `requestQueue`、`replyQueue` 为发包入队到写线程接手。`requestWrite`、`replyWrite` 为写入及刷新，不能据此推断单向传输延迟。每个进程只使用本地单调时钟 |
| 所属端 | `requestDecode` 为请求解码。`ownerQueue` 计请求提交到所属线程接手，窗口方法在接手后解码，空间和物品查询在接手前解码。`expiredQueue` 单列超时未执行的查询。`dispatch` 含授权及实际执行，`nativeCall` 计原生调用段。`ACTOR` 和 `CHILD` 的 `nativeSelf` 从原生调用中扣除直接子调用的往返，避免重复扣除更深层调用 |
| 回执 | `replyEncode`、`replyFrame`、`replyDecode` 记录编码、窗口封包和解码。`callerWake` 从回执已就绪计至原调用线程取走结果，包含该线程可能正在处理的嵌套请求 |
| 取物 `PICK_ITEM` | 发起端 `prepare` 含玩家采样，`materialize` 含物品还原或原型复制。所属端 `authorize` 含身份核验和玩家参数更新，`targetRead` 计方块读取，`nativeCall` 含命中参数构造，`capture` 计非空物品的原生序列化、校验和外观键处理 |

先看超时总量和排队长尾，再对照同一时间段两端的阶段数据。往返、派发、原生调用存在包含关系。两端的计数可能有不同方向、预览、过期或取消请求，不能将各段均值相加或直接相减来计算网络耗时。`QUERY_QUEUE.budgetPending` 记录服务满一轮仍有排队请求时的轮次耗时。保留原有服务预算和安全点，在下一次允许服务时处理剩余请求。

## 设计与历史

- 现行说明包括[同视图合成](RENDERING_PLAN.md)、[世界访问与保存](WORLD_ACCESS.md)、[物品视图](ITEM_VIEWS.md)和[迁移映射](MAPPING.md)。
- 版本调研、六版基准以及尚未采纳的方案在[历史索引](archive/README.md)。旧实验的源码可用 `git show milestone-convergence-start:仓库相对路径` 查阅。
- 三个活跃版本应同时更新。当前中继协议为 24，方块盒协议为 61，区域协议为 9，会话管线为 20，渲染管线为 19，帧格式为 5，原生桥 ABI 为 2。1.12.2 也启用同步方块调用，配对时须核对双方发行包来源。

# 世界访问的历史测量

> 此处保留六版本阶段的测量口径和命令，适用于对应历史提交。当前范围见[工程手册](../README.md)。

## 分阶段验证

`c05d18b` 的六版离屏构建通过当时的 114 个 Java 测试入口、30 个原生地形读回方向（每方向 4,101 格）、64 个双 JVM 配对方向，以及发行包与加载器审计。后续补充地形对照和分资源结算用例后，`4bd7a0a` 的 115 个 Java 测试入口和 64 个配对方向再次全部通过。NeoForge 21.1.234 开发类和 21.1.268 实例类分别通过 119 个转换与 138 个调用绑定检查。GTNH 检查仍提示部分 OpenGL 调用不适合非 GL 后端。1.7.10 的运行环境要求见[旧版说明](../archive/LEGACY.md)。

| 阶段 | 离屏证据 | 范围 |
| --- | --- | --- |
| 0 | [NativeTerrainFixture](../../src/audit/terrain/java/com/nobodiiiii/nexus/NativeTerrainFixture.java) 在六版比较无钩子、未连接、同版一区和相邻区域、工作区、单格组合 | 原生读取入口加合成机器序列。检查调用顺序、资源数量和无额外加载。尚无同种子整合包的完整游戏对照 |
| 1 | [TerrainAtlasTest](../../src/test/java/com/nobodiiiii/nexus/terrain/TerrainAtlasTest.java) 和 [TerrainViewTest](../../src/test/java/com/nobodiiiii/nexus/terrain/TerrainViewTest.java) 核对混合段、首读、堵塞、过期、缺序、卸载和重连 | 30 个有向版本组合覆盖旧版 metadata、版本高度和映射 |
| 2 | [SectionRebindTest](../../src/test/java/com/nobodiiiii/nexus/SectionRebindTest.java) 和 [NeoTerrainConsumerAudit](../../neoforge1211/src/audit/java/com/nobodiiiii/nexus/NeoTerrainConsumerAudit.java) | 区段迟分配、同刻替换、旧卸载、原始读取、地面移除和补回 |
| 3 | [DirectionWindowTest](../../src/test/java/com/nobodiiiii/nexus/runtime/DirectionWindowTest.java) 覆盖 120 次对向竞争、反向重入、长回调、暂停和异常 | 连续 15 轮每轮双方各获准 60 次。只适用于双端，不能排除模组内部私有锁造成的等待 |
| 4 | [OperationBookTest](../../src/test/java/com/nobodiiiii/nexus/box/OperationBookTest.java)、[LiveMountTest](../../src/test/java/com/nobodiiiii/nexus/box/LiveMountTest.java) 和 [LiveJournalTest](../../src/test/java/com/nobodiiiii/nexus/runtime/LiveJournalTest.java) | 每轮 500 次取消与执行竞争，共 15 轮。另测丢回执、换机、重连、越权放置、失败重试、双端关闭和重开 |
| 5 | [发行包配对](../../scripts/test_release_pairs.py) 使用 9 种 Java、加载器和 Gson 组合，跳过同版本互连，覆盖 64 个方向 | 两个独立进程加载发行 JAR，每组在保留挂载和回执的情况下重连能力通道，再核对库存、放置、保存和重开。能力处理器、游戏刻与保存回调由测试提供 |

配对程序在 `56ca1bd` 增加了流体和能量的实际写入检查。测试端的两个储罐分别存水和熔岩。水从 75 扣去 28，接收 17 后抛出异常，公开余额为 64。调用方只能确认已收的 17，另一罐的 100 保持不变。能量从 116 发出 9、接收 7，最终为 114。含 1.7.10 的组合在原生方法之前拒绝能量请求，余额须为 116。每次重连和保存均核对余额、实际修改次数和在途回执。新增用例在 1.12.2 与 1.21.1 的单独长测中连续通过了 32 次重连，8 个场景的 2,048 组调用全部获准。

[TerrainConvergenceTest](../../src/test/java/com/nobodiiiii/nexus/terrain/TerrainConvergenceTest.java) 使用两套独立数组模拟原生区段。每轮交错推进两端，修改方块、请求详情、卸载重载并错开归属修订的到达时间。放开拥塞后排空消息，逐格对照本地读取、区段遍历和当前所有者的数组。常规检查 8 轮。长测 64 轮覆盖 42,799 次写入、174 次重载和 4,194,304 组对照。发送受阻的次数随分批时机变化。

**Sable 2.0.6** 的可选检查在受控区段上调用已安装的 `LevelAccelerator`，分别确认首次读取、移除地面、补回和原始区段未被改变。字节码检查显示 Rapier 对初次添加区段和更新既有碰撞体使用不同的入口。尚未验证已经创建的 Rapier 碰撞体会随投影视图更新。生产代码没有为此引入专用适配。

## 离屏性能样本

[TerrainPressureTest](../../src/test/java/com/nobodiiiii/nexus/terrain/TerrainPressureTest.java) 在同一 Java 17 进程中运行两个端点，用队列传递编码消息。1,024 列、高 384 格、每段 16 种合成状态，共 24,576 段。表中耗时为每步毫秒。整段采样的对照构建为 `6cf4869`，当时内容变化需重采整段。差量结果取 `c05d18b` 连续三轮区间。采样次数和传输量包含当轮全部更新。

| 场景 | 整段采样 P95 | 差量实现 P95 | 差量实现 P99 | 读取格数变化 | 传输字节变化 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 每步 1 格，共 512 步 | 0.5037 | 0.0208–0.0243 | 0.0380–0.0631 | 2,097,152 → 512 | 1,222,656 → 39,040 |
| 每步 128 段各 1 格，共 256 步 | 1.9626 | 0.4455–0.4975 | 1.0420–1.1543 | 39,530,496 → 32,768 | 20,820,663 → 1,588,224 |

三轮密集更新的每一步都读回全部 128 个新值。冷发布完成需要 460–467 步，共约 58 MB，每步 P95 为 2.25–2.32 ms，P99 为 5.76–6.29 ms。每组 4,096 次本地读取 P95 为 0.037–0.063 ms，热页读取为 0.041–0.047 ms。两个端点缓存估算峰值合计约 160 MiB。JVM 堆内存池各自高水位之和为 217–227 MiB，各池峰值可能出现在不同时刻，无法据此推断进程常驻内存。

[WorldAccessPairAudit](../../src/audit/legacy-loaders/WorldAccessPairAudit.java) 按六个版本的 15 种组合逐对启动两个 JVM，每对双向调用。1.7.10、1.12.2 和 1.16.5 的发行包由 Java 8 加载，1.18.2 和 1.20.1 用 Java 17，1.21.1 用 Java 21。使用 `efccfd9` 的测试程序和 `c05d18b` 的发行包，服务器线程和处理器由测试模拟。实际启动 1.7.10 整合包仍要遵守其前置要求。

每方向每场景预热 12 组，记录 256 组。每组在同一窗口发起一次描述查询和四次模拟。对端按 50 ms 周期模拟忙碌。表中分位数区间取 30 个方向各自的最小值和最大值，单位为毫秒。每行共 7,680 组，分位数只统计获准组，最长未获服务时间计入连续拒绝。

| 对端条件 | 整组 P95 | 整组 P99 | 准入 P95 | 准入 P99 | 最长未获服务 | 拒绝组数 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 空闲可唤醒 | 1.00–11.98 | 1.20–19.42 | 0.20–3.71 | 0.22–15.23 | 19.93 | 0 |
| 连续忙 10 ms | 8.54–24.26 | 10.42–36.29 | 8.06–11.31 | 10.02–20.02 | 28.13 | 0 |
| 忙 10 ms，每 1 ms 可响应 | 1.67–17.14 | 2.40–31.83 | 1.17–8.80 | 2.00–22.33 | 48.07 | 3 |
| 连续忙 30 ms | 29.45–46.14 | 31.22–53.03 | 28.98–36.67 | 30.60–46.14 | 98.56 | 75 |

按 30 个方向各自的整组 P95 取中位数，空闲为 1.40 ms，连续忙 10 ms 为 9.28 ms，分段忙 10 ms 为 2.01 ms，连续忙 30 ms 为 30.51 ms。空闲场景的 11.98 ms 上界出现在 1.16.5 调用 1.12.2。各轮运行时的系统背景负载未固定。

本轮共 30,642 组获准，78 组在发起模拟前被拒绝。五次方法往返合计 P95 为 0.53–11.86 ms，窗口释放握手 P95 为 0.093–0.885 ms。对端分派平均每次 8.6–45.0 微秒，含预热。长时间没有可用安全点会把等待传给对端。窗口超过 40 ms 时保留当前回调的调用资格，退出后限制下一次准入。

各版本作为调用端时，下表取五个对端中最大的整组 P95。最后一列为该版本进程各堆内存池峰值之和的最大值，含 JVM 启动和前置操作。

| 调用版本 | 空闲 ms | 忙 10 ms | 分段忙 10 ms | 忙 30 ms | 堆池峰值之和 MiB |
| --- | ---: | ---: | ---: | ---: | ---: |
| 1.7.10 | 1.86 | 10.15 | 2.00 | 31.12 | 115.2 |
| 1.12.2 | 1.62 | 9.69 | 2.69 | 46.14 | 120.2 |
| 1.16.5 | 11.98 | 15.37 | 2.47 | 31.46 | 117.7 |
| 1.18.2 | 1.61 | 9.81 | 2.43 | 30.94 | 33.7 |
| 1.20.1 | 2.36 | 9.77 | 3.25 | 31.06 | 33.8 |
| 1.21.1 | 6.57 | 24.26 | 17.14 | 36.23 | 31.2 |

每对版本在保留同一挂载、处理器和回执账本时，单独断开并重建能力通道 32 次。共 480 次重连，双方分别校验旧授权失效、新授权可用、库存未改变，再完成放置、正常保存和重开。重连后两端首次请求描述均成功。客端重新认证 P95 为 1.66–2.15 ms，重连后首组调用 P95 为 0.58–1.94 ms，最长 2.75 ms。

单独复测峰值所在的三对版本，共 24 个场景，6,144 组均获准。复测时发行包已有渲染改动，六版的地形页、能力、挂载和窗口相关类与原测字节一致。以下时间单位为毫秒。复测未计入上表，背景负载差异使这些结果不能单独证明性能改善。

| 调用方向 | 对端条件 | 原测 P95 / 复测 P95 | 原测拒绝 / 复测拒绝 | 原测最长未获服务 / 复测 |
| --- | --- | ---: | ---: | ---: |
| 1.16.5 → 1.12.2 | 空闲 | 11.98 / 1.19 | 0 / 0 | 18.74 / 0.74 |
| 1.12.2 → 1.20.1 | 连续忙 30 ms | 46.14 / 30.42 | 46 / 0 | 83.79 / 32.12 |
| 1.21.1 → 1.20.1 | 连续忙 30 ms | 36.23 / 30.26 | 23 / 0 | 98.56 / 31.49 |

另一次单独复测中，1.7.10 调用 1.20.1，对端分段忙 10 ms，最慢一组用时 363.44 ms。该场景 P95 为 3.68 ms、P99 为 6.95 ms，256 组中有 3 组未获准。这次复测独立于上表，现有数据不足以确定这次延迟的原因。

**按摘要核验后的完整复测**使用 `576a63e` 的测试程序，沿用上述 120 个场景。两张测量表中的全部发行包摘要均与当时的六版发行文件一致。共 30,715 组获准，5 组在执行前拒绝，480 次能力通道重连后两端均在首次请求时获得描述。最长未获服务为 69.26 ms，出现在 1.12.2 调用连续忙 30 ms 的 1.16.5 时。

| 对端条件 | 30 个方向的 P95 中位数 | 各方向最高 P95 | 各方向最高 P99 | 最长未获服务 | 拒绝组数 |
| --- | ---: | ---: | ---: | ---: | ---: |
| 空闲可唤醒 | 1.20 ms | 1.88 ms | 2.18 ms | 2.42 ms | 0 |
| 连续忙 10 ms | 9.19 ms | 10.52 ms | 16.62 ms | 16.80 ms | 0 |
| 忙 10 ms，每 1 ms 可响应 | 1.97 ms | 2.42 ms | 3.80 ms | 16.24 ms | 0 |
| 连续忙 30 ms | 30.26 ms | 31.18 ms | 32.48 ms | 69.26 ms | 5 |

测量不包含真实区块生成、模组初始化、复杂机器逻辑或客户端渲染。不同进程的分位数不能合并解释为一次游戏刻的总耗时。

## 复现

在 Windows x64 上按[构建说明](../../README.md)准备依赖与 Gradle 缓存，设置 `NEXUS_JAVA8_HOME`、`NEXUS_JAVA17_HOME`、`NEXUS_JAVA21_HOME`、`NEXUS_JAVA25_HOME`。从仓库根目录运行 PowerShell。

```powershell
./scripts/build.ps1 -Offline -WithTests -LoaderLibraries (Resolve-Path -LiteralPath 'build/legacy-runtime/files').Path
$classes = 'build/java-tests-beta'
$cp = "$classes/tests;$classes/render;$classes/session;$classes/shared;$classes/protocol;$classes/gson.jar;src/shared/resources"
& "$env:NEXUS_JAVA17_HOME/bin/java.exe" -Xmx256m -ea -cp $cp com.nobodiiiii.nexus.terrain.TerrainConvergenceTest --stress
& "$env:NEXUS_JAVA17_HOME/bin/java.exe" -Xms192m -Xmx768m -ea -cp $cp com.nobodiiiii.nexus.terrain.TerrainPressureTest --stress
python -B -X utf8 scripts/test_release_pairs.py --java8 $env:NEXUS_JAVA8_HOME --java17 $env:NEXUS_JAVA17_HOME --java21 $env:NEXUS_JAVA21_HOME --java25 $env:NEXUS_JAVA25_HOME --stress-all
```

最后一条命令生成 `build/release-pairs/windows-all.csv` 和 `windows-all-reconnect.csv`。改用 `--stress` 可只测 1.12.2 与 1.21.1。常规构建不会自动执行长时压力测量。

从 `576a63e` 起，可传入 `--work build/world-access-v4/verified-matrix` 指定单独的测试类、临时运行目录和报告目录。脚本在编译测试类前、每对运行前后及汇总前核对发行包 SHA-256。检测到包被替换或不可读时终止本轮，不更新测量表。两张表分别在调用端和所属端、主端和客端记录所用 JAR 的完整摘要。

- `busy` 表示 50 ms 模拟周期内对端连续忙碌的毫秒数。负值 `-10` 表示忙碌 10 ms，其中每隔 1 ms 可以处理请求。
- `p50`、`p95`、`p99` 和 `max` 是获准调用组的耗时。`admission`、`roundTrip`、`held`、`release` 分别统计准入、五次方法往返、从申请到释放前的时间、释放握手。各字段有重叠，不能相加。`unservedMax` 包括拒绝后的连续等待，计到成功返回描述或本场景最后一次拒绝。
- `dispatchMeanUsWithWarmup` 是包含预热的对端分派平均微秒数，涵盖编解码和测试处理器。`heapPoolPeaksBytes` 为调用进程自启动起各堆内存池峰值之和。其余延迟单位为毫秒。
- 重连表的 `auth` 从客端发起能力通道连接计到认证返回。`hostFirst` 和 `guestFirst` 分别统计两端从请求首次服务到描述查询、旧凭据拒绝、新凭据模拟及窗口释放完成的时间，排除测试进程之间的同步信号。长测只在未获描述时允许另发独立只读查询，总计最多四次，额外拒绝次数单列为 `hostRefusals` 和 `guestRefusals`。重复签发旧编号、旧编号仍可调用或库存变化都会使测试失败。常规配对只尝试一次。

可选的 NeoForge 检查需要 JDK 21，下面使用本地 21.1.268 的游戏类。消费者检查另需已安装的 Sable 2.0.6。常规构建和以下检查均不启动 Minecraft。

```powershell
$env:JAVA_HOME = $env:NEXUS_JAVA21_HOME
$neo = (Resolve-Path -LiteralPath '.minecraft/libraries/net/neoforged/neoforge/21.1.268').Path
$srg = (Resolve-Path -LiteralPath '.minecraft/libraries/net/minecraft/client/1.21.1-20240808.144430/client-1.21.1-20240808.144430-srg.jar').Path
$runtime = "$neo/neoforge-21.1.268-client.jar;$neo/neoforge-21.1.268-universal.jar;$srg"
./gradlew.bat -p neoforge1211 --offline --no-daemon --console=plain --max-workers=2 neoHooksAudit "-PnexusNeoRuntime=$runtime" "-PnexusGpuBridgeDir=$PWD/build/native/gpu-bridge/package"
$sable = (Resolve-Path -LiteralPath '.minecraft/versions/1.21.1-NeoForge/mods/sable-neoforge-1.21.1-2.0.6.jar').Path
./gradlew.bat -p neoforge1211 --offline --no-daemon --console=plain --max-workers=2 sableApiAudit "-PnexusSable=$sable" "-PnexusGpuBridgeDir=$PWD/build/native/gpu-bridge/package"
```

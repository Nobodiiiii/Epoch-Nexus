# Epoch Nexus 旧版安装与整合包适配

> 本文为历史记录。文中版本矩阵、实验入口和实施先后保留原貌。当前范围与命令见[工程手册](../README.md)。

[版本表](../../INTRO.md#版本支持) · [使用说明](../../README.md#简体中文) · [架构与后续版本](VERSION_SUPPORT.md) · [原生库披露](../../SECURITY.md#简体中文)

在 Windows x64 的同一账户下，为两个**不同的 Minecraft 版本**各准备一个实例。两端使用同一批生成的 Epoch Nexus。打开其中一个实例的单人主世界，让另一个停在主菜单。先在存档副本中用 **X** 选择一个区块，或用区域调谐器选一小块地形。旧版的区域调谐器用指南针和末影珍珠合成，区块调谐器用指南针和下界石英合成。

## 如何选择运行环境

| 实例 | 运行基线 | 前置与兼容重点 |
| --- | --- | --- |
| `1.7.10-Forge` | Forge 10.13.4.1614，Java 21，LWJGL 3，Angelica OpenGL | 必装 UniMixins、GTNHLib、Angelica、LWJGL3ify |
| `1.12.2-Forge` | Forge 14.23.5.2860，Java 8，LWJGL 2 | 优先原生渲染。已有整合包可分别检查 FoamFix 和 OptiFine |
| `1.12.2-Cleanroom` | Cleanroom，Java 21 或 25，LWJGL 3 | 优先分别检查 Nothirium、Celeritas。按整合包需要选择 Fugue、VintageFix |
| `1.16.5-Forge` | Forge 36.2.42，Java 8，LWJGL 3.2.2 | 使用原生 Forge 渲染和通用物品、流体、能量能力 |

### 1.16.5

把 `epoch_nexus-1.16.5-0.1.0-beta.1.jar` 放入实例的 `mods` 目录。无需安装 1.7.10 的图形前置。主客两个方向均使用原生区域。整列交给 1.16.5 时按该版的 Y 0 至 255 建造。区域调谐器使用末影珍珠。已做离屏检查，尚未验证实机操作或第三方渲染器。

### 1.7.10

本仓库的准备脚本固定了 [UniMixins 0.3.1](https://github.com/LegacyModdingMC/UniMixins/releases/tag/0.3.1)、[GTNHLib 0.12.16](https://github.com/GTNewHorizons/GTNHLib/releases/tag/0.12.16)、[Angelica 2.2.54](https://github.com/GTNewHorizons/Angelica/releases/tag/2.2.54) 和 [LWJGL3ify 3.1.0](https://github.com/GTNewHorizons/lwjgl3ify/releases/tag/3.1.0)。这些是可复现的基线，四项依赖由 FML 检查。推荐另外安装 Hodgepodge 和 ArchaicFix。

优先使用整合包提供的现代 Java 启动配置。自建实例时需要加载 RetroFuturaBootstrap、对应的 forgePatches 及 JVM 参数，具体见 [LWJGL3ify 安装说明](https://github.com/GTNewHorizons/lwjgl3ify)。本项目采用 OpenGL 后端，不提供 1.7.10 的原版 LWJGL 2 路径或 Vulkan 路径。发行文件使用 Java 8 字节码，游戏运行环境仍需满足上述前置。

HMCL 使用原版 Forge 启动配置时，可由 LWJGL3ify 3.1.0 从 Java 8 转到 Java 21。在实例的 `config/lwjgl3ify-relauncher.json` 中选定 Java 21 后，`hideSettingsOnLaunch` 可跳过设置窗口，`forwardLogs` 设为 `true` 可让启动器继续接收实际游戏进程的日志和退出状态。直接使用仓库的快速启动脚本时，入口使用上游 `launchargs` 补丁指定的 `MainStartOnFirstThread`。

FTB Infinity Evolved、Project Ozone 2 等传统包建议先复制实例。检查包内的 FastCraft、OptiFine 和其他替换渲染器的组件。[Angelica 的兼容说明](https://github.com/GTNewHorizons/Angelica)列出了禁用的组件及可选前置。先在副本中完成整合包自身的现代 Java 与 OpenGL 改装，再接入 Epoch Nexus。脚本不会改写原 Forge 启动配置或移除包内的优化模组。

### 1.12.2

Forge 和 Cleanroom 各自保留启动参数、模组、配置和存档，使用同一份 `epoch_nexus-1.12.2-*.jar`。传统 Forge 优先用 [2860](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.12.2.html)，已存在的 2864 实例可以保留。Cleanroom 版本与 Java 要对应，[0.4.4-alpha](https://github.com/CleanroomMC/Cleanroom/releases/tag/0.4.4-alpha) 使用 Java 21，[0.5.0-alpha](https://github.com/CleanroomMC/Cleanroom/releases/tag/0.5.0-alpha) 起迁到 Java 25。脚本默认选择 [0.7.20-alpha](https://github.com/CleanroomMC/Cleanroom/releases/tag/0.7.20-alpha)。

若两个 1.12.2 实例都停在主菜单，其他版本可在背包或调谐器中选择 **1.12.2 Forge** 或 **1.12.2 Cleanroom**。同一加载器有多个实例时会显示序号。选定后，存档绑定到那个具体实例。单个存档每次仍只连接一个客端，两个 1.12.2 实例之间不能互相建立跨版本连接。

| 适配检查 | 本次使用的独立样本 | 检查范围 |
| --- | --- | --- |
| Forge 原生 | Forge 2860 | 原生注册表、存档头、FML 和渲染挂接 |
| Forge 优化 | FoamFix 0.10.15、[OptiFine HD U G5](https://optifine.net/adloadx?f=OptiFine_1.12.2_HD_U_G5.jar) | FoamFix 静态检查。OptiFine 在内存应用实际补丁，核对相机和半透明调用 |
| Cleanroom 渲染方案一 | Nothirium 0.4.9-beta、RenderLib 1.4.5、[Naughthirium](https://www.curseforge.com/minecraft/mc-mods/naughthirium/files/9146950) 3.0.0 文件 | 对照 Mixin 的地形渲染注入与 Forge 调用位置 |
| Cleanroom 渲染方案二 | [Celeritas 2.6.0-dev](https://github.com/kappa-maintainer/Celeritas-auto-build/releases/tag/commit-550ab505867ecf8ee2f8bb53e7157dd56eea3c68-20261206T042554) | 对照地形绘制覆写与上层调用位置 |
| Cleanroom 其他组件 | Fugue 0.25.5、VintageFix 0.7.2 | 静态核对是否直接替换相机或半透明调用 |

Nothirium 和 Celeritas 分开使用。Cleanroom 自带的组件、应移除的旧优化模组及渲染器组合以[官方整合包迁移说明](https://github.com/CleanroomMC/Website/blob/main/docs/wiki/end-user-guide/preparing-your-modpack.md)为准。上述样本用于兼容检查，均未捆入发行包。测试没有启动游戏，尚未覆盖整合包的完整加载顺序、光影包、实际窗口焦点和连续游玩。

## 划区与返回

- **范围**　整列按所选版本的高度建造，任何高度都归该版本。1.7.10、1.12.2 和 1.16.5 可在 Y 0 至 255 建造，1.18.2、1.20.1 和 1.21.1 可在 Y −64 至 319 建造。高度变化不会触发整列交接。有限选区按共同高度裁剪。完全没有交集的选区会被拒绝，地形保持原样。作为客端的旧版实例与主存档需在同一磁盘。
- **方块**　整列和有限选区共用迁移流程。选区内超出目标高度的地形、方块实体、库存和计划刻会直接清空，迁回也不会恢复。共同高度内不能转换的方块继续在原版本运行，表现为没有玩家交接的独立单格。4096 格只限制单次放置，手动区域与单格仍合计最多覆盖 64 列。参见[整合包映射与预览](../MAPPING.md)。
- **背包**　按背包里的版本按钮切换。旧版也可以用 `/epoch_nexus inventory`。缺少的物品以封存物品携带，数量跟随拆分与合并，回到所属版本时恢复。1.7.10 没有副手槽，副手物品在返回时恢复。用 `/epoch_nexus stored` 查看封存列表。漏斗等自动化接口与背包共用[物品视图](../ITEM_VIEWS.md)。旧封存栈与新栈的标签不同，必要时先在所属版本还原再合并。
- **交互与物流**　菜单由所属实例打开、处理输入并绘制。不同区域共用同版本的原生世界。1.7.10 支持通用库存和 Forge 流体，1.12.2 和 1.16.5 另支持 Forge Energy。机器在原生更新期间可按坐标查询已加载的对端方块暴露的通用资源接口，范围覆盖区域内部。接口按面区分。1.7.10 的可变库存槽只返回本端实际保管的物品。无返回值的写入需要本地保管空间，目标只接收部分时，余量留在原面。
- **生物**　1.7.10 和 1.12.2 按原生元数据匹配可还原的状态，1.16.5 独立读取流体。跨界活动沿用原版本的高度和加载规则。机器要使用另一端的材料时，先划定[材料工作范围](../MAPPING.md#交给机器使用的材料和落点)。私有方块实体和网络仍留在所属端。
- **升级**　两端同步更新至中继协议 20、区域协议 16。当前原生清单使用格式 5，迁移页使用格式 4，原生映射使用 schema 2。旧版暂存、未结清的转运和背包借用不会自动导入。请先用原构建完成交接、取回余量并正常退出。降级到不能识别虚拟余额或 `NexusMobOrigin` 的构建可能丢失资源或生物。

## 仓库内的实例与构建

以下命令在仓库根目录运行。需要现成的 `.minecraft/versions/1.7.10-Forge` 和 `1.12.2-Forge`，含原版客户端 JAR、展开后的启动元数据与本机资源。准备脚本使用[已固定的下载清单](../../scripts/legacy-downloads.json)和上游发行包中的库摘要。可以加 `--offline` 只读取本机缓存。

```powershell
python -B scripts/legacy_runtime.py --publish
```

这会添加 `1.7.10-Forge/nexus/lwjgl3ify.json` 供仓库启动脚本使用，并创建独立的 `1.12.2-Cleanroom` 实例。若要用 Java 21 版 Cleanroom，首次准备时加 `--cleanroom 0.4.4`。脚本拒绝覆盖内容不同的现有启动文件。外部启动器不会自动读取仓库的 1.7.10 旁路配置，需使用其原生的 GTNH 启动方式。

[发行包配对测试](../../scripts/test_release_pairs.py) 在两个独立 JVM 中加载发行包与对应的 Gson，按九种运行环境覆盖 64 个异版方向。每组验证实例身份、预检、主动地形页、按面调用与模拟、资源回执、背包归还和同批次保存。`--stress` 单独测量 1.12.2 Java 8 与 1.21.1 Java 21 的等待时间。`--stress-all` 依次测量六版 30 个方向以及能力通道重连，详见[复现步骤](WORLD_ACCESS_RESULTS.md#复现)。

[原生地形测试](../../src/audit/terrain/java/com/nobodiiiii/nexus/box/TerrainSample.java)用每版实际的方块注册表和 NBT 库写入 4,101 格样本，由其他五版读回。30 个方向都检查方块类型、旧版 metadata、跨页顺序和占位信息。

构建使用完整 JDK 8、17 和 21。设置 `NEXUS_JAVA8_HOME`、`NEXUS_JAVA17_HOME`、`NEXUS_JAVA21_HOME` 和 `NEXUS_JAVA25_HOME` 后，以下命令还会检查多版加载器接口及跨 JVM 画面传输。离线构建需要先备好依赖缓存。

```powershell
./scripts/build.ps1 -Offline -WithTests -WithGpuTests -LoaderLibraries ./build/legacy-runtime/files
./scripts/install_releases.ps1 -WithLegacyRequirements
```

要复现优化模组检查，额外传入 `-RendererPatch <OptiFine-G5.jar>` 和 `-RendererMods <样本目录>`。样本目录包含上表除 OptiFine 外的七个优化模组与前置文件，每个只放一个版本。审核工具只读取这些文件。GTNH 检查单独在构建 JVM 中调用上游转换器。安装前退出所有目标实例。安装器检查实例锁和文件占用，核对 SHA-256 后直接替换目标 JAR，不保留旧包。只有传入 `-WithLegacyRequirements` 时才补齐 1.7.10 缺失的必需前置。可选优化模组由整合包管理。

以下命令仅检查启动配置。去掉 `--dry-run` 后可由玩家手动启动对应实例。也可以用 `--peer 1.7`、`--peer 1.12`、`--peer 1.16`、`--peer cleanroom` 或 `--peer 1.21` 配合 1.20.1 主端的快速进入功能。

```powershell
./scripts/quickplay.ps1 --only 1.7 --dry-run
./scripts/quickplay.ps1 --only 1.12 --dry-run
./scripts/quickplay.ps1 --only 1.16 --dry-run
./scripts/quickplay.ps1 --only cleanroom --dry-run
```

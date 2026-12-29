# Epoch Nexus 计划支持版本调研与实施方案

> 本文为历史记录。文中版本矩阵、实验入口和实施先后保留原貌。当前范围与命令见[工程手册](../README.md)。

调研日期 2026-12-14 · 适配更新 2026-12-15 · [返回版本表](../../INTRO.md#版本支持) · [当前发行与使用说明](../../README.md#简体中文)

**1.21.1 NeoForge 已加入独立发行构建，可作主端或客端。** 六个游戏版本共有十五组配对，离屏会话测试用游戏侧夹具验证三十个主客方向。1.12.2 的两种加载器共用一份发行包，旧版的前置与安装方法见[旧版安装指南](LEGACY.md)。

| Minecraft | 加载器 | 游戏 Java / LWJGL | 主世界 Y 范围 | 存档 DataVersion | 进度 |
| --- | --- | --- | --- | --- | --- |
| 1.7.10 | [Forge 1614](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.7.10.html) + GTNH OpenGL | 21 / 3.4.3 | [0, 256) | 无此字段 | 已构建，离屏验证 |
| 1.12.2 | [Forge 2860](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.12.2.html) | 8 / 2.9.x | [0, 256) | 1343 | 已构建，原生渲染优先 |
| 1.12.2 | [Cleanroom](https://github.com/CleanroomMC/Cleanroom) | 21 / 3.3.6 或 25 / 3.4.x | [0, 256) | 1343 | 同一份 JAR，离屏验证 |
| 1.16.5 | [Forge 36.2.42](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.16.5.html) | 8 / 3.2.x | [0, 256) | 2586 | 已构建，离屏验证 |
| 1.18.2 | Forge 40.3.12+ | 17 / 3.2.2 | [-64, 320) | 2975 | 已支持 |
| 1.20.1 | Forge 47.4.0+ | 17 / 3.3.1 | [-64, 320) | 3465 | 已支持 |
| 1.21.1 | [NeoForge 21.1.234+（21.1.x）](../../neoforge1211/build.gradle) | 21 / 3.3.3 | [-64, 320) | 3955 | 已构建，离屏验证 |
| 26.1 | [NeoForge 26.1.0.19-beta](https://github.com/NeoForgeMDKs/MDK-26.1-ModDevGradle/blob/main/gradle.properties) | 25 / 3.4.1 | [-64, 320) | 4786 | 计划，新存档布局、渲染和事务 |

高度上限不含在内。每次连接仍为一主一客，1.12.2 的两种加载器共用游戏版本身份，不能互相作为不同版本配对。

## 选型依据

- **旧版按整合包选择。** 1.7.10 固定 [LWJGL3ify](https://github.com/GTNewHorizons/lwjgl3ify) 与 [Angelica](https://github.com/GTNewHorizons/Angelica) 的 OpenGL 环境。1.12.2 保留传统 Forge，另设独立 Cleanroom 实例。Forge 2860 是构建和二进制挂接基线，本机已有的 2864 实例保留原配置。
- **新版先做 NeoForge。** 1.21.1 提供按面查询的物品、流体、能量接口，适合复用现有边界账本。26.1 可共用开发插件和注册结构，但要单独实现事务与渲染。两版均有 Forge 构建（[52.x](https://files.minecraftforge.net/net/minecraftforge/forge/index_1.21.1.html)、[62.x](https://files.minecraftforge.net/net/minecraftforge/forge/index_26.1.html)）。[Fabric 也支持 26.1](https://fabricmc.net/2026/03/14/261.html)。首轮只选一种加载器，减少原生事件、资源接口和渲染钩子的重复验证。以后新增加载器时，同一游戏版本也须区分构建与实例身份。
- **26.1 按原版精确匹配。** 按 [NeoForge 版本规则](https://neoforged.net/news/26.1release/)，第三段是 Minecraft 热修订号。26.1 对应 `26.1.0.*`，本次核对的 [Maven 发布清单](https://maven.neoforged.net/releases/net/neoforged/neoforge/maven-metadata.xml) 中该分支只有测试构建。若目标改成 26.1 系列的稳定发布，可另立 [26.1.2 / NeoForge 26.1.2.130](https://github.com/NeoForgeMDKs/MDK-26.1.2-ModDevGradle/blob/main/gradle.properties) 目标。其 [DataVersion 为 4790](https://raw.githubusercontent.com/misode/mcmeta/summary/versions/data.json)，需要独立构建、存档验证和配对记录，不能替 26.1 验收。

### 模组生态参考

按 [Modrinth 搜索接口](https://docs.modrinth.com/api/operations/searchprojects/)查询当天的项目命中数。请求 `/v2/search` 时设 `limit=1`，读取 `total_hits`，筛选条件为 `[["project_type:mod"],["versions:<游戏版本>"],["categories:<加载器>"]]`，加载器用小写。破折号表示未采样。

| Minecraft | Forge | NeoForge | Fabric |
| --- | ---: | ---: | ---: |
| 1.7.10 | 930 | — | — |
| 1.12.2 | 2,826 | — | — |
| 1.16.5 | 4,450 | — | — |
| 1.21.1 | 5,919 | 23,421 | 21,006 |
| 26.1 | 3,788 | 6,992 | 12,059 |
| 26.1.2（对照） | 3,915 | 9,511 | 14,777 |

同一项目可能跨加载器，两个筛选条件也可能来自不同文件。统计不含只在其他平台发布的项目，不能据此推算兼容 JAR 数量或用户占比。26.1 的 Fabric 命中更多，选 NeoForge 的主要依据是与 1.21.1 的实现复用和三类资源接口覆盖。

## 现有适配架构

| 位置 | 在六个版本中的职责 |
| --- | --- |
| [protocol](../../src/protocol/java) | Java 8 消息格式、帧布局与控制协议 |
| [shared](../../src/shared/java/com/nobodiiiii/nexus) | 版本能力、几何与单格归属、存档、玩家日志、资源事务和回环认证 |
| [session](../../src/session/java/com/nobodiiiii/nexus) | 会话发现、目标选择、世界归属、玩家状态、交互借用与面板操作，不依赖渲染器或窗口 |
| [render](../../src/render/java/com/nobodiiiii/nexus) | 画面协议、视角与裁剪计算、绘制调度和越界模型记录 |
| [graphics](../../src/graphics/java/com/nobodiiiii/nexus) | 窗口交接、帧同步、GPU 通道、深度与遮挡、画面合成和原生菜单图层 |
| [legacy](../../src/legacy/java/com/nobodiiiii/nexus) 和 [legacy-core](../../src/legacy-core/java/com/nobodiiiii/nexus) | 三个旧版 Forge 的生命周期、玩家与世界、旧版输入和绘制阶段、Java 8 与 WGL 适配 |
| [modern](../../src/modern/java/com/nobodiiiii/nexus) | 现代 Forge 与 NeoForge 的世界、物品与渲染绑定，共用[注入模板](../../src/modern/coremods/nexus_zones.js) |
| [forge1710](../../forge1710)、[forge112](../../forge112)、[forge1165](../../forge1165)、[forge118](../../forge118)、[forge120](../../forge120)、[neoforge1211](../../neoforge1211) | 各版本的真实游戏类、加载器入口、映射和资源处理 |

[SessionPlatform](../../src/session/java/com/nobodiiiii/nexus/SessionPlatform.java) 把客户端和集成服务器操作交给所属游戏线程。[BoxLifecycle](../../src/shared/java/com/nobodiiiii/nexus/box/BoxLifecycle.java) 统一处理挂载、划区、断开与释放。[BoxProjection](../../src/shared/java/com/nobodiiiii/nexus/box/BoxProjection.java) 管理两个原生世界之间的投影、单格变更、查询与转运。[背包选择](../../src/session/java/com/nobodiiiii/nexus/InventoryTarget.java)优先使用已绑定的实例。发现阶段区分加载器，相同版本的 Forge 与 Cleanroom 在界面上分别列出。

### 叠加画面与交互就绪

[ZoneGpuFrames](../../src/graphics/java/com/nobodiiiii/nexus/gpu/ZoneGpuFrames.java) 在两个方向协商场景、深度和界面纹理。旧画面可能仍被合成器持有。换尺寸时先退役共享通道，单独保留借出的本地纹理，待绘制栅栏完成后再释放。两端报价同时绑定本端和对端的代次，快速缩放回原尺寸也不会重用旧句柄。旧版客户端切换控制权、退出合成或丢失配置时主动归还画面。

[ZoneSessionState](../../src/session/java/com/nobodiiiii/nexus/ZoneSessionState.java) 通过 `SESSION_CONTROL` 同步区域归属、玩家姿态、暂停、环境、音量与预热目标。服务端按玩家逻辑位置和预热目标选择区块，不等渲染相机。无头测试可在类路径中移除 `render` 和 `graphics` 后运行。

[ZoneRenderSession](../../src/graphics/java/com/nobodiiiii/nexus/ZoneRenderSession.java) 观察会话变化，通过独立的 `FRAME_CONTROL` 协商窗口和画面。两条连接的消息可能先后到达。需要远端画面的客户端操作须等双方归属、玩家代次、区域及单格修订一致且 GPU 就绪。双端世界画面须匹配同一个相机样本。换屏后的已知目标与实时目标不一致时会拦截本次跨端动作，光标命中仍由原版和所属世界校验。诊断时对照 `zoneGpuTransport`、`zoneFrameTransport`、`zoneFastSync` 和 `zoneGpuUnavailable`。详见[画面合成方案及回退条件](../RENDERING_PLAN.md)。

### 方块模型越过时区边界

六个版本按方块原始坐标判断模型归属。草、花等模型继续使用原生随机偏移。[ZoneModelGeometry](../../src/render/java/com/nobodiiiii/nexus/ZoneModelGeometry.java) 在相机已有的两格预留范围内筛选来源，记录原生网格中可能跨界的四边形。区段重建、方块替换或时区变更时会更新记录。1.7.10 从原生绘制器读取平移前的顶点，其余版本读取方块在区段缓冲中追加的顶点。顶点数据只保存在本端。

[ZoneModelPass](../../src/graphics/java/com/nobodiiiii/nexus/ZoneModelPass.java) 按当前视角投影这些面。只有原生画面中深度吻合的越界部分能沿用已有的归属标记。合成时仍检查前景遮挡，镂空纹理沿用游戏实际写入的像素。该处理不改变方块碰撞、选取、更新、存档或帧协议。

替换渲染器若绕过原生网格入口或使用无法识别的顶点布局，对应画面仍按空间边界裁剪。超出两格采集余量的模型可能显示不全。半透明批次只保留原生绘制后可用的深度，已经混合的多层表面无法逐层还原。

### 1.12.2 · 两种独立环境

[forge112](../../forge112/build.gradle) 使用 ForgeGradle 6.0.54、Forge 2860 和 MCP stable 39。控制器在运行时检测实际 GL 绑定。传统端以 Pbuffer 共享当前 Display 的纹理，Cleanroom 端通过当前 Win32 OpenGL 上下文创建工作上下文。后者同时覆盖 GLFW 与 SDL 窗口，不需要给每个渲染模组写一条链路。

旧版在相机设置完成后同步视图，天空和云层绘制结束后、地形准备前恢复共享投影。原生半透明地形绘制时，GPU 单独保留预乘颜色和深度。1.12.2 原版的 VBO 和显示列表路径可按区段分开收集特区前后的两层地形，再与对端画面按深度合成。整批提交且不提供区段回调的渲染器保留一层，单个区段内已经混合的表面也共用一个深度。

菜单按独立透明图层传输，由所属客户端执行原生交互。[Forge 能力接口](https://docs.minecraftforge.net/en/1.12.x/datastorage/capabilities/)按面解析物品、流体和能量。

### 1.7.10 · GTNH 环境与旧注册表

[forge1710](../../forge1710/build.gradle) 基于 RetroFuturaGradle 1.4.9。FML 声明四项依赖，发行包用 `Lwjgl3ify-Aware` 保持 WGL 和 LWJGL 3 的直接调用。Angelica 接管游戏的固定功能调用。数值 ID 与 metadata 在所属实例解析，旧版物品的原始注册名和不支持的副手内容可随封存数据返回。物品使用 `IInventory` 和 `ISidedInventory`，流体使用 [IFluidHandler 与 ForgeDirection](https://github.com/MinecraftForge/MinecraftForge/blob/1.7.10/src/main/java/net/minecraftforge/fluids/IFluidHandler.java)。此版没有标准 Forge Energy，跨端能量操作关闭。

### Java、存档与高度

共享逻辑保持单份源码。[旧版构建](../../gradle/portable.gradle)先用 JDK 17 编译可移植部分，再由[构建工具](../../tools/legacy/src/main/java)处理记录类型和新 API，逐项检查 JDK 8 与 Gson 2.2.4 可链接性。游戏适配器用 JDK 8 编译。1.18.2 和 1.20.1 使用 JDK 17，1.21.1 使用 JDK 21。旧版客户端在实例注册前加载经校验的 Win64 桥，按账户、进程创建时间和 PID 验证本地进程。两类客户端共用认证协议与 CRC32C 日志格式。

[SaveFormat](../../src/shared/java/com/nobodiiiii/nexus/runtime/SaveFormat.java) 按目标版本创建原生客端存档。六个版本新建的整列、有限三维区域和单方块在同一维度内共用各自版本的原生世界。整列由 X、Z 决定归属，沿 Y 轴没有交接面。实际建造范围与虚空逻辑由所属版本决定。普通选区按共同高度建立玩家空间，工作范围只预留方块写权，二者都与单格共用该版本原生目录。

[BoxBiomes](../../src/shared/java/com/nobodiiiii/nexus/box/BoxBiomes.java) 在原生划区搬迁时随方块封存来源群系，在重新连接和单方块布局变化时通过区域通道补齐投影列的群系。客端的空白世界保存原生群系，投影边缘已加载的相邻列提供染色采样。普通生成器、主端未迁移的方块与自然生成的区块不受影响。双方须使用区域协议 13，升级前须完成旧版在途搬迁。

1.7.10 和 1.12.2 每个 X/Z 仅保存一个群系。接收三维群系时取所选范围内最接近 Y=64 的高度，整列取 Y=64。较新版本按 4×4×4 单元存储，从二维数据取每个单元最小 X/Z 的样本。转换范围只涉及共同高度。客端在 `nexus/box-zones/<区域 ID>/biomes` 记录继承时的群系，迁回时仅合并能在主端表示且完整归属释放范围的群系单元变更，避免替代值或局部编辑覆盖周围群系。原生颜色算法仍可能有版本差异。

[BoxMigration](../../src/shared/java/com/nobodiiiii/nexus/box/BoxMigration.java) 在两端分别构造 [MigrationGrid](../../src/shared/java/com/nobodiiiii/nexus/box/MigrationGrid.java)，用区段坐标、掩码和调色板验证每一页。整列和有限选区的迁移及迁回采用相同规则。目标高度外的选中地形在正式提交时清空。共同高度内未获准转换的方块、方块实体及计划刻继续留在原生实例。接收端确认本次安装后，来源端核对完整保留掩码，才清理已移交的内容。规则与可损转换见[映射指南](../MAPPING.md)。

[WorldOwners](../../src/shared/java/com/nobodiiiii/nexus/box/WorldOwners.java) 绑定存档、版本、加载器和实例。客端目录为 `nexus/owners/<版本>/peer-world`，会话清单和事务回执仍在 `nexus/box-zones/<会话 ID>/`。仅在原会话完全归档后复用目录。绑定实例或注册表不符时停止挂载。双端使用已有空间索引，[OwnerAtlas](../../src/shared/java/com/nobodiiiii/nexus/box/OwnerAtlas.java) 提供三、四方的区段归属与路由模型。当前联机、玩家交接和原生画面合成开放双端。

### 跨版本只读地形

每个主世界实例维护一份 [TerrainView](../../src/shared/java/com/nobodiiiii/nexus/terrain/TerrainView.java)。六版都在受控的非玩家生物和方块实体回调中处理世界、区块、原生区段、调色板、空段、相关高度图和寻路读取。作用域绑定对应世界与服务器线程，嵌套调用结束或抛错时恢复。本端位置保留原生对象。原生修改、存盘、采样走原始数据入口。详见[实现和离屏验收记录](../WORLD_ACCESS.md)。

- **加载与更新**　[TerrainAtlas](../../src/shared/java/com/nobodiiiii/nexus/terrain/TerrainAtlas.java) 随实际加载主动推送基础页，已发布的远处方块可以直接按索引首读。读者按空间、布局、装载代次、基线和内容序号核验成组更新。身份或基线变化会撤销相关页。碰撞、通行、光照和能力等详情按需订阅，生物周围最多预取 27 个区段。查询不生成区块或取得加载票。
- **结构识别**　双方能精确表示的普通原版状态可用于原生方块比较。模组方块和带方块实体的状态保留公开注册名，物理查询使用源端的碰撞箱、通行属性、水或熔岩及光照。单格传输至多 16 个碰撞箱，过于复杂的形状保守处理。私有 NBT、机器内部状态和自定义寻路代价留在所属版本。结构依赖方块实体或模组私有网络时，普通方块查询不足以完成识别。
- **显式读取**　[ZoneWorld.inspect](../../src/session/java/com/nobodiiiii/nexus/ZoneWorld.java) 返回 `null` 表示本版原生读取。`UNKNOWN` 不能证明空气、实心或可写。`status` 另列缺页、卸载、超龄、离线、高度外和无效绑定。`detailed()` 为假时只能使用基础页已证明的字段，依赖动态形状的动作需要等待。任意外部回调和没有合法失败值的接口不保证透明。
- **预算**　基础页目录上限为 65,536 个区段，估算预算 192 MiB。详情最多 4,096 区段，预取为前台保留 512 个名额，估算预算 128 MiB。计入旧页、候选和派生记录，优先收缩可选详情。基础页确认最多有效 100 刻或 5 秒，详情最多 160 刻或 8 秒。读取不续期。连续 300 刻未访问的详情会被回收。预算是缓存估算，不能代替整机内存和游戏刻实测。
- **生物归属**　生物的 Forge 或 NeoForge 持久数据以 `NexusMobOrigin` 记录原版本。整列交接保留带标记的原生骑乘组合。对端用短期实体编号和包围盒补充取景及瞄准，最终命中由原生端重新检查。另一端不会生成生物副本，两个版本的生物也不会自动成为彼此 AI 的目标。原生区块卸载、模拟距离、消失规则及连接状态仍然生效。

### 统一世界访问与物流

[ZoneWorld](../../src/session/java/com/nobodiiiii/nexus/ZoneWorld.java) 将当前主世界、服务端线程、授权连接和时区归属绑定在一起。原生坐标继续使用本地世界。异版本坐标的方块、流体、光照、碰撞以及方块实体查询共用上面的区段视图。客户端、异步线程、其他维度、未连接的会话不能借用该视图。

| 入口 | 语义 |
| --- | --- |
| `inspect(level, x, y, z)`、`status` 和 `section` | 按格读取公开状态，查询有效性，或固定不可变区段以供遍历。 |
| `ports(level, packed)` 与 `cell.capabilities(face)` | 位置使用 `ZoneCells.pack`。每面用 3 位表示物品、流体、能量。方向为 Forge 的 0 至 5，无面查询使用 -1。 |
| `stock(level, x, y, z, kind, face)` | 只读样本。未命中时返回空值并异步查询，稍后重试。读取不发起扣款。 |
| `blockEntity(level, x, y, z)` | 返回本版本可识别的通用接口。边界沿用已存在的代理，内部坐标按需创建本地对象，既不放入区块，也不注册更新。 |

[物品视图](../ITEM_VIEWS.md) 统一背包、掉落物、容器和自动化接口的身份与投影。缺少原物品的实例可以保管经验证的封存栈，能无损还原的实例使用原生栈。

[WorldResources](../../src/shared/java/com/nobodiiiii/nexus/box/WorldResources.java) 合并只读样本请求。每端最多缓存 512 项预览和 512 个虚拟接口，每批最多 32 项。样本 8 刻后可刷新，24 刻后失效。区块卸载、提供者或归属变化、连接重建时撤销相关接口。

[CapabilitySession](../../src/shared/java/com/nobodiiiii/nexus/box/CapabilitySession.java) 在已知的外层机器回调中使用 [DirectionWindow](../../src/shared/java/com/nobodiiiii/nexus/runtime/DirectionWindow.java) 申请方向。所属端在安全点按调用顺序处理原生接口。模拟不扣货。真实修改使用独立的操作编号和回执，按实际数量交付。1.7.10 的无返回值库存写入只能在可保管余量的已加载区块内使用。旧日志列镜像仅支持预览。

[LiveMount](../../src/shared/java/com/nobodiiiii/nexus/box/LiveMount.java) 在已认证会话中维护归属修订、玩家状态、借用、迁移和掉落物交接。原版保存或正常关闭触发同批准备和原生保存，确认两份回执后提交主端元数据。未能证明唯一结果的修改会阻止确认。余额随原生区块保存，公开缓存按加载状态重建。

### 1.16.5 · 原生区域与 Java 8

[forge1165](../../forge1165/build.gradle) 使用 ForgeGradle 6.0.54、Forge 36.2.42 和官方 1.16.5 映射。构建进程使用 JDK 17，[共享代码](../../gradle/portable.gradle)经 Java 8 链接检查后与本版适配器一起重混淆。[名称映射](../../forge1165/src/main/legacy.properties)让三个旧版共用会话、交接、区域、资源账本、菜单和画面传输实现。

- 1.16.5 用原生注册表读取方块名称和属性。整列分配给 1.16.5 时建造范围是 Y 0 至 255，分配给 1.18.2、1.20.1 或 1.21.1 时是 Y −64 至 319。
- 跨版本接口按面重新查询 Forge 物品、流体、能量能力，保管余额随原生区块保存。界面在拥有它的客户端运行，另一端只转发输入和接收图层。
- [原生测试](../../forge1165/src/legacyAudit/java/com/nobodiiiii/nexus/LegacyNativeAudit.java)使用 Forge 的方块注册表与 1.16.5 世界生成解码器检查地形和客端存档。[注入检查](../../forge1165/src/legacyAudit/java/com/nobodiiiii/nexus/LegacyHookAudit.java)对 Forge 的 SRG 类执行发行脚本并核对方法签名。Java 8 和 LWJGL 3.2.2 另有离屏 WGL 双向合成测试。实机画面、输入和第三方渲染器尚待验证。

## NeoForge

### 1.21.1 · 已接入跨加载器会话

[独立工程](../../neoforge1211/build.gradle)基于 NeoForge 21.1.234、ModDevGradle 2.0.141、Gradle 8.14.3 和 JDK 21，使用官方类名与 `META-INF/neoforge.mods.toml`。1.20.1 和 1.21.1 共用[原生世界适配](../../src/modern/120plus/java)。[加载器绑定](../../src/modern/loader/java)共享渲染区段、事件和边界账本代码。1.18.2 与 1.20.1 的旧物品 NBT 编解码器位于 [Forge 源集](../../src/modern/forge/java)。

- **物品与存档**　[新端](../../neoforge1211/src/main/java/com/nobodiiiii/nexus/ItemTransfer.java)使用原生注册表上下文和[数据组件](https://docs.neoforged.net/docs/1.21.1/items/datacomponents/)。普通物品和可表示的耐久值可直接使用。无法在旧端表示的组件补丁会封存，数量和槽位独立处理。显式移除默认组件也能随物品返回。无法持久化的组件会阻止交接。旧端的方块实体不能在新版作为本地方块实体执行。
- **地图和计分板**　[存档读写](../../neoforge1211/src/main/java/com/nobodiiiii/nexus/NativeWorldFiles.java)处理旗帜名称、颜色、展示框坐标和计分板的 19 个显示位置。旧版不支持的分数格式和显示名称会单独保留。返回时若目标或分数已改动，沿用改动后的记录。[离屏测试](../../neoforge1211/src/audit/java/com/nobodiiiii/nexus/NeoWorldFilesAudit.java)覆盖新版落盘重读，以及通过 1.18.2 和 1.20.1 原生存档类往返。
- **能力与回执**　通过 [RegisterCapabilitiesEvent](https://docs.neoforged.net/docs/1.21.1/inventories/capabilities/) 注册代理。原生世界按位置和面解析物品、流体、能量，按通用能力的结果执行模拟、实际修改与确认。带有无法表示的附加数据的流体不会转运。区块卸载和归属变更会使旧接口失效。
- **渲染与网络**　[注入审计](../../neoforge1211/src/audit/java/com/nobodiiiii/nexus/NeoHooksAudit.java)在开发与实例字节码上分别执行 119 个转换，检查 138 个调用绑定、操作数类型和会话启动时要求的运行时注解。额外校验每帧渲染、窗口更新、顶点绘制和鼠标转向的原生调用点。[相机回归测试](../../neoforge1211/src/audit/java/com/nobodiiiii/nexus/NeoCameraAudit.java)核对观察端移动时的世界坐标和接管首帧。观察端在原生相机定位完成后应用共享位姿，接管端在本帧世界视场角确定后记录相机。本轮分别使用 21.1.234 开发类和本地 21.1.268 实例类。此前在 21.1.268 上已离屏核验与 Create 6.0.10、机械动力航空 1.3.3 和 Sable 2.0.6 同时加载时的客户端类转换。物品拆分回程、原生世界生成参数、存档和离屏 OpenGL 合成均有测试。实机菜单交互、焦点切换及其他模组组合仍待玩家验证。

#### Sable 2.0.6 子世界

当 1.21.1 以客端接入其他版本时，允许在 1.21.1 时区内组装原生物理结构。Sable 分配的子世界存储列由本地读写，未分配的预留列、已卸载的结构和已有跨版本归属不会因此获得额外权限。该路径不为新结构自动创建跨版本选区。在结构上混用不同版本的方块仍需由 1.21.1 担任主端。已被 Sable 移除的结构不会自动恢复。

1.21.1 主端通过 [Sable 的空间接口](../../neoforge1211/src/main/java/com/nobodiiiii/nexus/SablePlots.java)查询子世界的 UUID、区块和姿态。区域、独立单格与主世界共用原生存档、64 列预算和既有客端。跨版本方块仍由所属实例执行，主端用逻辑姿态校验操作，用渲染姿态绘制边框与[静态外观](../../neoforge1211/src/main/java/com/nobodiiiii/nexus/PlotModels.java)。玩家随载具移动时保持主端控制。客端无需 Sable。

区域清单用 `plotId` 记录归属，主端在同一目录的 `plots.json` 中保存区块列与子世界 UUID 的对应关系，包括独立方块及其相邻投影列。活跃归属通过 Sable 的加载票保持驻留，释放最后一处归属时撤销。重开时若同一存储位置的 UUID 已变化，暂停投影以避免写到新结构。组装、拆分、合并和拆解引起的方块换址不会自动迁移归属。回退旧构建或移除 Sable 前，先在当前构建释放这些区域并移除独立方块。

使用 JDK 21 运行 `./gradlew.bat -p neoforge1211 sableApiAudit "-PnexusSable=<Sable JAR 的绝对路径>"` 可离屏检查本地 JAR 的公开方法和复合旋转坐标。普通审计使用模拟的区块归属，覆盖单格索引重开、卸载、位置复用和释放。两项检查均不启动游戏。

在仓库的 `.minecraft/versions/1.21.1-NeoForge` 实例中安装对应 JAR。使用 `python scripts/quickplay.py --only 1.21 --dry-run` 可检查启动参数，双开时用 `--peer 1.21` 选择该客端。旧发行包无法识别新版本，参与连接的实例须一起更新。

### 26.1 · 分别验证存档、取帧和事务

建议新增 `neoforge261`，沿用 [26.1 MDK](https://github.com/NeoForgeMDKs/MDK-26.1-ModDevGradle) 的 ModDevGradle 2.0.150、Gradle 9.2.1 和 JDK 25。官方已取消游戏混淆，移除本模块的 SRG 映射和 Forge `reobfJar` 假设。Java 25 要求 [Gradle 9.1.0 或更高](https://docs.gradle.org/current/userguide/compatibility.html)，另核查 [JNI 原生访问](https://docs.oracle.com/en/java/javase/25/docs/specs/man/java.html)的实际调用模块与启动参数，保留原生桥校验。

1. **存档。** [Mojang 26.1 变更](https://www.minecraft.net/en-us/article/minecraft-java-edition-26-1)把主世界区块、实体和 POI 移至 `dimensions/minecraft/overworld/`，玩家数据移至 `players/data/`，`level.dat` 的 `Player` 改为 `singleplayer_uuid` 引用。让 26.1 自行初始化客端存档，先做保存、重开和玩家恢复。检查点须覆盖实际引用的文件，防止只还原 `level.dat` 后出现空背包。
2. **取帧。** `Screen#extractRenderState` 负责提取界面状态，抓取应在原生绘制完成后进行。对照 [26.1.0.19-beta 源码包](https://maven.neoforged.net/releases/net/neoforged/neoforge/26.1.0.19-beta/neoforge-26.1.0.19-beta-sources.jar) 的 `RenderLevelStageEvent.AfterOpaqueBlocks`、`AfterTranslucentBlocks` 等事件，验证纹理生命周期、深度方向、透明排序和 UI 合成。首版只启用通过 Win64 桥互操作验证的 OpenGL 路径。
3. **资源事务。** [新版传输 API](https://neoforged.net/news/21.9-transfer-rework/)使用 `ResourceHandler<ItemResource>`、`ResourceHandler<FluidResource>` 和 `EnergyHandler`。代理事务只操作本地缓冲，回滚还原缓冲，根事务提交后才安排跨端结算。不能持有事务等待网络，也不能因子事务提交或模拟查询产生远端扣款。此版 `ChunkDataEvent#getData()` 返回 `SerializableChunkData`，须另验区块持久化附加数据能否让回执与余额一起保存。在写入中断后的恢复测试通过前，只提供查询。

## 验证与实施顺序

1. **旧版优先。** 先验证 1.12.2 原生 Forge 与 Cleanroom 各自连接 1.20.1，再覆盖 1.7.10 GTNH 和 1.18.2。用 [CoordinatorScenario](../../src/audit/session/java/com/nobodiiiii/nexus/CoordinatorScenario.java) 检查十五组配对的正反向。用[跨进程 GPU 测试](../../scripts/test_legacy_gpu.py)验证 Pbuffer、GLFW、SDL 与 WGL 的纹理共享、深度和透明合成。实际游戏中的入口、窗口焦点、操作感和大型整合包仍需单独验证。
2. **下一批适配。** 26.1 需要另行接入新版存储、取帧与事务。先与 1.20.1 双向配对，再覆盖其他版本。
3. **发布。** [构建](../../scripts/build.ps1)、[审计](../../scripts/audit_jars.py)与[安装](../../scripts/install_releases.ps1)共用[目标清单](../../scripts/release-targets.json)。构建仅执行离屏测试和审计。安装时检查锁和模组身份，按 SHA-256 校验新文件并直接替换，不保留旧包。未列入目标的实例保持原状。

## 核对依据与范围

- 三个旧版的 Forge、Java、LWJGL 与 Gson 来自本机 `.minecraft/versions/<版本>-Forge/` 的启动清单和 `.minecraft/libraries/` 的类条目。1.16.5 客户端 `version.json` 的 `world_version` 为 2586。更早的版本参考 [DataVersion 历史](https://minecraft.wiki/w/Data_version)及 [1.12.2 记录](https://minecraft.wiki/w/Java_Edition_1.12.2)。
- 新版 Java 和 LWJGL 对照 Prism Launcher 的 [1.21.1](https://meta.prismlauncher.org/v1/net.minecraft/1.21.1.json) 与 [26.1](https://meta.prismlauncher.org/v1/net.minecraft/26.1.json) 清单。存档版本核对游戏元数据镜像 [1.21.1](https://raw.githubusercontent.com/misode/mcmeta/1.21.1-summary/version.json) 和 [26.1](https://raw.githubusercontent.com/misode/mcmeta/26.1-summary/version.json)。两个 NeoForge 源码包的 SHA-256 与 Maven 发布值一致。
- [旧版安装说明](LEGACY.md)列出本次检查的实际依赖、优化模组、构建方式与验证范围。加载器接口、Mixin 声明和离屏 GPU 测试各自覆盖不同层面。未执行游戏实机测试。

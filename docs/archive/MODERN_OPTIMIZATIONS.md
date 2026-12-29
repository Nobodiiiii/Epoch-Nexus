# Epoch Nexus：现代 Forge 优化模组

> 本文为历史记录。文中版本矩阵、实验入口和实施先后保留原貌。当前范围与命令见[工程手册](../README.md)。

适用范围：Java 17，Minecraft 1.18.2 / Forge 40.3.12 和 1.20.1 / Forge 47.4.0。下表是 **2026-12-14 检查的样本**，不是必须安装的依赖，也不是整合包实机认证。每个实例独立选模组，不要求两边使用相同的渲染器。

**配置建议**：一个实例只装 Embeddium 或 Rubidium 其中一个。先用默认图形设置，不加光影。若用 Dynamic FPS，隐藏、最小化及失焦时仍需允许渲染；不要设为 0 FPS。若用 Canary，保留默认关闭的 `block.hopper`。

## 实包与检查范围

链接指向各自检查的 Forge 文件。17 个样本按发布文件的 SHA-512 校验后只读检查，未执行其代码。以下“方法测试”指把样本中的真实方法体交给 Nexus 转换器和 ASM 校验器；“静态”仅检查归档内容、Mixin 声明或字节码。均不等同于启动游戏。

| 模组 | 1.18.2 | 1.20.1 | 结论与边界 |
| --- | --- | --- | --- |
| Embeddium | [0.3.18](https://modrinth.com/mod/embeddium/version/xuVAgh89) | [0.3.31](https://modrinth.com/mod/embeddium/version/UTbfe5d1) | 方法测试。保留原生地形批绘、排序、可见性和网格队列，Nexus 在外层做跨端合成。 |
| Rubidium | [0.5.6](https://modrinth.com/mod/rubidium/version/9DCa1IzX) | [0.7.1](https://modrinth.com/mod/rubidium/version/VKligEsm) | 方法测试。同一条批绘路径，不与 Embeddium 叠装。 |
| Entity Culling | [1.6.1](https://modrinth.com/mod/entityculling/version/jFORrKV6) | [1.12.3](https://modrinth.com/mod/entityculling/version/cpYS7AdN) | 静态。使用原生实体、方块实体渲染入口；Nexus 检查归属，不强制通过剔除。未验证额外相机视角下的遮挡结果。 |
| ImmediatelyFast | 本次无样本 | [1.5.5+1.20.4-forge](https://modrinth.com/mod/immediatelyfast/version/rvsLEEZU) | 静态。该文件的版本列表包含 1.20.1。沿用原生缓冲批次，在截取不透明深度前 `endBatch()`，不逐模型强制刷新。 |
| ModernFix | [5.18.0](https://modrinth.com/mod/modernfix/version/Vlkqd178) | [5.28.9](https://modrinth.com/mod/modernfix/version/bN1zN6sT) | 静态。保留原生 `GameRenderer.renderLevel` 调用和资源重载；未测试所有可选开关。 |
| FerriteCore | [4.2.2](https://modrinth.com/mod/ferrite-core/version/fs07zE6w) | [6.0.1](https://modrinth.com/mod/ferrite-core/version/DG5Fn9Sz) | 静态。不复制或替换其内部数据结构；未测内存节省量。 |
| Canary | [0.3.3](https://modrinth.com/mod/canary/version/BOBNc9zb) | [0.3.3](https://modrinth.com/mod/canary/version/lauzXB0n) | 静态。手动启用漏斗缓存可能绕过 `HopperBlockEntity.getContainerAt` 的跨区查询，不列为已支持。 |
| Starlight | [1.0.2](https://modrinth.com/mod/starlight-forge/version/5aMZMK7v) | [1.1.2](https://modrinth.com/mod/starlight-forge/version/cNa0vkNj) | 静态 + Nexus 光照缓存测试。不能把 `retainData`、`queueSectionData` 被调用当作已完成重照的证据；未实测边缘光照。 |
| Dynamic FPS | [3.11.4](https://modrinth.com/mod/dynamic-fps/version/2gbUjorL) | [3.11.4](https://modrinth.com/mod/dynamic-fps/version/EjdIWWqG) | 静态。完全停绘会让另一端收不到新帧，低帧率会增加画面滞后。Nexus 不改用户配置、不绕过停绘。 |

## 实现和已知限制

- **原版与批绘分流**：在两种画质分支共七个 `renderChunkLayer` 调用点前后采样，保留原调用。若不透明地形仍执行原版区段循环，继续逐区段裁剪。替换渲染器可能把原版 `ViewArea` 缩至 1×1 列并将原版工作线程数设为 0；遇到这样的占位网格时，不再向它提交任务、重排可见列表或抽取上传队列。落地检查仍使用渲染器的 `isChunkCompiled`。不按模组名或私有类选路。
- **透明批次**：需要合成时才启用。普通画质使用透明黑颜色附件，共享原生深度；前台把预乘颜色叠回原画面。Fabulous 隐藏端读取原生透明和天气目标，前台继续使用原生合成。整个过程不回读像素到 CPU。批次最终只剩各像素的合成色和写入的深度，**无法把同一批次内隔着时区边界的多层水、玻璃重新拆开**。这种场景优先用原版渲染器。
- **非标准渲染管线**：捕获时若目标不是预期的原生帧缓冲，放弃该次不完整的跨端合成，保留原生渲染。诊断 `zoneTerrainBackend=native_batch` 表示走过批绘合成，`external_framebuffer` 表示目标不匹配。OptiFine、Oculus、光影包、自定义多目标缓冲和更换图形后端未覆盖。
- **原生光照**：把待验证的区块光照数组与 `isLightOn` 一起隔离，避免只检查键是否存在的加载器把失效缓存当成完整亮度。保留各自引擎的本地计算，不复制其他版本的光照引擎状态。不改跨版本协议、持久存档格式或配置，不要求迁移。

## 复验

在 Windows PowerShell 中，从仓库根目录执行。先按 [README](../../README.md) 配置 JDK 17、ForgeGradle 和原生桥。下例把同版本的两份样本当作只读数据，不加入运行时类路径，也不启动或安装到游戏实例。样本路径为示例，替换为上表对应的本地 JAR。去掉 `-PnexusRendererSamples` 仍会运行常规审计，但不会检查第三方方法体。

```powershell
$bridge = (Resolve-Path build/native/gpu-bridge/package).Path
./gradlew.bat -p forge118 assemble nexusAudit "-PnexusGpuBridgeDir=$bridge" "-PnexusRendererSamples=D:\samples\embeddium-118.jar;D:\samples\rubidium-118.jar"
./gradlew.bat -p forge120 assemble nexusAudit "-PnexusGpuBridgeDir=$bridge" "-PnexusRendererSamples=D:\samples\embeddium-120.jar;D:\samples\rubidium-120.jar"
```

- `zoneTickGateTest`：验证 Forge 开发映射和 SRG 调用点、标准区段绘制、占位网格，以及可选样本的替换方法没有被改写。
- `zoneOpaquePassTest`：离屏 OpenGL 验证批次前后台、透明预乘、归属裁剪、原生目标切换、GL 状态恢复及重载。
- `zoneLightCacheTest`：覆盖原生缓存、显式 false 标志、未获准复用、非法数组和区段布局变化。

未验证完整 Mixin 装载顺序、实机跨界、第三方混装、FPS 或帧时间收益。

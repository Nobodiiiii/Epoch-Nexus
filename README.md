# Epoch Nexus `0.2.0-beta.1`

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

## English

Epoch Nexus lets you play **two different Minecraft versions** in the same single-player Overworld. Choose any two of **1.12.2 Forge, 1.20.1 Forge and 1.21.1 NeoForge**. An **Epoch Zone** is a part of the world that runs in the other version. Both clients run on your PC, each with its own mods. Their views are combined on the GPU. By default, control switches as you cross a zone boundary.

- Developed by **Nobodiiiii** · [PolyForm Shield 1.0.0](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES)
- Mod ID, namespace and command root — `epoch_nexus`
- [Overview](INTRO.md#english) · [Release notes](CHANGELOG.md#english) · [Security, privacy and native library](SECURITY.md#english)

### For Players

#### Requirements & Installation

Use two separate profiles under the same **Windows x64** account. Your GPU and driver must support shared textures. Put the matching JAR in each profile’s `mods` folder. Use the same Epoch Nexus release on both sides.

| Minecraft | Loader | Java | Release JAR |
| --- | --- | --- | --- |
| 1.12.2 | Forge 14.23.5.2860 | 8 | `epoch_nexus-1.12.2-0.2.0-beta.1.jar` |
| 1.20.1 | Forge 47.4.0+ (47.x) | 17 | `epoch_nexus-1.20.1-0.2.0-beta.1.jar` |
| 1.21.1 | NeoForge 21.1.234+ (21.1.x) | 21 | `epoch_nexus-1.21.1-0.2.0-beta.1.jar` |

> **Before updating**, finish any pending transfers, return borrowed inventories and close both clients. This release cannot resume unfinished operations from another build.

#### Quick Start

1. Launch both clients. Open a single-player Overworld in either one and keep it closed to LAN. This client is the **host**. Leave the **guest** at its title screen.
2. Take a tuner from the Creative inventory or craft one with a shapeless recipe.
   - **Epoch Zone Tuner (Area)** — Combine a compass with an amethyst shard, or an ender pearl on 1.12.2. Right-click two opposite corners, then right-click again to choose a version. Hold `Ctrl` to target air. Use `Ctrl + Scroll` to adjust the distance or move a selected face. `Shift + Right-click` clears the selection.
   - **Epoch Zone Tuner (Chunk)** — Combine a compass with Nether quartz. Right-click to select the entire chunk column you’re standing in.
3. Select the guest and check the build height. For a preview, run `/epoch_nexus mapping preview` before creating the zone. Confirm once to generate a report, read it with `/epoch_nexus mapping report preview`, then repeat the same selection to proceed.

   > **By default, confirming once can permanently erase terrain.** When the destination accepts the zone, blocks and their contents outside its build height are cleared within the selection. Moving a whole column from 1.20.1 or 1.21.1 to 1.12.2 clears Y −64 to −1 and 256 to 319. Releasing the zone cannot restore those layers.

4. Click **Confirm**. Press **X** to check progress. Once the zone is ready, walk across its boundary. Use the active window if the other client shows a black background.
5. Right-click an existing zone with a tuner to review its release. Press **X** (`/epoch_nexus gui`) to open **Epoch Zones** and manage connections, borders, chunks and sealed items.

#### Playing Across Versions

- **Switch in place** — Open your inventory, put down anything on the cursor and clear the crafting grid. Hover over the tabs on the right to see the available versions. Click a tab to switch your player to that version at the same position. Its inventory opens automatically, with its own Creative tabs in Creative mode.
- **Individual blocks** — Close the inventory and place a block as usual. You can switch back using the same inventory tabs. The block stays in the version that placed it. Walking over an individual block does not switch your player.
- **Items and machines** — Both inventories use the same items. An item a version cannot represent stays sealed until it reaches a compatible version. With both clients connected, you can pick up drops across a boundary and move items, fluids and Forge Energy through compatible machine faces. Support depends on the interfaces each machine exposes.
- **Player control** — Turn off **X → Options → Auto-switch** to keep your current version across zone boundaries. You can still switch manually from your inventory.
- **New terrain** — In **X → Options → New terrain**, choose **Host** (default), **Guest** or **Follow player version**. This affects only unclaimed chunks. Guest-generated columns trigger normal crossings and keep their owner on save. Terrain and structures can meet unevenly at the boundary.
- **Sable (experimental)** — With Sable 2.0.6 on 1.21.1, you can place blocks from either version on a moving structure. Either client can host the world. To mark an area on the structure with the Area Tuner, host on 1.21.1 and pick both corners on the same structure. Release marked areas before splitting or disassembling it.

#### Good to Know

- **Zones** — Manual zones and individual blocks can cover up to 64 chunk columns in total. Guest-generated columns are exempt. Release overlapping manual areas before claiming a whole column. Independent blocks may remain after you release an area. Keep the other client connected while they are in use.
- **Chunk Map** — Press **X** and select a chunk to add or release a column. Scroll to zoom, right-drag to pan and left-drag to filter the zone list.
- **Controls & Display** — Match movement keybinds on both clients. `F11` toggles synchronized borderless fullscreen. The background client continues rendering.
- **Saves & Profiles** — Let both clients finish saving and exit before moving the entire world folder, including `nexus/`. Keep `nexus/instance.json` when moving a profile. Omit it when creating an independent copy.
- **Settings** — Each profile reads `config/epoch_nexus/features.json`. Use the [defaults](examples/features.json) or keep [shared settings](docs/FEATURES.md) consistent and restart both clients after changes. See the [mapping guide](docs/MAPPING.md) for migration rules and machine work areas.
- **Local communication** — Both clients use local loopback (`127.0.0.1`) and a bundled Win64 bridge for shared memory, GPU textures and window focus. See [SECURITY.md](SECURITY.md#english).

### For Developers

#### Prerequisites

- Windows x64, PowerShell 7, Python 3.11+, JDK 17, JDK 8 for 1.12.2 and JDK 21 for 1.21.1
- CMake and Ninja with MSVC and the Windows SDK, or Clang and LLD
- Gradle 8.14.3 and cached dependencies for offline builds

#### Build, Test & Audit

```powershell
./scripts/build.ps1 -Offline
python -B -X utf8 scripts/diagnose.py
```

Quick checks changed targets. Use `-Mode Full` for the three-version offscreen regression suite. Omit `-Offline` to fetch missing dependencies. JARs go to `build/releases/` and the Win64 bridge to `build/native/gpu-bridge/package/`. For a local install, close the target clients and run `./scripts/install_releases.ps1`. See the [engineering guide](docs/README.md) and [native build verification](native/gpu_bridge/README.md).

---

<a id="简体中文"></a>

## 简体中文

Epoch Nexus 让你在同一个单人主世界里游玩**两个不同的 Minecraft 版本**。从 **1.12.2 Forge、1.20.1 Forge 和 1.21.1 NeoForge** 中任选两个即可。你可以划出一片由另一版本运行的区域，称为**时区**。两个客户端在本机各自运行对应版本的模组，画面由 GPU 实时合成。默认情况下，跨过时区边界就会自动切换控制权。

- 由 **Nobodiiiii** 开发 · [PolyForm Shield 1.0.0 许可证](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES)
- 模组 ID、命名空间与命令根　`epoch_nexus`
- [模组简介](INTRO.md#简体中文) · [更新日志](CHANGELOG.md#简体中文) · [安全、隐私与原生库说明](SECURITY.md#简体中文)

### 玩家指南

#### 环境与安装

在同一台 **Windows x64** 电脑的同一系统账户下准备两个独立实例。显卡和驱动须支持纹理共享。将下表对应的 JAR 分别放入两个实例的 `mods` 目录，两端使用同一发行版本的 Epoch Nexus。

| Minecraft | 加载器 | Java | 发行包 |
| --- | --- | --- | --- |
| 1.12.2 | Forge 14.23.5.2860 | 8 | `epoch_nexus-1.12.2-0.2.0-beta.1.jar` |
| 1.20.1 | Forge 47.4.0+（47.x） | 17 | `epoch_nexus-1.20.1-0.2.0-beta.1.jar` |
| 1.21.1 | NeoForge 21.1.234+（21.1.x） | 21 | `epoch_nexus-1.21.1-0.2.0-beta.1.jar` |

> **更新前**请先完成正在进行的迁移和转运，归还借用的背包，再退出两个客户端。本版无法接续其他构建中未完成的操作。

#### 快速上手

1. 启动两个客户端。任一端进入**未向局域网开放**的单人主世界，作为**主端**。另一端作为**客端**，停留在主菜单。
2. 从创造模式物品栏取出调谐器，或按以下配方无序合成。
   - **时区调谐器（区域）**　用指南针和紫水晶碎片合成，1.12.2 将紫水晶碎片换成末影珍珠。右键选定两个对角点，再次右键选择版本。按住 `Ctrl` 可在空中选点，用 `Ctrl + 滚轮` 调整距离或推拉选中面，用 `Shift + 右键` 清空选区。
   - **时区调谐器（区块）**　用指南针和下界石英合成。右键即可选中脚下的整个区块列。
3. 选择客端并核对建造高度。如需预览损失，请先运行 `/epoch_nexus mapping preview`。此时首次确认只生成报告，用 `/epoch_nexus mapping report preview` 查看结果，核对后再按相同范围划区。

   > **默认情况下，点击一次「确定」就可能永久清空地形。** 目标端接管后，选区内超出目标建造高度的方块及其内部物品会被清空。从 1.20.1 或 1.21.1 把整列迁往 1.12.2 时，清空范围为 Y −64 至 −1 和 256 至 319。释放时区无法恢复这些内容。

4. 点击「确定」，按 **X** 查看进度。收到创建完成的提示后即可跨界。如果另一端显示黑底提示，请在当前接管玩家的窗口操作。
5. 手持调谐器右键已有时区，可查看释放确认。按 **X**（`/epoch_nexus gui`）打开「时区管理」，可管理连接、边界线、区块与封存物品。

#### 跨版本游玩

- **原地切换版本**　打开背包，放下光标上的物品并清空合成格。将鼠标悬停在背包右侧的标签上，查看目标版本。点击标签，玩家会在原地切换到该版本，并自动打开对应的背包。创造模式下还可以使用该版本的创造栏。
- **放置独立方块**　关闭背包后照常放置方块，再通过背包右侧的标签切回。放下的方块仍由放置它的版本运行。走过独立方块不会触发玩家切换。
- **物品与机器**　两个版本共用一份背包。某个版本无法表示的物品会暂时封存，回到可识别的版本后还原。两端在线时，可以跨界拾取掉落物，也可以通过兼容的机器接口传输物品、流体和 Forge 能量（FE）。可用的操作取决于机器开放的接口和连接面。
- **玩家控制**　在 **X → 设置** 中关闭「跨界自动切换」，越界时即可保持当前版本。此时仍可通过背包手动切换。
- **新地形生成**　在 **X → 设置 → 新地形生成** 中选择「主端」（默认）、「客端」或「跟随玩家版本」。设置仅影响尚未认领的区块。客端生成的整列也会触发跨界切换，正常保存后保留归属。不同版本的地形和结构在交界处可能出现接缝。
- **Sable（实验性）**　在 1.21.1 上安装 Sable 2.0.6 后，可以在移动结构上放置两个版本的方块。任一端均可主持存档。要用区域调谐器在结构上划区，须由 1.21.1 主持存档，并在同一结构上选取两个角。拆解或分割结构前，请先释放手动划定的区域。

#### 实用说明

- **时区限制**　手动时区和独立方块合计最多覆盖 64 个区块列，客端生成的区块不占此额度。划定整列前请先释放重叠的手动区域。释放区域后可能仍有独立方块，使用这些方块时请保持另一端在线。
- **区块地图**　按 **X** 打开地图，选中区块，可添加或释放整列。滚轮缩放，右键拖动平移，左键框选可筛选时区列表。
- **操作与显示**　建议两端保持相同的移动键位。按 `F11` 可同步切换无边框全屏。后台客户端仍会渲染画面。
- **存档与实例迁移**　移动世界前，等两端正常保存并退出，保留整个世界文件夹（含 `nexus/`）。移动实例时请保留 `nexus/instance.json`，复制为独立实例时请排除该文件。
- **配置**　各实例读取自己的 `config/epoch_nexus/features.json`。可使用[默认配置](examples/features.json)，或保持两端的[互通开关](docs/FEATURES.md)一致，修改后重启两端。地形迁移规则与机器工作范围见[映射说明](docs/MAPPING.md)。
- **本机通信**　两端通过本机回环地址（`127.0.0.1`）通信。内嵌的 Win64 原生桥负责共享内存、GPU 纹理共享和窗口焦点交接。详见 [SECURITY.md](SECURITY.md#简体中文)。

### 开发者指南

#### 构建依赖

- Windows x64、PowerShell 7、Python 3.11+、JDK 17，1.12.2 另需 JDK 8，1.21.1 另需 JDK 21
- CMake 和 Ninja，配合 MSVC 与 Windows SDK，或 Clang 与 LLD
- Gradle 8.14.3，离线构建需要本地依赖缓存

#### 构建、测试与审计

```powershell
./scripts/build.ps1 -Offline
python -B -X utf8 scripts/diagnose.py
```

默认 Quick 检查有变更的目标。加 `-Mode Full` 可运行三版离屏回归。缺少依赖时去掉 `-Offline`。发行包输出至 `build/releases/`，Win64 原生桥输出至 `build/native/gpu-bridge/package/`。本地安装前请关闭目标客户端，再运行 `./scripts/install_releases.ps1`。详见[工程手册](docs/README.md)和[原生库构建验证](native/gpu_bridge/README.md#中文说明)。

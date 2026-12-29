# Epoch Nexus

[English](#english) | [简体中文](#简体中文)

## English

**Play different versions of Minecraft in the same world.**

Epoch Nexus allows two different versions of Minecraft to share a single world, bringing together blocks, items, mobs, and mods from different versions and allowing them to interact with one another.

You can switch versions at any time to use items and blocks from the other version, or assign part of your world to run in a different version. We call these regions **Epoch Zones**.

Each version runs independently, preserving its native game mechanics and mod environment. Both views are combined in real time, and control automatically switches between instances as you cross a zone boundary.

### Features

- **Flexible Epoch Zones**\
  From a single block to entire chunks, choose how much of your world belongs to each version.

- **Switch versions on the fly**\
  Switch your game version in place using the tabs on the right of your inventory. Keep the same inventory and access each version’s native Creative inventory.

- **Cross-version building**\
  Place blocks from different versions side by side without creating a zone first. Each block runs natively in its own version.

- **Cross-version interactions**\
  Use blocks, open machine interfaces, pick up items, and interact with mobs from the other version. Compatible machines can also exchange items, fluids, and energy.

- **Mixed terrain generation**\
  Choose which version generates new chunks, or let terrain generation follow your current game version.

- **Sable support (experimental)**\
  Combine blocks from different versions on the same moving structure, extending cross-version building to moving creations.

### Supported Versions

| Minecraft | Loader | Java |
|---|---|---|
| 1.12.2 | Forge 14.23.5.2860 | 8 |
| 1.20.1 | Forge 47.4.0+ (47.x) | 17 |
| 1.21.1 | NeoForge 21.1.234+ (21.1.x) | 21 |

Any two of these versions can be paired, and either can host the world.

### Getting Started

1. Install the corresponding version of Epoch Nexus in two separate game instances and launch both.
2. Enter a single-player world in one instance and leave the other at its title screen.
3. Open your inventory to switch versions, or use an Epoch Zone Tuner to create a zone.
4. Press **X** to manage connections, zones, and settings.

### Requirements & Notes

- Windows x64 only. Both game clients must run simultaneously.
- Only private single-player Overworlds are supported. Keep the world closed to LAN.
- Each instance can have its own set of mods. Compatibility depends on how individual mods are implemented.
- **Creating a zone permanently clears content outside the destination version’s build height within the selected area.** Review the selection carefully before confirming.
- Both instances communicate locally. The mod bundles a Win64 native library for shared memory, GPU compositing, and window management. It includes no telemetry or remote downloads.

[User Guide](README.md#english) · [Changelog](CHANGELOG.md#english) · [Security & Privacy](SECURITY.md#english)

---

## 简体中文

**在同一个世界里，游玩不同版本的 Minecraft。**

Epoch Nexus 允许两个不同版本的 Minecraft 共享同一个世界，让原本属于不同版本的方块、物品、生物和模组在同一个世界中共存、交互。

你可以随时切换版本，使用另一个版本的物品和方块，也可以将世界的一部分划分为由另一个版本运行的区域，我们称之为**时区**。

两个版本各自独立运行，保留原有的游戏机制和模组环境。它们的画面实时合成，跨过时区边界时，玩家的控制权也会随之切换。

### 核心特性

- **自由划分时区**\
  从单个方块到整片区块，你可以自由选择不同版本在世界中所占的范围。

- **随时切换版本**\
  通过背包右侧的标签原地切换游戏版本，共用同一份背包，并使用各版本原生的创造模式物品栏。

- **跨版本建造**\
  将不同版本的方块放在一起，无需提前划定时区。每个方块都由其所属版本原生运行。

- **跨版本交互**\
  你可以操作另一个版本的方块、打开机器界面、拾取物品，或与另一个版本的生物互动。兼容的机器之间还可以传输物品、流体和能量。

- **混合地形生成**\
  自由选择由哪个版本生成新的区块，或让地形生成跟随玩家当前的游戏版本。

- **Sable 支持（实验性）**\
  在同一个移动结构上使用不同版本的方块，让跨版本建造不再局限于静止的世界。

### 支持版本

| Minecraft | 加载器 | Java |
|---|---|---|
| 1.12.2 | Forge 14.23.5.2860 | 8 |
| 1.20.1 | Forge 47.4.0+（47.x） | 17 |
| 1.21.1 | NeoForge 21.1.234+（21.1.x） | 21 |

以上版本可任意两两组合，任一版本均可作为主端。

### 使用方式

1. 在两个独立的游戏实例中分别安装对应版本的 Epoch Nexus，并启动两个实例。
2. 在其中一个实例中进入单人世界，另一个实例停留在主菜单。
3. 打开背包即可切换版本，或使用时区调谐器划定时区。
4. 按 **X** 打开时区管理面板，管理连接、时区及相关设置。

### 环境要求与注意事项

- 仅支持 Windows x64，需要同时运行两个游戏客户端。
- 仅支持未向局域网开放的单人主世界。
- 两端可以安装不同的模组，具体兼容性取决于模组的实现方式。
- **创建时区时，选区内超出目标版本建造高度的内容将被永久清空。** 请在确认前仔细核对。
- 两个实例仅在本机通信。模组内嵌 Win64 原生库，用于共享内存、GPU 画面合成及窗口控制，不包含遥测或远程下载功能。

[详细使用说明](README.md#简体中文) · [更新日志](CHANGELOG.md#简体中文) · [安全与隐私说明](SECURITY.md#简体中文)

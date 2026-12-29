# Epoch Nexus `0.2.0-beta.1`

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

## English

Choose **two** versions for one private single-player Overworld on Windows x64. Either client can host the save. Install `0.2.0-beta.1` in both profiles.

| Minecraft | Loader | Java |
| --- | --- | --- |
| 1.12.2 | Forge 14.23.5.2860 | 8 |
| 1.20.1 | Forge 47.4.0+ (47.x) | 17 |
| 1.21.1 | NeoForge 21.1.234+ (21.1.x) | 21 |

### What you can do

- **Build across versions.** Combine whole chunks, 3D zones and individual blocks. Use the other version’s inventory and Creative tabs to place blocks without creating a zone first.
- **Choose where you play.** Cross a zone boundary to switch automatically, or click a tab on the right of your inventory to switch in place. Choose which version generates new terrain in **X → Options**.
- **Connect machines.** Compatible pipes, cables and machines can exchange items, fluids and Forge Energy. Items that cannot be represented locally stay sealed until they reach a compatible version.
- **Interact across boundaries.** Pick up dropped items, use blocks and interact with mobs on the other side. Mobs keep running in their original version when they leave their zone.
- **Build on moving structures (experimental).** With Sable 2.0.6 on 1.21.1, a moving structure can carry blocks from both versions.

### Before you play

- Finish pending transfers and return borrowed inventories before closing both clients to update. This release cannot resume unfinished operations from another build.
- **Creating a zone permanently clears selected layers outside the destination’s build height.** Moving a whole column to 1.12.2 from either of the other versions clears Y −64 to −1 and 256 to 319. Run `/epoch_nexus mapping preview` before selecting the zone to review the loss first.
- Releasing all zones can leave independent blocks in their original version. Keep both clients connected while using those blocks.

[Installation and controls](README.md#english) · [Native library and local data](SECURITY.md#english)

---

<a id="简体中文"></a>

## 简体中文

在 Windows x64 上，从下表中**任选两个版本**，即可共用一个未向局域网开放的单人主世界。任一端都可以主持存档，两端均须安装 `0.2.0-beta.1`。

| Minecraft | 加载器 | Java |
| --- | --- | --- |
| 1.12.2 | Forge 14.23.5.2860 | 8 |
| 1.20.1 | Forge 47.4.0+（47.x） | 17 |
| 1.21.1 | NeoForge 21.1.234+（21.1.x） | 21 |

### 本版功能

- **跨版本建造**　整列时区、三维区域和独立方块可以混用。在背包里切到另一版本，使用对应的物品和创造栏，无需预先划区就能放置方块。
- **选择玩家和地形版本**　跨过时区边界可自动切换玩家版本，也可以点击背包右侧的标签原地切换。按 **X → 设置** 可选择由哪个版本生成新地形。
- **跨版本物流**　兼容的管道、线缆和机器可以传输物品、流体和 Forge 能量（FE）。本地无法表示的物品会暂时封存，回到可识别的版本后还原。
- **跨界交互**　可以隔着边界拾取掉落物、使用方块，也可以与另一端的生物互动。生物走出时区后仍由原版本运行。
- **移动结构（实验性）**　在 1.21.1 上安装 Sable 2.0.6 后，同一个移动结构可以承载两个版本的方块。

### 游玩前须知

- 更新前请完成正在进行的迁移和转运，归还借用的背包，再退出两个客户端。本版无法接续其他构建中未完成的操作。
- **创建时区会永久清空选区内超出目标建造高度的部分。** 从 1.20.1 或 1.21.1 把整列迁往 1.12.2 时，清空范围为 Y −64 至 −1 和 256 至 319。要先核对损失，请在划区前运行 `/epoch_nexus mapping preview`。
- 释放全部时区后，仍可能有独立方块留在原版本运行。使用这些方块时，请保持两端在线。

[安装与操作](README.md#简体中文) · [原生库与本地数据](SECURITY.md#简体中文)

---

[Previous release notes · 历史发行说明](https://github.com/Nobodiiiii/Epoch-Nexus/blob/b48ad13bdf12427aed1c56c1299ac11330802da2/CHANGELOG.md)

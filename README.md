# Epoch Nexus `0.1.0-beta.1`

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

## English

Epoch Nexus lets you play **Minecraft 1.18.2** and **1.20.1** in the same single-player Overworld. An **Epoch Zone** is a part of that world that runs in the other version. Both Forge clients run on your computer. When you cross a zone boundary, rendering and control switch seamlessly between them.

- Developed by **Nobodiiiii** · [PolyForm Shield 1.0.0](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES)
- **Mod ID / Namespace / Command Root:** `epoch_nexus`
- **Docs:** [Changelog](CHANGELOG.md) · [Security, Privacy & Native Disclosure](SECURITY.md)

### For Players

#### Requirements & Installation

Windows x64 and Java 17. Create two separate Forge profiles on the same PC under the same OS user account, and place only the matching JAR into each profile's `mods` folder:

| Minecraft | Forge | Release JAR |
| --- | --- | --- |
| 1.18.2 | 40.3.12+ (40.x) | `epoch_nexus-1.18.2-0.1.0-beta.1.jar` |
| 1.20.1 | 47.4.0+ (47.x) | `epoch_nexus-1.20.1-0.1.0-beta.1.jar` |

> Back up your entire world (including its `nexus/` folder) after exiting both clients before trying the beta.

#### Quick Start

1. Launch both Forge instances. Either version can host.
2. Open a private single-player Overworld (not open to LAN) on the host, and leave the other instance on its title screen.
3. Pick an Epoch Zone Tuner from the Creative Tools tab or use one of these shapeless recipes.
   - **Epoch Zone Tuner (Area)** — Craft a compass with an amethyst shard. Right-click two opposite corners to mark a 3D region, then right-click again to pick a version. Hold `Ctrl` to target air, use `Ctrl + Scroll` to adjust the distance or move a face, and press `Shift + Right-Click` to clear the selection.
   - **Epoch Zone Tuner (Chunk)** — Craft a compass with Nether quartz. Right-click to select the entire chunk column you’re standing in.
4. Choose the other instance and click **Confirm**. Press **X** to check progress while the zone is created. Once you see the confirmation, you can cross the boundary.
5. Right-click an existing zone with either tuner to release it. Press **X** (`/epoch_nexus gui`) to open **Epoch Zones** and manage connections, zone borders, chunk columns, and stored items.

#### Good to Know

- **Zone limits** — Zones cannot overlap and can cover up to 64 chunk columns in total. If you added columns through the chunk map, release them before using the **Epoch Zone Tuner (Area)** to create a 3D zone.
- **Controls & Display:** Use matching movement keybinds on both profiles for smooth handoffs. `F11` (or Fullscreen in Video Settings) uses Windows borderless fullscreen and syncs across instances.
- **Saves & Profiles:** Always exit both clients before copying or moving a world; keep the entire world folder together (guest saves live under `nexus/`). Keep `nexus/instance.json` when moving a profile, or omit it when cloning an independent profile (duplicate identities cannot run simultaneously).
- **Commands:** `/epoch_nexus gui`, `/epoch_nexus status`, `/epoch_nexus stored`, `/epoch_nexus zone add|remove|list|status|border|unlock`.
- **Native Bridge & Local IPC:** Pairs instances over local loopback (`127.0.0.1`) and bundles a Win64 native library for GPU frame sharing and window handoff. See [SECURITY.md](SECURITY.md).

### For Developers

#### Prerequisites

- Windows x64, JDK 17, Python 3.11+
- CMake + Ninja with MSVC & Windows SDK (or Clang + LLD)
- Local Gradle 8.14.3 offline dependency cache

#### Build, Test & Audit

```powershell
./scripts/build_gpu_bridge.ps1 -Java17Home <JDK17>
./scripts/build.ps1 -Offline -WithTests -WithGpuTests -Java17Home <JDK17> -GradleUserHome <GradleCache>
./scripts/test_gpu_bridge.ps1 -Java17Home <JDK17>
./scripts/audit_jars.ps1 -Python <Python3.11+>
```

- **Artifacts:** Forge JARs are written to `build/releases/`; the standalone Win64 bridge package is written to `build/native/gpu-bridge/package/`.
- **Local Install:** If using the repository's `.minecraft` profiles, exit both instances and run [install.cmd](install.cmd).
- **Port Override:** Default loopback relay is `127.0.0.1:49310` (override with `-Dnexus.hubPort=<port>`).
- [Isolated Epoch Zone test](scripts/real-zone-test/README.md)

---

<a id="简体中文"></a>

## 简体中文

Epoch Nexus 让你在同一个单人主世界里体验 **Minecraft 1.18.2** 和 **1.20.1**。你可以划出一片由另一版本运行的区域，称为**时区**。两个 Forge 客户端在本机并行运行，跨过时区边界，画面与控制权就会无缝切换。

- 由 **Nobodiiiii** 开发 · [PolyForm Shield 1.0.0 许可证](LICENSE) · [第三方声明](THIRD_PARTY_NOTICES)
- **模组 ID / 命名空间 / 命令根：** `epoch_nexus`
- **相关文档：** [更新日志](CHANGELOG.md) · [安全、隐私与原生库披露](SECURITY.md)

### 玩家指南

#### 环境与安装

需 Windows x64 与 Java 17。在同一台电脑、同一系统账户下准备两个独立的 Forge 实例，各自仅放入对应版本的 JAR 到 `mods` 目录：

| Minecraft | Forge | 发行包 |
| --- | --- | --- |
| 1.18.2 | 40.3.12+ (40.x) | `epoch_nexus-1.18.2-0.1.0-beta.1.jar` |
| 1.20.1 | 47.4.0+ (47.x) | `epoch_nexus-1.20.1-0.1.0-beta.1.jar` |

> 体验测试版前，请先退出两个实例并完整备份世界文件夹（含 `nexus/` 子目录）。

#### 快速上手

1. 启动两个 Forge 实例，任一版本均可作为主端。
2. 主端进入**未开放局域网**的单人主世界，另一实例留在主菜单。
3. 从创造模式工具栏取出时区调谐器，或按以下配方无序合成。
   - **时区调谐器（区域）** 用指南针和紫水晶碎片合成。右键选定两个对角点框出三维区域，再次右键选择版本。按住 `Ctrl` 可在空中选点，用 `Ctrl + 滚轮` 调整距离或推拉选中面，用 `Shift + 右键` 清空选区。
   - **时区调谐器（区块）** 用指南针和下界石英合成。右键即可选中脚下的整个区块列。
4. 选中目标实例并点击「确定」。时区会在后台创建，按 **X** 可查看进度，收到完成提示后即可跨界。
5. 手持任一时区调谐器，右键已有时区可将其释放。按 **X**（`/epoch_nexus gui`）打开「时区管理」，可管理连接、边界线、区块列与封存物品。

#### 实用说明

- **时区限制**　时区之间不能重叠，合计最多覆盖 64 个区块列。若已通过区块地图添加区块列，请先释放这些区块列，再用「时区调谐器（区域）」创建三维时区。
- **操作与显示：** 建议两端保持相同的移动键位。按 `F11`（或开启全屏）将使用 Windows 无边框全屏并在两端同步。
- **存档与实例迁移：** 移动或备份世界前须先退出两个实例，并保留整个世界文件夹（客端存档位于 `nexus/` 内）。移动实例时请保留 `nexus/instance.json`；复制独立新实例时请排除该文件（相同身份的实例不可同时运行）。
- **常用命令：** `/epoch_nexus gui`、`/epoch_nexus status`、`/epoch_nexus stored`、`/epoch_nexus zone add|remove|list|status|border|unlock`。
- **原生桥与本地通信：** 仅通过本机回环（`127.0.0.1`）通信，并内嵌 Win64 原生库用于跨进程 GPU 共享与窗口交接，详见 [SECURITY.md](SECURITY.md)。

### 开发者指南

#### 构建依赖

- Windows x64、JDK 17、Python 3.11+
- CMake + Ninja，配合 MSVC 与 Windows SDK（或 Clang + LLD）
- 本地 Gradle 8.14.3 离线依赖缓存

#### 构建、测试与审计

```powershell
./scripts/build_gpu_bridge.ps1 -Java17Home <JDK17>
./scripts/build.ps1 -Offline -WithTests -WithGpuTests -Java17Home <JDK17> -GradleUserHome <GradleCache>
./scripts/test_gpu_bridge.ps1 -Java17Home <JDK17>
./scripts/audit_jars.ps1 -Python <Python3.11+>
```

- **构建产物：** Forge 发行包输出至 `build/releases/`；独立 Win64 原生包输出至 `build/native/gpu-bridge/package/`。
- **本地安装：** 若使用仓库内的 `.minecraft` 实例，退出两个客户端后运行 [install.cmd](install.cmd)。
- **端口配置：** 默认本机中继地址为 `127.0.0.1:49310`（可通过 `-Dnexus.hubPort=<端口>` 修改）。
- [时区隔离实机测试](scripts/real-zone-test/README.md)

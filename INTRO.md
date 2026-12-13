# Epoch Nexus

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

Play multiple Minecraft versions in one single-player world, switching versions seamlessly as you cross a boundary.

Epoch Nexus pairs two local game clients on your PC. Each side runs its own version natively, composites frames across the boundary, and hands off control as you step in and out of a zone. This approach bypasses the near-impossible challenge of building a cross-version code translation layer.

#### Highlights

- **Flexible zones:** Claim full chunk columns with the **Chunk Tuner** or mark 3D boxes with the **Area Tuner**, and release them back to the Overworld anytime.
- **Native on both sides:** Each version runs in its own client, preserving native blocks, entities, rendering, audio, and version-specific mods within its zone.
- **Seamless crossing:** Cross-boundary frames are composited live on the GPU; stepping across automatically hands off focus, movement, and borderless fullscreen (`F11`).
- **Simple management:** Press **X** (`/epoch_nexus gui`) to manage connections, zone borders, chunk columns, and stored items.

#### How to Use

1. Install the matching mod JAR into two separate profiles and **launch both game instances manually**.
2. Open a private single-player Overworld in one instance and leave the other on its **title screen**.
3. Use a **Tuner** (or press **X**) to select an area, click the other instance, and confirm—once ready, just walk across.

#### Version Support

| Minecraft | Loader                | Status      |
| --------- | --------------------- | ----------- |
| 1.18.2    | Forge 40.3.12+ (40.x) | Supported   |
| 1.20.1    | Forge 47.4.0+ (47.x)  | Supported   |
| 1.7.10    | TBD                   | Coming soon |
| 1.12.2    | TBD                   | Coming soon |
| 1.16.5    | TBD                   | Coming soon |
| 1.21.1    | TBD                   | Coming soon |
| 26.1      | TBD                   | Coming soon |

#### Requirements & Notes

- **Windows x64** and **Java 17**, with two separate profiles under the same OS account.
- **Private single-player Overworld only** (not open to LAN). Always back up your entire world folder before trying the beta.
- Uses local loopback communication (`127.0.0.1`) and bundles a Win64 native bridge for GPU frame sharing and window handoff (no telemetry or remote downloads; see [SECURITY.md](https://github.com/Nobodiiiii/Epoch-Nexus/blob/main/SECURITY.md)).

---

<a id="简体中文"></a>

让多个 Minecraft 版本在同一张单人存档中共存，跨过边界即可实时切换版本与画面。

模组会连接你在本机同时启动的两个独立游戏客户端，两端各自原生加载对应版本，在边界处实时拼接画面；当你走入或走出时区时，控制权会自动切换到对应版本。这种方式直接绕过了几乎不可能实现的跨版本代码转译层。

#### 核心特性

- **自由划定时区**：用**区块调谐器**按整块区块列划区，或用**区域调谐器**框选三维范围，随时可将时区释放迁回主世界。
- **双端原生运行**：两端由各自的客户端原生驱动，保留对应版本的方块、实体、渲染、空间音效以及各版本专属模组。
- **无缝跨界体验**：通过本机 GPU 共享实时拼接双端画面，跨界时自动交接窗口焦点与移动状态，并内置同步的 Windows 无边框全屏（`F11`）。
- **便捷管理面板**：按 **X**（或 `/epoch_nexus gui`）即可管理双端连接、边界线显示、区块列与封存物品。

#### 使用方式

1. 为两个独立实例分别安装对应版本的模组，并**手动启动两个游戏客户端**。
2. 在其中一个实例进入单人主世界，另一实例停留在**主菜单**。
3. 用**调谐器**（或按 **X**）划定范围，点选另一实例并确认；创建完成后直接走入即可跨界。

#### 版本支持

| Minecraft | 加载器                | 状态     |
| --------- | --------------------- | -------- |
| 1.18.2    | Forge 40.3.12+ (40.x) | 已支持   |
| 1.20.1    | Forge 47.4.0+ (47.x)  | 已支持   |
| 1.7.10    | 待定                  | 即将支持 |
| 1.12.2    | 待定                  | 即将支持 |
| 1.16.5    | 待定                  | 即将支持 |
| 1.21.1    | 待定                  | 即将支持 |
| 26.1      | 待定                  | 即将支持 |

#### 环境要求与说明

- 需 **Windows x64** 与 **Java 17**，在同一台电脑和系统账户下准备两个独立实例。
- 仅支持**未开放局域网的单人主世界**；体验测试版前请退出双端并完整备份世界文件夹。
- 仅通过本机回环地址（`127.0.0.1`）通信，并内嵌 Win64 原生桥用于 GPU 画面共享与窗口交接（无遥测与远程下载，详见 [SECURITY.md](https://github.com/Nobodiiiii/Epoch-Nexus/blob/main/SECURITY.md)）。

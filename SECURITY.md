# Epoch Nexus Security, Privacy & Native Bridge Disclosure

**Version:** `0.1.0-beta.1` · **Targets:** Forge 1.18.2 & 1.20.1 (Windows x64) · **Mod ID:** `epoch_nexus`

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

## English

### Overview & Core Guarantees

Epoch Nexus coordinates two player-launched Forge clients on the same computer inside a private single-player Overworld (`clientSideOnly=true`). One client runs the main world and the other runs its **Epoch Zones**.

- **No network telemetry:** No analytics, automatic crash uploads, remote code/binary downloads, or access to Minecraft login credentials.
- **Loopback only:** All inter-client traffic stays on IPv4 loopback (`127.0.0.1:49310` by default; configurable via `-Dnexus.hubPort`).

### Security Model & Trust Boundary

- **Trust boundary:** The local OS user account. Both JVMs run with your user privileges and may write to the same world; only use trusted profiles and mods. Loopback payloads are unencrypted.
- **Mutual authentication:** The coordinator creates a random 32-byte bootstrap secret at `%LOCALAPPDATA%\Nexus\relay-<port>.key` (removed on normal shutdown; **never share**). Peers prove possession via HMAC-SHA-256 over fresh challenges and process identities before registering.
- **Session lease & save checks:** Each confirmed zone derives a per-session 256-bit lease key bound to PID, process creation time, and process UUID. Before migration, the guest verifies access to the target world binding and zone directory. An explicit disconnect or voluntary guest exit pauses auto-reconnect for that session.
- **Launcher sandboxes:** Both profiles must access the same local relay key, and the guest must access the host's world/zone folder. Sandboxed launchers (e.g., Modrinth App) are unverified and may block pairing or save access.
- **Reporting vulnerabilities:** Use the repository host's private security reporting channel. Include the mod/Forge versions and minimal reproduction steps; never attach relay keys, full saves, account data, or unredacted logs.

### Windows Native Bridge

Both Forge JARs bundle the exact same Win64 DLL to exchange GPU textures/sync handles (OpenGL/Direct3D interop, preferring EXT then same-adapter WGL) and coordinate window alignment and focus between the two clients.

| Item | Value (local `0.1.0-beta.1` build — re-verify per release) |
| --- | --- |
| Bundled paths | `META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll`, `manifest.json` |
| Format / Size | AMD64 PE32+ DLL (ABI 1, 20 exports), 29,696 bytes, unsigned |
| SHA-256 | `b283ef200bea1f0aac9422cd6599020a1142fc7c84b4f705de58a0cb1a0eb5f4` |
| Static imports | `kernel32.dll`, `msvcrt.dll`, `opengl32.dll`, `user32.dll` |
| Runtime System32 loads | `opengl32.dll`, `dxgi.dll`, `d3d11.dll` |

- **Loading & audit controls:** Loaded asynchronously only after an authenticated frame channel opens. [GpuBridgeLoader](src/modern/java/com/nobodiiiii/nexus/gpu/GpuBridgeLoader.java) checks size, SHA-256, and PE headers before caching to `<profile>/nexus/native/<sha256>/` with no fallback download. [audit_jars.py](scripts/audit_jars.py) enforces byte-identical DLLs, forbids extra DLLs/EXEs/nested JARs/JNA/modified GLFW, and restricts `System.load` to `GpuBridgeLoader` and JNI declarations to [NativeGpuBridge](src/modern/java/com/nobodiiiii/nexus/gpu/NativeGpuBridge.java).
- **Win32 API scope:**
  - `OpenProcess` (limited handle-duplication/query/sync mask), `GetProcessTimes`, `DuplicateHandle`: validate the paired process and transfer GPU/sync handles.
  - `GetWindowThreadProcessId`, `ShowWindow`, `SetWindowPos`, `AllowSetForegroundWindow`, `SetForegroundWindow`: verify window ownership, align/hide/restore the background window, and transfer focus on crossing.
  - `MapVirtualKeyW`, `GetKeyState`: reconcile held movement keys against matching profile keybinds while in the foreground.
  - **Not present:** No global keyboard hook, process launcher, or remote memory writer. (Windows borderless fullscreen is implemented in Java Forge hooks and also applies outside zone sessions.)
- **Review entry points:** [C++ source](native/gpu_bridge/src) · [Public ABI](native/gpu_bridge/include/nexus_gpu_bridge.h) · [RelayAuth](src/shared/java/com/nobodiiiii/nexus/runtime/RelayAuth.java) · [ZoneAccess](src/shared/java/com/nobodiiiii/nexus/runtime/ZoneAccess.java) · [PE & JAR audit](scripts/audit_jars.py)

### Privacy & Local Data

- **Exchanged over loopback:** Process/profile IDs, save paths and zone metadata, world/inventory/entity/camera/audio sync, GPU and window handles, and active cross-zone screen inputs (bounded in-memory queues; no keystroke history is stored, though text submitted into an in-game UI may be saved by the game).
- **Local files:**

| Path | Purpose & Retention |
| --- | --- |
| `%LOCALAPPDATA%\Nexus\relay-<port>.key` | Temporary 32-byte loopback bootstrap secret; deleted on normal shutdown (**never share**). |
| `%LOCALAPPDATA%\Nexus\instances.lock` | Byte-range lock preventing duplicate profile identities from running concurrently (stores no paths). |
| `<profile>/nexus/` | `instance.json` (random profile UUID & version), `native/<sha256>/` (verified DLL cache), and `control/status.json` (local diagnostics). |
| `<main-world>/nexus/` | World bindings, authority journal, and guest saves under `column-zones/` and `box-zones/`. |

- **Data control:** Release zones in-game before removing the mod, exit both clients before backing up or clearing caches, and redact paths, player IDs, and session details before sharing logs.

---

<a id="简体中文"></a>

## 简体中文

### 概述与核心承诺

Epoch Nexus 在单人主世界（`clientSideOnly=true`）内协调玩家在本机启动的两个 Forge 客户端。主端运行主区，客端运行**时区**。

- **无远程联网行为：** 不含统计遥测、自动崩溃上报、远程代码/二进制下载，不访问 Minecraft 登录凭据。
- **仅限本机回环：** 所有双端通信仅走 IPv4 回环地址（默认 `127.0.0.1:49310`，可通过 `-Dnexus.hubPort` 修改）。

### 安全模型与信任边界

- **信任边界：** 当前本地操作系统用户账户。两个 JVM 均以你的用户权限运行并可读写同一世界，请仅搭配可信实例与模组使用。回环载荷未加密。
- **双向认证：** 主端在 `%LOCALAPPDATA%\Nexus\relay-<port>.key` 生成 32 字节随机启动密钥（正常停止时删除，**切勿分享**）。双方须先基于随机挑战、进程身份与 HMAC-SHA-256 完成双向验证，才能注册实例信息。
- **会话租约与存档校验：** 每次确认时区都会派生独立的 256 位会话租约密钥，并绑定 PID、进程创建时间与进程 UUID。迁移前客端会校验目标存档绑定与目录权限；主动断开或客端主动退出后，本次主端会话暂停自动重连。
- **启动器沙箱：** 两端须能访问同一本地密钥目录，客端还须访问主世界绑定与时区目录。尚未验证 Modrinth App 等沙箱启动器的兼容性，权限受限时可能导致配对或读写失败。
- **安全漏洞反馈：** 请通过代码托管平台的私密安全通道报告，附模组与 Forge 版本及最小复现步骤；切勿提交密钥文件、完整存档、账号信息或未脱敏日志。

### Windows 原生桥

两版 Forge JAR 内嵌完全一致的 Win64 DLL，用于在双客户端之间共享 GPU 纹理与同步句柄（OpenGL/Direct3D 互操作，优先 EXT，其次同卡 WGL），并协调窗口对齐与焦点交接。

| 项目 | 详情（本地 `0.1.0-beta.1` 构建，发布时请重新核验） |
| --- | --- |
| 内嵌路径 | `META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll`、`manifest.json` |
| 格式 / 大小 | AMD64 PE32+ DLL（ABI 1，20 个导出符号），29,696 字节，未签名 |
| SHA-256 | `b283ef200bea1f0aac9422cd6599020a1142fc7c84b4f705de58a0cb1a0eb5f4` |
| 静态导入 DLL | `kernel32.dll`、`msvcrt.dll`、`opengl32.dll`、`user32.dll` |
| 运行时加载（System32） | `opengl32.dll`、`dxgi.dll`、`d3d11.dll` |

- **加载与审计约束：** 仅在已认证的帧控制连接建立后异步加载。[GpuBridgeLoader](src/modern/java/com/nobodiiiii/nexus/gpu/GpuBridgeLoader.java) 会校验文件大小、SHA-256 与 PE 头，再缓存至 `<profile>/nexus/native/<sha256>/`，无任何远程回退下载。[audit_jars.py](scripts/audit_jars.py) 强制双端 DLL 字节一致，禁止多余 DLL/EXE/嵌套 JAR/JNA/修改版 GLFW，且仅允许 `GpuBridgeLoader` 调用 `System.load`、仅允许 [NativeGpuBridge](src/modern/java/com/nobodiiiii/nexus/gpu/NativeGpuBridge.java) 声明 JNI 方法。
- **Win32 API 用途：**
  - `OpenProcess`（仅限句柄复制、有限查询与同步权限）、`GetProcessTimes`、`DuplicateHandle`：核验配对进程并传递 GPU/同步句柄。
  - `GetWindowThreadProcessId`、`ShowWindow`、`SetWindowPos`、`AllowSetForegroundWindow`、`SetForegroundWindow`：核验窗口归属、对齐/隐藏/恢复后台窗口，并在跨界时交接前台焦点。
  - `MapVirtualKeyW`、`GetKeyState`：在前台同步按住的移动键状态，并与两端对应键位绑定比对。
  - **明确不包含：** 无全局键盘钩子、无进程启动器、无远程内存写入。（Windows 无边框全屏由 Java 侧 Forge 钩子实现，且在时区会话外同样生效。）
- **代码审查入口：** [C++ 源码](native/gpu_bridge/src) · [公共 ABI](native/gpu_bridge/include/nexus_gpu_bridge.h) · [RelayAuth](src/shared/java/com/nobodiiiii/nexus/runtime/RelayAuth.java) · [ZoneAccess](src/shared/java/com/nobodiiiii/nexus/runtime/ZoneAccess.java) · [PE 与 JAR 审计](scripts/audit_jars.py)

### 隐私与本地数据

- **本机回环交换的数据：** 进程与实例标识、存档路径与时区元数据、世界/背包/实体/相机/音频同步数据、GPU 与窗口句柄，以及跨界打开对侧界面时的实时输入（仅内存有界队列，不记录按键历史；提交到游戏界面的文本可能被游戏本身写入存档）。
- **本地存储文件：**

| 路径 | 用途与保留策略 |
| --- | --- |
| `%LOCALAPPDATA%\Nexus\relay-<port>.key` | 32 字节临时回环认证密钥，正常关闭时删除（**切勿分享**）。 |
| `%LOCALAPPDATA%\Nexus\instances.lock` | 字节区间并发锁，防止相同实例身份同时启动（不写入路径信息）。 |
| `<profile>/nexus/` | `instance.json`（随机实例 UUID 与版本）、`native/<sha256>/`（已校验 DLL 缓存）、`control/status.json`（本地诊断状态）。 |
| `<main-world>/nexus/` | 主世界绑定、权威日志，以及 `column-zones/` 与 `box-zones/` 下的客端存档。 |

- **数据管理：** 卸载模组前请在游戏内释放时区；备份或清理缓存前先退出两个客户端；提交问题报告时请脱敏路径、玩家标识与会话详情。

# Epoch Nexus Security, Privacy & Native Bridge Disclosure

`0.2.0-beta.1` · Windows x64 · 1.20.1 Forge, 1.21.1 NeoForge, 1.12.2 Forge · `epoch_nexus`

[English](#english) | [简体中文](#简体中文)

---

<a id="english"></a>

## English

### Overview & Core Guarantees

Epoch Nexus coordinates two player-launched clients on the same computer in a private single-player Overworld. One client runs the main world and the other runs its **Epoch Zones**.

- **No network telemetry:** No analytics, automatic crash uploads, remote code/binary downloads, or access to Minecraft login credentials.
- **Local communication** — Network connections use IPv4 loopback (`127.0.0.1:49310` by default, configurable via `-Dnexus.hubPort`). The clients share GPU resources and can use separate unnamed memory mappings for frame coordination, chunk generation and native calls.

The [archived runtime preparation tool](scripts/legacy_runtime.py) is separate from active builds. It can download pinned dependencies, verify their hashes, and provision frozen launcher profiles. The active installer only updates the selected Nexus artifacts.

### Security Model & Trust Boundary

- **Trust boundary:** The local OS user account. Both JVMs run with your user privileges and may write to the same world; only use trusted profiles and mods. Loopback payloads are unencrypted.
- **Mutual authentication:** The coordinator creates a random 32-byte bootstrap secret at `%LOCALAPPDATA%\Nexus\relay-<port>.key` (removed on normal shutdown; **never share**). Peers prove possession via HMAC-SHA-256 over fresh challenges and process identities before registering.
- **Session lease & save checks:** Each confirmed zone derives a per-session 256-bit lease key bound to PID, process creation time, and process UUID. Before migration, the guest verifies access to the target world binding and zone directory. An explicit disconnect or voluntary guest exit pauses auto-reconnect for that session.
- **Native pair synchronization** uses separate authenticated, bounded streams for projection, public terrain, capability windows and mount control. The relay selects the peer and binds the world and lease. An address alone grants no write access. Live decisions stay in memory through socket replacement. Normal save or close coordinates both native servers.
- **Launcher sandboxes:** Both profiles must access the same local relay key, and the guest must access the host's world/zone folder. Sandboxed launchers (e.g., Modrinth App) are unverified and may block pairing or save access.
- **Reporting vulnerabilities:** Use the repository host's private security reporting channel. Include the mod and loader versions and minimal reproduction steps; never attach relay keys, full saves, account data, or unredacted logs.

### Windows Native Bridge

All three release JARs bundle the same Win64 DLL. It coordinates shared memory, window alignment and focus between the two clients. It also exchanges GPU textures and synchronization handles through OpenGL/Direct3D interop, preferring EXT followed by same-adapter WGL.

| Item | `0.2.0-beta.1` release |
| --- | --- |
| Bundled paths | `META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll`, `manifest.json` |
| Format / Size | AMD64 PE32+ DLL (ABI 2, 20 exports), 43,008 bytes, unsigned |
| SHA-256 | `bb8cb2cdcbb19e57e519db92c1ece7a6e384a97c1a4cd91a6380d52aca10baba` |
| Static imports | `advapi32.dll`, `kernel32.dll`, `msvcrt.dll`, `opengl32.dll`, `user32.dll` |
| Runtime System32 loads | `opengl32.dll`, `dxgi.dll`, `d3d11.dll` |

- **Loading and audit** — With sessions enabled, [1.20.1 and 1.21.1](src/modern/java/com/nobodiiiii/nexus/Nexus.java) and [1.12.2](src/legacy/java/com/nobodiiiii/nexus/LegacyRuntime.java) attempt to load the bridge during client initialization, before pairing. If the bridge is unavailable, 1.12.2 logs the failure, disables pairing and refuses to open worlds with active mounts. [GpuBridgeLoader](src/graphics/java/com/nobodiiiii/nexus/gpu/GpuBridgeLoader.java) checks size, SHA-256, and PE headers before caching to `<profile>/nexus/native/<sha256>/` with no fallback download. [audit_jars.py](scripts/audit_jars.py) enforces byte-identical DLLs, forbids extra DLLs/EXEs/nested JARs/JNA/modified GLFW, and restricts `System.load` to `GpuBridgeLoader` and JNI declarations to [NativeGpuBridge](src/graphics/java/com/nobodiiiii/nexus/gpu/NativeGpuBridge.java).
- **Win32 API scope:**
  - `OpenProcess` (limited handle-duplication/query/sync mask), `GetProcessTimes`, `DuplicateHandle`: validate the paired process and transfer GPU/sync handles.
  - `CreateFileMappingW`, `MapViewOfFile`, `CreateEventW` and `SetEvent` provide a 4 KiB unnamed mapping and four unnamed events per negotiated frame connection. This mapping holds camera and motion samples, sample IDs and scene metadata. The host sends camera samples over loopback until the peer confirms import.
  - Separate unnamed mappings can hold [chunk occupancy and generation claims](src/shared/java/com/nobodiiiii/nexus/box/TerrainOccupancy.java) and carry [native calls and replies](src/shared/java/com/nobodiiiii/nexus/runtime/CapabilityMemory.java). The call channel negotiates shared memory or loopback TCP when it connects. Shared memory provides a 2 MiB queue in each direction, with a 1 MiB limit per message.
  - On the legacy adapters, `OpenProcessToken`, `GetTokenInformation` and `EqualSid` verify that the peer runs under the same Windows account. The JNI check returns a boolean. During a synchronous SDL dispatch, the bridge binds the current GL window to its owner thread. It checks the PID and `GetCurrentThreadId` before use and releases the binding on return. `GetWindowLongW` reads the style and extended style of the calling OpenGL window. `SetWindowLongW` changes only its border and popup style bits.
  - `GetWindowThreadProcessId`, `ShowWindow`, `SetWindowPos`, `AllowSetForegroundWindow`, `SetForegroundWindow`: verify window ownership, align/hide/restore the background window, and transfer focus on crossing.
  - `MapVirtualKeyW`, `GetKeyState`: reconcile held movement keys against matching profile keybinds while in the foreground.
  - **Not present:** No global keyboard hook, process launcher, or remote memory writer. Borderless fullscreen can also be used outside zone sessions.
- **Review entry points:** [C++ source](native/gpu_bridge/src) · [Public ABI](native/gpu_bridge/include/nexus_gpu_bridge.h) · [RelayAuth](src/shared/java/com/nobodiiiii/nexus/runtime/RelayAuth.java) · [ZoneAccess](src/shared/java/com/nobodiiiii/nexus/runtime/ZoneAccess.java) · [PE & JAR audit](scripts/audit_jars.py)

### Privacy & Local Data

The [appearance channel](src/render/java/com/nobodiiiii/nexus/bridge/VisualExchange.java) uses a separate authenticated loopback connection tied to the active world grant. The consumer requests visual data by block state or cache key and keeps received assets in memory. No filesystem paths travel on this channel. Only the identity lock and temporary pairing credential use the per-user Nexus directory.

The [read-only terrain stream](src/shared/java/com/nobodiiiii/nexus/terrain/TerrainWire.java) uses a separate authenticated loopback connection bound to the active world grant. It carries section addresses, public block names, supported vanilla properties, collision boxes, water or lava levels, lighting, movement flags, per-face capability bits, and temporary entity IDs and bounding boxes for rendering and aiming. Each direction queues at most 16 messages. A physical frame is limited to 512 KiB, with at most two frames per message. The stream carries no block entity NBT, entity saves or machine commands. Its cache lives in the local JVM heap. GPU sharing continues to carry rendered frames.

[Resource previews](src/shared/java/com/nobodiiiii/nexus/box/WorldResources.java) batch up to 32 public item, fluid or energy queries. Items and fluids can carry their public metadata. Exact simulations and transfers use a [direction window](src/shared/java/com/nobodiiiii/nexus/runtime/DirectionWindow.java) on the owner's server thread. A modification must match the lease, layout revision, space, provider generation, face, kind, resource and operation ID. A lost result can be queried independently of terrain and simulation traffic.

[Mount control](src/shared/java/com/nobodiiiii/nexus/box/MountRecords.java) carries typed records including player inventory, native region batches and ownership receipts. The host checks each new cell against empty positions approved for the current inventory loan. A guest can release only its own claims and cannot supply a filesystem path. Only the host handles the private original data under `box-zones/<zone>/home/<part>.local`. The host publishes the save cut after both native receipts. Crashes, hostile mods inside an authenticated JVM and private state changes hidden by a provider are outside this guarantee.

- **Exchanged over loopback:** Process/profile IDs, save paths and zone metadata, world/inventory/entity/camera/audio sync, GPU and window handles, and active cross-zone screen inputs (bounded in-memory queues; no keystroke history is stored, though text submitted into an in-game UI may be saved by the game).
- **Local files:**

| Path | Purpose & Retention |
| --- | --- |
| `%LOCALAPPDATA%\Nexus\relay-<port>.key` | Temporary 32-byte loopback bootstrap secret; deleted on normal shutdown (**never share**). |
| `%LOCALAPPDATA%\Nexus\instances.lock` | Byte-range lock preventing duplicate profile identities from running concurrently (stores no paths). |
| `<profile>/config/epoch_nexus/features.json` | Optional feature switches. The loader supplies the game directory. Paired clients must agree on shared settings. |
| `<profile>/nexus/cache/item-icons/` | The producer stores icon references, names (including custom names), icons and static item geometry. The mesh budget is 256 MiB. |
| `<profile>/nexus/cache/appearances/<instance UUID>/` | The producer stores native block models, PNG textures and animation metadata. |
| `<profile>/nexus/` | `instance.json` (random profile UUID & version), `native/<sha256>/` (verified DLL cache), and `control/status.json` (local diagnostics). |
| `<profile>/nexus/control/status.json` | Local observations include the Git revision, source and JAR hashes, protocols, active hook evidence, performance counters and the last resolved moving space UUID. World and instance identifiers may appear in status data. Review before sharing. |
| `<main-world>/nexus/` | World bindings, the legacy column journal, native ownership metadata under `box-zones/` and version-local native worlds under `owners/`. |

- **Data control:** Release zones in-game before removing the mod, exit both clients before backing up or clearing caches, and redact paths, player IDs, and session details before sharing logs.

---

<a id="简体中文"></a>

## 简体中文

### 概述与核心承诺

Epoch Nexus 在未向局域网开放的单人主世界内协调玩家在本机启动的两个客户端。主端运行主区，客端运行**时区**。

- **无远程联网行为：** 不含统计遥测、自动崩溃上报、远程代码/二进制下载，不访问 Minecraft 登录凭据。
- **本机通信**　网络连接仅走 IPv4 回环地址（默认 `127.0.0.1:49310`，可通过 `-Dnexus.hubPort` 修改）。两端共享 GPU 资源，还可以通过独立的匿名共享内存协调画面、区块生成和原生调用。

[历史环境准备工具](scripts/legacy_runtime.py)可以下载依赖、检查摘要、配置冻结版本的启动环境。活跃版本构建不调用该工具，当前安装器只更新选中的 Nexus 产物。

### 安全模型与信任边界

- **信任边界：** 当前本地操作系统用户账户。两个 JVM 均以你的用户权限运行并可读写同一世界，请仅搭配可信实例与模组使用。回环载荷未加密。
- **双向认证：** 主端在 `%LOCALAPPDATA%\Nexus\relay-<port>.key` 生成 32 字节随机启动密钥（正常停止时删除，**切勿分享**）。双方须先基于随机挑战、进程身份与 HMAC-SHA-256 完成双向验证，才能注册实例信息。
- **会话租约与存档校验：** 每次确认时区都会派生独立的 256 位会话租约密钥，并绑定 PID、进程创建时间与进程 UUID。迁移前客端会校验目标存档绑定与目录权限；主动断开或客端主动退出后，本次主端会话暂停自动重连。
- **双端同步**　投影、公开地形、能力窗口和挂载控制分别使用双向认证且有容量上限的本机通道。坐标本身不授予写权。当前连接中断时保留原挂载的内存决定，正常保存或关闭由双端共同确认。
- **启动器沙箱：** 两端须能访问同一本地密钥目录，客端还须访问主世界绑定与时区目录。尚未验证 Modrinth App 等沙箱启动器的兼容性，权限受限时可能导致配对或读写失败。
- **安全漏洞反馈：** 请通过代码托管平台的私密安全通道报告，附模组与加载器版本及最小复现步骤；切勿提交密钥文件、完整存档、账号信息或未脱敏日志。

### Windows 原生桥

三个发行包内嵌同一份 Win64 DLL，负责在两个客户端之间协调共享内存、窗口对齐和焦点交接。GPU 纹理与同步句柄通过 OpenGL/Direct3D 互操作共享，优先使用 EXT，其次使用同卡 WGL。

| 项目 | `0.2.0-beta.1` 发行包 |
| --- | --- |
| 内嵌路径 | `META-INF/nexus-native/windows-x86_64/nexus_gpu_bridge.dll`、`manifest.json` |
| 格式 / 大小 | AMD64 PE32+ DLL（ABI 2，20 个导出符号），43,008 字节，未签名 |
| SHA-256 | `bb8cb2cdcbb19e57e519db92c1ece7a6e384a97c1a4cd91a6380d52aca10baba` |
| 静态导入 DLL | `advapi32.dll`、 `kernel32.dll`、`msvcrt.dll`、`opengl32.dll`、`user32.dll` |
| 运行时加载（System32） | `opengl32.dll`、`dxgi.dll`、`d3d11.dll` |

- **加载与审计**　启用会话后，[1.20.1 和 1.21.1](src/modern/java/com/nobodiiiii/nexus/Nexus.java) 以及 [1.12.2](src/legacy/java/com/nobodiiiii/nexus/LegacyRuntime.java) 均在客户端初始化期间、配对前尝试加载原生桥。1.12.2 还会通过原生桥核对进程身份。无法加载时，1.12.2 会记录原因、停用配对，并拒绝打开仍有活动挂载的存档。[GpuBridgeLoader](src/graphics/java/com/nobodiiiii/nexus/gpu/GpuBridgeLoader.java) 会校验文件大小、SHA-256 与 PE 头，再缓存至 `<profile>/nexus/native/<sha256>/`，无任何远程回退下载。[audit_jars.py](scripts/audit_jars.py) 强制双端 DLL 字节一致，禁止多余 DLL/EXE/嵌套 JAR/JNA/修改版 GLFW，且仅允许 `GpuBridgeLoader` 调用 `System.load`、仅允许 [NativeGpuBridge](src/graphics/java/com/nobodiiiii/nexus/gpu/NativeGpuBridge.java) 声明 JNI 方法。
- **Win32 API 用途：**
  - `OpenProcess`（仅限句柄复制、有限查询与同步权限）、`GetProcessTimes`、`DuplicateHandle`：核验配对进程并传递 GPU/同步句柄。
  - `CreateFileMappingW`、`MapViewOfFile`、`CreateEventW` 和 `SetEvent` 为每条协商成功的帧连接提供一块 4 KiB 匿名共享内存和四个无名事件。这块内存保存相机与移动样本、样本编号和场景元数据。对端确认导入前，主端继续通过回环连接发送相机样本。
  - 两端还可通过独立的匿名共享内存记录[区块占用与生成归属](src/shared/java/com/nobodiiiii/nexus/box/TerrainOccupancy.java)，以及传递[原生调用和回执](src/shared/java/com/nobodiiiii/nexus/runtime/CapabilityMemory.java)。调用通道在建立连接时协商使用共享内存或本机回环 TCP。共享内存每个方向有一条 2 MiB 队列，单条消息上限为 1 MiB。
  - 旧版使用 `OpenProcessToken`、`GetTokenInformation` 和 `EqualSid` 核对两端 Windows 用户，JNI 只返回是否匹配。SDL 窗口由独立线程创建时，原生桥仅在同步调用期间将当前 GL 窗口委托给该窗口的所属线程，核对进程和 `GetCurrentThreadId`，返回后立即清除委托。`GetWindowLongW` 读取当前 OpenGL 上下文所属窗口的样式和扩展样式。`SetWindowLongW` 仅调整该窗口的边框和弹出窗口样式位。
  - `GetWindowThreadProcessId`、`ShowWindow`、`SetWindowPos`、`AllowSetForegroundWindow`、`SetForegroundWindow`：核验窗口归属、对齐/隐藏/恢复后台窗口，并在跨界时交接前台焦点。
  - `MapVirtualKeyW`、`GetKeyState`：在前台同步按住的移动键状态，并与两端对应键位绑定比对。
  - **明确不包含：** 无全局键盘钩子、无进程启动器、无远程内存写入。无边框全屏在时区会话外同样生效。
- **代码审查入口：** [C++ 源码](native/gpu_bridge/src) · [公共 ABI](native/gpu_bridge/include/nexus_gpu_bridge.h) · [RelayAuth](src/shared/java/com/nobodiiiii/nexus/runtime/RelayAuth.java) · [ZoneAccess](src/shared/java/com/nobodiiiii/nexus/runtime/ZoneAccess.java) · [PE 与 JAR 审计](scripts/audit_jars.py)

### 隐私与本地数据

[外观通道](src/render/java/com/nobodiiiii/nexus/bridge/VisualExchange.java)使用绑定当前世界授权的独立本机认证连接。接收端按方块状态或外观键请求显示数据，在内存里缓存结果。通道不传文件路径。用户级 Nexus 目录仅用于身份锁与临时配对密钥。

[只读地形通道](src/shared/java/com/nobodiiiii/nexus/terrain/TerrainWire.java)使用独立的本机回环连接，沿用当前世界授权和双向认证。传输内容包括区段地址、公开方块注册名、可表示的原版状态属性、碰撞箱、水或熔岩液位、光照、通行标志、各面的通用能力标记，以及用于取景和瞄准的临时实体编号与包围盒。每个方向最多排队 16 条消息，每条消息最多包含两个 512 KiB 物理帧。通道不传递方块实体 NBT、生物存档或机器命令。地形缓存保存在各自的 JVM 堆内，画面继续使用 GPU 共享。

[资源预览](src/shared/java/com/nobodiiiii/nexus/box/WorldResources.java)每批最多 32 项，可携带物品或流体的公开附加数据。精确模拟和实际转运通过[方向窗口](src/shared/java/com/nobodiiiii/nexus/runtime/DirectionWindow.java)在所属端服务器线程执行。实际修改核对挂载代次、归属修订、空间、提供者代次、能力面、资源类别、资源身份和操作号。结果丢失后可以在独立通道按原编号核实。

[挂载控制](src/shared/java/com/nobodiiiii/nexus/box/MountRecords.java)传送限定类型的玩家背包、地形批次及归属回执。主端逐格核对本次背包交接批准的空位。客端只能释放自己拥有的单格，不能指定文件路径。主端独自处理 `box-zones/<zone>/home/<part>.local` 的私有封存内容。主端收到两个原生保存回执后提交本次修订。异常退出、已认证 JVM 内的恶意模组、提供者隐藏的私有副作用不在这项保证内。

- **本机回环交换的数据：** 进程与实例标识、存档路径与时区元数据、世界/背包/实体/相机/音频同步数据、GPU 与窗口句柄，以及跨界打开对侧界面时的实时输入（仅内存有界队列，不记录按键历史；提交到游戏界面的文本可能被游戏本身写入存档）。
- **本地存储文件：**

| 路径 | 用途与保留策略 |
| --- | --- |
| `%LOCALAPPDATA%\Nexus\relay-<port>.key` | 32 字节临时回环认证密钥，正常关闭时删除（**切勿分享**）。 |
| `%LOCALAPPDATA%\Nexus\instances.lock` | 字节区间并发锁，防止相同实例身份同时启动（不写入路径信息）。 |
| `<实例>/config/epoch_nexus/features.json` | 可选功能开关。加载器提供实例目录，双方互通开关必须一致。 |
| `<实例>/nexus/cache/item-icons/` | 来源端保存外观索引、名称（含自定义名称）、图标和静态物品模型。模型缓存预算为 256 MiB。 |
| `<实例>/nexus/cache/appearances/<实例 UUID>/` | 来源端保存原生方块模型、PNG 纹理和动画元数据。 |
| `<profile>/nexus/` | `instance.json`（随机实例 UUID 与版本）、`native/<sha256>/`（已校验 DLL 缓存）、`control/status.json`（本地诊断状态）。 |
| `<profile>/nexus/control/status.json` | 本地观测包含 Git 提交、源码与 JAR 摘要、协议、挂接执行情况、性能计数和最近解析的移动空间 UUID。状态文件可能包含世界或实例标识，分享前请检查。 |
| `<main-world>/nexus/` | 主世界绑定、旧列模式日志、`box-zones/` 内的原生归属数据，以及 `owners/` 内的各版本原生世界。 |

- **数据管理：** 卸载模组前请在游戏内释放时区；备份或清理缓存前先退出两个客户端；提交问题报告时请脱敏路径、玩家标识与会话详情。

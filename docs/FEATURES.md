# Nexus 功能开关

1.20.1 Forge、1.21.1 NeoForge 和 1.12.2 Forge 各自读取实例游戏目录下的 `config/epoch_nexus/features.json`。游戏目录由加载器提供。需要自定义时，在两端分别创建或编辑该文件，确保参与配对的互通开关一致。修改后请**保存退出并重启两端游戏进程**。退回标题界面不会重新装载字节码。

[完整默认配置](../examples/features.json) 列出所有字段。文件不存在或省略某项时沿用原来的行为。使用 UTF-8 JSON，字段名区分大小写，每组一个对象。布尔值使用 `true` 和 `false`，不要加引号。未知项、重名项、空分组和非法模式会导致启动报错。顶层使用 `enabled`，组内使用同名字段。上级关闭后，重新启用仍会沿用子项选择。

## 两个常用设置

只关跨版本实体右键，同时保留攻击、碰撞和拾取，可以只写下列内容。

```json
{
  "entity": {
    "rightClick": false
  }
}
```

两端都不把异端实体当成可互动目标，连实体间碰撞、推挤和隔界拾取也关掉，可以这样写。

```json
{
  "entity": {
    "enabled": false
  }
}
```

第一种设置仍会检查实体是否挡在方块前面。如果所属端发现玩家先点到实体，这次右键会取消，避免误操作后方方块。第二种设置下，异端实体不再参与这类选取。两种设置都保留本端原生行为、异端实体画面、方块地形支撑和移动结构碰撞。

## 配置项与联动

除 `diagnostics` 外，表中每个组都支持 `enabled`。同组的联动项只要有一项关闭，对应能力就会停用。配对时核对双方实际启用的互通能力，配置不一致时拒绝连接。

| 组 | 分项 | 作用及限制 |
|---|---|---|
| 顶层 | `enabled` | 全局关闭后不启动互通会话，保留注册表身份和存档归属检查。 |
| `session` | `inventoryConnect`、`reconnect`、`waitForZones` | 背包按需建立连接、主动重连、进入主世界前等待存档绑定的时区就绪。等待默认关闭。控制玩家的一端可在「设置」中修改主端下次进入的等待选项，主端重启后恢复配置值。关闭本组会停用依赖会话的跨端功能。 |
| `zones` | `area`、`column`、`workAir`、`workMaterials` | 三维区域、整列、空位工作范围、含材料工作范围。只限制新增，不改现有布局。 |
| `migration` | `customRules`、`biomes` | 关闭规则包时使用内置映射。迁移和群系继承共用批次，关闭任一项会停用依赖它们的新划区。已有迁移、必要迁回和高度损失复核照常处理。已有规则绑定发生变化时仍需按[映射说明](MAPPING.md)核对。 |
| `handoff` | `autoSwitch`、`manualSwitch`、`prewarm` | 越界自动交接、背包右侧标签原地切换、交接落点预热。自动交接开启时仍可在会话内临时关闭。实际落点校验和画面准备不能跳过。 |
| `entity` | `query`、`collision` | 范围和玩家查询与硬碰撞联动。依赖候选的感知、弹体命中、效果、推挤和受击随之停用。借包点击独立控制。 |
| `entity` | `push`、`damage` | 跨端实体推挤与速度作用、经引用发起的伤害与回调。只关伤害仍可能命中。 |
| `entity` | `attack`、`rightClick` | 玩家直接左键攻击、主副手右键交互，按所属端复核后的真实目标判断。 |
| `block` | `mine`、`rightClick`、`heldUse` | 挖掘独立。右键与长按共用原生使用周期，两者联动。 |
| `item` | `resume`、`placement`、`autoConnect` | 物品续调依赖方块使用。关闭续调会一并关闭跨端新占格及现代版使用时建连。放置按实际写入判定，覆盖多格放置。 |
| `drops` | `transfer`、`pickup` | 普通掉落物自然过界、隔界代拾。后者还受实体总开关控制。已完成移交后同端原生拾取不受影响。 |
| `ui` | `container`、`useScreen`、`legacyInventory` | 容器和非容器界面联动。任一关闭时，同时关掉可能打开界面的跨端玩家点击、使用、挖掘、拾取和借版背包。旧式整列的远程背包和快捷栏可另关。 |
| `ports` | `item`、`fluid`、`energy` | 分别控制物品、流体、FE 的新跨端查询、模拟和收发。已有余量保留取回及结算通路。 |
| `environment` | `time`、`weather`、`difficulty`、`defaultMode`、`rules` | 日时、天气、难度及锁定、世界默认模式、共同游戏规则。周期规则跟随 `rules`。不改玩家个人模式和本地计划刻时钟。 |
| `space` | `zones`、`transfer`、`placement`、`interaction` | 结构内新划区、跨端搬运、新占格和交互。另受相应普通功能开关约束。只控制 Nexus 对 Sable 的接入。 |
| `space` | `contact`、`terrainCollision`、`models` | 结构接触、刚体与地形碰撞、混合材料可见性共同决定能否启用移动空间。关闭任一项会关闭整组，含混合空间归属的存档需恢复配置才能打开。 |
| `render` | `sync`、`border`、`outline` | 同步初值可选 `strict` 或 `smooth`。边界线初值可选 `auto`、`on` 或 `off`。选框可单独关，保留命中校验。 |
| `render` | `entities`、`blockEntities`、`particles` | 双端原生合成要求完整的图层和遮挡关系。任一关闭都会停用双端会话，避免对不可见目标操作。 |
| `appearance` | `icons`、`names`、`models` | 封存物品来源图标、名称和静态模型。保留物品身份、数量、封存数据和基本占位显示。 |
| `feedback` | `sound`、`levelEvent`、`cracks`、`useHud` | 额外接收声音和世界事件、挖掘裂纹、长按时的扩展 HUD。关闭补发不取消本端原生效果。 |
| `audio` | `listener`、`deduplicate` | 关闭听点跟随时联动关闭观察端声音。关闭背景去重可能听到重叠的音乐、环境或天气声。 |
| `window` | `borderless`、`follow`、`viewOptions`、`heldKeys` | 无边框接管、跟随窗口、视角偏好和移动按键继承。跟随依赖无边框。焦点与唯一输入权始终校验。 |
| `management` | `panel`、`hotkey`、`commands`、`areaTuner`、`chunkTuner` | 管理面板、快捷键、命令、两种调谐器。关闭面板也会关闭快捷键。若关闭全部操作入口，需重启恢复入口后才能主动管理。 |
| `diagnostics` | `details`、`fullscreenProbe`、`debugChat` | 全屏黑帧采样默认关闭。关闭详细计数、时间线和计时会同时禁用采样和聊天调试。允许后仍需在「时区管理 → 设置」开启聊天调试。「日志等级」默认警告，独立于聊天开关，控制 Nexus 日志和聊天摘要，不影响计数。保留运行心跳、错误、版本、挂接和归属记录。 |
| `world` | `state`、`fluid`、`shape`、`hardness`、`signal`、`analog`、`light`、`write`、`destroy`、`collision`、`raycast` | 基础地形、原生读写、信号、比较器、亮度、碰撞及射线没有通用的“禁用”返回值。这些开关联动整个双端会话，避免把不可用伪装成空气、零值或成功。 |

## 关闭与恢复

启动配置控制专用变换、事件注册和新工作。多项功能共用的挂接只要还有使用方就保留。比如实体互动关闭后，异端画面需要漫游范围，地形射线和移动结构还要核对身份与布局时效。此时不再交换用于互动的完整实体状态。跨端方向窗口还承载方块和实体调用，停用物流不会切断它。

如需停用整个会话或移动空间，请在原配置下先结清交接和借包、取回转运余量、释放不再需要的区域并正常保存退出。停用不会把异端内容自动迁回本端。若存档归属检查拒绝打开，恢复原配置并重启即可。不要删除存档内的挂载标记。

配置生效后，运行中的实例在本地状态镜像中记录 `runtime.featureFile` 和 `runtime.featureProfile`。后者用于核对两端协商的开关组合。是否实际执行仍需结合原生挂接和对应操作判断。

## 全屏交接诊断

启用 `diagnostics.details` 时，`python scripts/diagnose.py` 会按实例列出最近的窗口交接记录。先核对进程、构建、`epoch` 和采样时间 `atMs`。每个阶段只保留最近一次记录，快速往返时各阶段可能属于不同交接。

- `zoneWindowStyleEnter`、`zoneWindowStyleHandoff`、`zoneWindowStyleExit` 记录应用无边框、接管和恢复时的 Win32 样式。现代版在 GLFW 完成相应样式操作后检查，旧版直接由原生桥调整。全屏时检查 `after` 中的 `popup=false`，`topmost` 仅供观察。未改变样式也可核验通过。若启动时尚未加载原生桥，退出时可能缺少初始样式供对照。
- `zoneWindowArrival` 记录窗口库的模式和是否执行全屏重显。`zoneFullscreenFocusMs` 和 `zoneFullscreenSwapMs` 分别记录前台激活与重显调用耗时。这些记录无需启用 GPU 采样。

仅在排查黑屏时，给需要采样的实例设置 `diagnostics.fullscreenProbe` 为 `true`，保留 `diagnostics.details` 为 `true`，重启该实例后生效。此项无需双方一致。省略或关闭时不创建 GPU 采样器，也不记录以下专项数据。无边框样式修正和全屏重显始终独立于此开关。

- `zoneFullscreenBeforeFocus` 在接收端首次准备交换画面时采样，`zoneFullscreenAtFocus` 在取得焦点后、重显交换前采样。`zoneFullscreenFollow0/250/1000/2000` 在经过相应毫秒数后采样下一次正常提交，实际时间以 `atMs` 为准。
- GPU 统计含非零 RGB 像素的 8×8 区域数。`tiles` 是总数，`sourceLit` 来自接管画面的颜色纹理，`backLit` 来自前台窗口的后缓冲。被遮挡的窗口像素可能不可读，因此后台只查源纹理。查询结果异步返回，不保存图像。缺失或 `unavailable` 不能按零计。4K 采样临时占用约 32 MiB 显存，`zoneFullscreenSwapMs` 包含 `zoneFullscreenProbeMs` 记录的采样提交开销。
- `zoneBackgroundDraw` 和 `zoneWaitDraw` 记录黑底后台提示和等待提示的绘制及当时焦点。绘制、交换返回和实际显示需分别核对。非零计数只排除对应采样全黑，判断呈现路径切换还需要同一时段的系统呈现记录。

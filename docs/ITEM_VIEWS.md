# 跨版本物品视图

同一件物品经过背包、掉落物和漏斗时，共用原始身份。每个实例按自己的注册表生成原生栈或封存栈。只有持有物品的实例能修改它，界面、预览和模拟不会取得写权。

例如，1.20.1 的漏斗持有仅在 1.21.1 注册的零件。漏斗交出一个封存栈，1.21.1 的容器收到一个原生零件。反向提取时，1.20.1 得到同一种封存栈。容器的槽位、方向、过滤规则和实际接收数量始终由其所属实例决定。

## 三个独立判断

| 问题 | 规则 |
| --- | --- |
| 两个栈是否表示同种物品 | [ItemIdentity](../src/shared/java/com/nobodiiiii/nexus/bridge/ItemIdentity.java) 比较原始注册名与规范化后的完整单位数据。复合标签的键序和引号不同仍可等价。耐久、数值类型、列表顺序、数组类型、组件移除和私有来源标记保留差异。 |
| 本版能否无损持有 | [PortableItem](../src/shared/java/com/nobodiiiii/nexus/bridge/PortableItem.java) 将数量、槽位、外观提示和堆叠上限与单位数据分开。无法原生表示时使用封存栈。生成后重新读取并核对原物品和数量。封存内容没有第二份可变数量，拆分后使用外层实时数量。 |
| 本版能否执行原物品的行为 | [ItemView](../src/shared/java/com/nobodiiiii/nexus/bridge/ItemView.java) 区分原生与封存两种结果。只有原生视图能执行原物品的配方、装备、放置等逻辑。封存物品可由愿意接收它的普通库存保管。不能证明数据完整时拒绝交接。 |

物品 ID 相同仍须通过本版编解码检查。旧版数值变体由所属注册表解释。需要原版本的私有数据保留来源，1.21.1 的组件补丁保留移除记录，无法持久化的组件会阻止交接。方块迁移规则不会顺带替换物品。跨版本也不复制机器逻辑或私有网络。

## 各入口的职责

- [ModernItems](../src/modern/java/com/nobodiiiii/nexus/ModernItems.java) 和 [LegacyItems](../src/legacy/java/com/nobodiiiii/nexus/LegacyItems.java) 连接原生栈与共享视图。玩家跨界、借用背包、末影箱、快捷栏和普通掉落物按各自的生命周期调用同一套投影。容器仍须验证槽位、原生容量及装载后的内容。
- [Resource](../src/shared/java/com/nobodiiiii/nexus/box/BoundaryTransferLedger.java) 仅携带一件无槽位物品的描述和独立的转运数量。查询、保管余额和[实际扣款核对](../src/shared/java/com/nobodiiiii/nexus/box/ObservedTransfer.java) 按单位匹配。操作编号复用仍须匹配完整请求。批量接口可以报告超过一组的数量，传输不会将它截成一个 NBT 字节。
- [CapabilitySession](../src/shared/java/com/nobodiiiii/nexus/box/CapabilitySession.java) 在原生写入前核对两端表示能力和堆叠上限。无过滤的提取先模拟得到身份，再由所属端执行。无法保真的栈、超出接口编码预算的数据和不相容的上限不会作为合法写入放行。
- 原生漏斗在补货前还会比较本地标签。封存标签的外观引用仅由原始单位数据生成。来源实例的图标键单独传递，[显示缓存](../src/render/java/com/nobodiiiii/nexus/ItemSources.java) 在绘制时关联图标与模型。更换来源、待加载或丢失图片都不会改变新栈的堆叠标签。外观摘要不参与物品身份或写权校验。

## 升级和验证

两端同步升级至中继协议 20、区域协议 16、渲染管线 13。旧版不能混连。先用升级前的构建完成在途操作、取回保管余量并正常退出。旧转运和挂载回执不会自动迁移。新封存标签使用稳定外观引用，并记录非默认堆叠上限。旧封存栈在能够校验原始内容时仍可还原，原有标签与新标签不同的栈可能需要经所属版本还原后再合并。原生区域清单、地形迁移页和映射规则格式未改变。

运行 [scripts/build.ps1](../scripts/build.ps1) 时加上 `-Mode Full` 即可执行离屏检查。无需启动游戏或提供世界存档。

- [PortableItemTest](../src/test/java/com/nobodiiiii/nexus/bridge/PortableItemTest.java) 验证类型、嵌套数据、超长载荷分片、拆分、视图和畸形封存。[BoxWireTest](../src/test/java/com/nobodiiiii/nexus/box/BoxWireTest.java) 核对请求、回执、预留、保存重读与部分结算。
- [NativeItemFixture](../src/audit/terrain/java/com/nobodiiiii/nexus/NativeItemFixture.java) 在三个原生注册表之间互读物品回执，核对六个方向的库存与物流投影。
- [HopperViewAudit](../src/audit/modern/java/com/nobodiiiii/nexus/box/HopperViewAudit.java) 用独立 JVM 连接 [1.20.1 Forge 漏斗回调](../forge120/src/audit/java/com/nobodiiiii/nexus/box/HopperClient.java)和 [1.21.1 NeoForge 九槽物品处理器](../neoforge1211/src/audit/java/com/nobodiiiii/nexus/box/HopperOwner.java)。五种原生物品覆盖 28 个场景，包括组件补丁、堆叠上限、耐久、空槽、补货、合并及拒收。成功只写一次，拒收不写。这里没有执行游戏刻或启动客户端。

## 置物台问题的历史复核

此前，物流把封存栈外层的注册名当作物品身份。收到它的实例还原出原物品，回读时却拿原物品和封存物品的注册名比较，导致两个方向都在写入前被拒绝。即使空槽可以接收，Forge 漏斗向非空槽补货前还要比较本地完整标签，变化的图标键也曾阻止这一步。

在常规审计之外，另用 1.18.2 Forge 漏斗回调与本机 1.20.1 Create 6.0.8 的 `DepotItemHandler`、`DepotBehaviour` 做了离屏复核。测试注册表将 `create:iron_sheet` 注册为普通物品，输入使用原有封存格式，声音由测试环境接管。铁板、铁锭、樱花原木、石头的八次送入和取出均只写入一次。四次置物台已占用时的额外投放均未扣货。该复核没有启动完整模组环境、执行世界刻或加载实际存档。

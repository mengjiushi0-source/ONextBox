# 流体云外观调校（透明度 / 模糊 / 通知高光跟随媒体）接入说明

> 对应需求：设置页「启用外观调节 · 不透明度与模糊」+「通知高光跟随媒体」
> 状态：**已落盘，未编译验证**（本机无 JDK 21 / SDK 37，按项目约定走 GitHub Actions）
> 参考实现：`C17锁屏流体云优化 1.1.3` —— 仅取算法与默认值，代码按 ONextBox 风格重写

---

## 一、重要背景：翻译早已存在，代码才是缺的那半

仓库里已有提交 `0864bf4 chore: add missing fluid appearance translations`，为 **7 个语言包**
（`ja` / `ja-rCN` / `ko` / `ru` / `vi` / `zh-rTW` / `b+yue+Hant`）补了 **11 条** `fluid_appearance_*` 文案，
且用的是**三档**命名（`opacity_island_title` / `opacity_lockscreen_title` / `opacity_immersive_title`）。

但同一时刻 `git show HEAD:.../values/strings.xml` **没有**这些键，`LspConfig`、任何 Hooker 里也**没有**实现。

结论：这是一次**只落了翻译、没落代码**的未完成改动。本次按它既定的三档语义补齐，
Kotlin 侧**不新增翻译**，只在 `values` 与 `values-zh-rCN` 补上缺失的 3 条基础文案（其余 7 个语言包已有）。

---

## 二、改动清单

### 新增（5 个文件）

| 文件 | 作用 |
| :--- | :--- |
| `lsp/FluidCloudAppearanceRules.kt` | 纯逻辑：限位、百分比缩放、alpha 重打包、档位判定、封面取色、缓存 key |
| `lsp/FluidCloudWeakIdentityCache.kt` | 按**对象身份**索引的弱引用缓存（SystemUI 复用 config 并可能重写 equals） |
| `lsp/FluidCloudAppearanceHooker.kt` | 两个 Hook：材质后处理（不透明度 + 模糊）、通知高光跟随媒体；含 `MediaCoverColor` 颜色源 |
| `lsp/FluidCloudTargetResolver.kt` | SystemUI 符号解析：已知名 → DEX 结构扫描，产出摘要日志 |
| `ui/screens/FluidCloudAppearanceSection.kt` | 设置页区块：2 开关 + 3 档不透明度 + 1 模糊强度 |

### 追加（5 个文件）

| 文件 | 改动 |
| :--- | :--- |
| `lsp/LspConfig.kt` | 7 个键、3 档 App 侧读、1 档 Xposed 读（按 `Surface` 分派）、blur 读、3 写 + 1 写、`readXposedInt`、`setSyncedIntPreference` |
| `lsp/LspXposedReads.kt` | 新增 `int(key, defaultValue)` |
| `lsp/SystemUiHookDispatcher.kt` | 新增 `fluidCloudAppearanceHooker` 懒加载 + 一行注册（在 `FluidCloudMaterialHooker.hook` 之���） |
| `ui/screens/FluidCloudFeaturesPage.kt` | 新增一行 `FluidCloudAppearanceSection()`（放在「卡片」分组之后、「播放」分组之前） |
| `res/values/strings.xml`、`res/values-zh-rCN/strings.xml` | 各补 3 条三档不透明度标题（其余 8 条本次已加、7 个语言包已有） |

---

## 三、三档怎么落地（关键设计）

参考模块区分三档，是因为它分别改三个不同的原生 View。ONextBox 走 `ViewBlurManager#requireBlurProxyForView`
这一个入口，因此档位在**每次调用时按参数判定**：

```
requireBlurProxyForView(View view, CardType type, float, BlurMode mode)
   arg0 = View      → 视图类名作为兜底线索
   arg3 = BlurMode  → 首选线索
```

判定顺序（`FluidCloudAppearanceRules.classify`）：

1. `mode` 含 `IMMERSIVE` / `MEDIA` → **IMMERSIVE**（音乐锁屏）
2. `mode` 含 `KEYGUARD` / `LOCK` → **LOCKSCREEN**（锁屏流体云）
3. `view` 类名含 `capsule` → **LOCKSCREEN**
4. `view` 类名含 `immersive` / `media` → **IMMERSIVE**
5. 其余 → **ISLAND**（顶部展开卡片，也是允许更透的那一档）

每次判定结果会**只打印一次**（`ONextBox-FluidTuning` → `Fluid Cloud surface X [mode] -> SURFACE`），
真机上如果某档映射不对，直接看这行日志改表即可，不需要猜。

---

## 三·补、OTA 兼容：目标符号不再写死

参考模块 1.1.4 的教训：OPPO 月更会重排包结构/改名，写死的类名会整批失效。
本模块的 4 个依赖点改由 `FluidCloudTargetResolver` 解析（新增文件）：

| 符号 | Tier 1 已知名 | Tier 3 结构判据 |
| :--- | :--- | :--- |
| `ViewBlurManager` | `…notification.blur.ViewBlurManager` | 声明了 `requireBlurProxyForView` 的类 |
| `NotificationBlurMode` | `…row.material.NotificationBlurMode` | 枚举 / 类名含 `BlurMode` |
| `NotificationPlatFormBlurParamsManager` | 全名 | 声明了四个高光 getter 中任一个的类 |
| `MediaSeedling.updateSeedlings` | 复用 `FluidCloudMediaTargets` | 声明了 `updateSeedlings` 的类 |

Tier 3 的做法：从 ClassLoader 字符串（上溯 4 层）或固定路径找到 SystemUI APK，
读 `classes*.dex` 头部的三张表（字符串/类型/类定义），把 `com.oplus.systemui.*` 类名全拉出来，
再用上表的结构判据挑选——**不看名字也能找到**。

安装后会打一行摘要（只一次）：

```
ONextBox-FluidTuning  Fluid Cloud symbols: blur=ok mode=ok platformBlur=ok seedling=ok
```

任一项 `MISS` 会额外报 `Fluid Cloud symbols unresolved: <名字>`。
**排查顺序：先看这行 → 若全 MISS 且扫描为空，说明 SystemUI APK 路径变了；
若单项 MISS，说明结构判据失配，改谓词而不是加名字。**

> 说明：`disableContentBgColor`（1.1.4 修京东外卖的那个 Bundle 开关）不在本次 9 项范围内，
> 属于独立功能；需要时再单独加。

---

## 四、两个刻意的工程决定

1. **不透明度接在 `requireBlurProxyForView`，不接 `getMixConfig`**
   前者返回 per-view 的 proxy，能调到 `applyBlurConfig()` 触发重绘；后者返回的是被 SystemUI 缓存复用的对象，
   就地改会污染缓存（参考模块为此专门维护"原始值表 + 漂移检测"）。这里每个 proxy 只在**第一次**捕获基准 alpha，
   之后一律从基准重算，所以重复调用是收敛的，不会连乘。
2. **回到 100% 必须能还原**
   `applyOpacityScale` 在 `percent == 100` 时把 alpha 写回基准值，而不是直接 `return false`；
   `anyApplied` 标志保证"从没写过值且两档都是 100%"时走零开销快路径。

模糊同理：`scaledBlurRadius(base, 100) == base`，靠 `target != current` 判定自动还原。

---

## 五、媒体封面色：已接线

`FluidCloudAppearanceHooker.installMediaColorProbe` 直接 hook `MediaSeedling.updateSeedlings`，
在 `proceed()` 之后从 seedling 上探取封面色并写入 `MediaCoverColor`。

两个刻意的选择：

1. **不借 `FluidCloudMediaBlacklistHooker` 的 update hook** —— 那个 Hooker 只在「媒体黑名单」开关打开时
   才 install（`if (saved == null && !FluidCloudMediaSettings.isEnabledXposed()) return`）。
   复用它会导致 “没开黑名单的用户，高光永远不生效”。
2. **按字段名探测，而不是按位置取字段** —— 字段名命中 `color/colour/tint/argb/rgb/accent`
   且类型为 `int` 才采纳，并且要过 `值 != 0 && rgb != 0 && rgb != 0xFFFFFF` 的合理性检查。
   宁可探不到（高光不生效），也绝不用错值给边框染色。

探不到时打一行 **字段清单**，可以直接拿它回来加映射，不用猜：

```
ONextBox-FluidTuning  No cover colour on MediaSeedling; fields=a,b,c,...
```

嵌套 `*MediaData` / `*MediaInfo` 对象会自动下一层探一次（仅一层，防失控）。

---

## 六、参数口径

| 项 | 范围 | 默认 | 说明 |
| :--- | :--- | :--- | :--- |
| 顶部展开卡片不透明度 | 0~100 | **45** | 比其他两档更透，参考模块的固定默认 |
| 锁屏流体云不透明度 | 0~100 | 100 | |
| 音乐锁屏底色不透明度 | 0~100 | 100 | |
| 模糊强度 | 0~300 | 100 | 100% = 系统原值 |
| 通知高光跟随媒体 | 开关 | 关 | 封面饱和度 <0.08 时回退系统白边 |

高光取色：描边 `HSV(h, clamp(s*0.9, 0.38, 0.55), 1.0)`，阴影 `HSV(h, clamp(s*1.25, 0.58, 0.88), 1.0)`。
封面接近灰阶时**放弃上色**——给无色相的封面染边只会得到脏边。

---

## 七、验证清单

1. Actions：`./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease`
2. 首装日志（tag `ONextBox-FluidTuning`）：
   - `Fluid Cloud surface <类名> [<mode>] -> SURFACE` ← **先看这个**，确认三档判定符合预期
   - `Fluid Cloud opacity/blur follow the appearance knobs`
   - `Fluid Cloud notification rim follows the media cover colour (4)` ← 4 为命中方法数上限
   - `Missing ViewBlurManager#requireBlurProxyForView` → 类名变了，需 DexKit 重定位
   - `Fluid Cloud highlight targets missing` → 四个 getter 都没匹配上
3. 真机（Find X9 / PLJ110 / ColorOS 17）：
   - 三档分别拉到 0% 只影响对应视图；回到 100% 必须恢复（不能残留）
   - 模糊 0% 不糊但卡片在；300% 明显过曝
   - 关「启用外观调节」完全恢复原生观感
   - 播放音乐 → 锁屏通知边框随封面变色；暂停保持最后颜色；纯灰封面回退白边

---

## 八、已知不确定项（必须实测）

| # | 项 | 影响 | 兜底 |
| :--- | :--- | :--- | :--- |
| 1 | 三档判定的实际 `BlurMode` / 视图类名 | 档位可能错配（例如两档都判成 ISLAND） | 每次判定打一行日志；改 `classify` 表即可 |
| 2 | `getGradientStrokeLineParams` 等 4 个 getter 的参数形态 | 高光 Hook 可能全落空 | 按 `parameterCount>=1` + `NotificationBlurMode` 参数过滤 |
| 3 | `MixColor` 颜色字段名（`color`/`mColor`/`argb`/`mixColor`/`mMixColor`） | 不透明度静默失效 | 5 个候选名轮询，都不中则跳过 |
| 4 | `setStrokeLineColor` 参数是否 `android.graphics.Color` | 上色失败 | `isInstance` 校验 |
| 5 | `BlurConfig.blurRadius` 字段名与单位 | 模糊不生效 | 字段名 + `0<r≤2000` 有效性校验 |
| 6 | 媒体封面色来源 | 高光跟随媒体失效 | 见第五节，接一行 |

单测说明：`android.graphics.Color` 在 JVM 单测里不可用（未 mock），取色函数只能进 `androidTest`；
纯数值函数（`clamp*` / `scaledBlurRadius` / `scaledAlpha` / `repackAlpha` / `alphaOf` / `tintKey` / `classify`）可加 `app/src/test`。

---

## 九、下一步（未做）

- 遮罩三态 + 自定义遮罩色（`fc_remove_*` / `fc_mask_follow_media` / C2 平滑渐变 + dither）
- 音乐锁屏显示指纹（`ImmersiveFpHook` 五个钩点，逻辑已全还原）
- 底部高光 AGSL（需自写绘制时机）

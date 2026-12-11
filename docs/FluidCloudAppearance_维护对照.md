# 流体云外观调校 维护对照表（C17 1.1.4 ↔ ONextBox）

> 用途：下次 ColorOS 月更导致外观调校失效时，**按本表定位并只改对应一处**，不要从零反编译。
> 基线：C17 `io.github.nicochanyo.c17fpoverlap` **1.1.4**（实装生效版）。
> 记录时间：2026-12-10。

## 0. 先记住这三条

1. **外观参数体系在 1.1.3 → 1.1.4 完全没变**：`FluidCloudHook.java` 两版 SHA256 一致。
   配置 key、默认值、范围全部照旧，不需要跟着 1.1.4 改。
2. **1.1.4 只改了两处**：新增 `PluginCompatResolver.java` + 改 `DynamicIslandHook.java`。
   原因是 ColorOS 17.0.2.301+ 把部分插件 helper 类挪进 `plugins.r8.` 并重混淆。
3. **ONextBox 不照抄混淆名**：一律用「稳定类名 / 简单类名 / 结构」定位，宁可不动也不误配。

## 1. 功能 ↔ 代码对照

| 功能 | C17 1.1.4 出处 | ONextBox 落点 | 失效时优先改这里 |
| :--- | :--- | :--- | :--- |
| 锁屏 / 音乐行不透明度 | `FluidCloudHook.hookMix` → `buildMixForOpacity`（`computeExpectedMixFgColorsForOpacity` 重算两前景色）+ `ensureMixCtors` 重建 mix | `FluidCloudMixBuilder`（逐函数移植）+ `FluidCloudAppearanceHooker.installMixHooks`（`getMixConfig` / `customCardPlatformMixConfig` 返回重建的 mix） | `ensureMixCtors` 里 `com.oplusos.systemui.common.blurability.*` 的类名/构造器签名 |
| 模糊强度（锁屏/音乐） | `FluidCloudHook.applyScaledBlurRadius`（`requireBlurProxyForView`） | 同上，`applyBlurScale` | `blurRadius` 字段名（`FluidCloudAppearanceHooker.applyBlurScale`） |
| 顶部展开卡不透明度 | `DynamicIslandHook.computeDirectBbdColorArgb`（挂 `BackgroundBlurDrawable.setColor`） | `FluidCloudIslandHooker.installColor` | `FluidCloudAppearanceRules.isIslandCardName` 的简单类名集 |
| 顶部展开卡模糊 | `DynamicIslandHook.syncVrmNow` / `setBlurRadius`（`BackgroundBlurDrawable`） | `FluidCloudIslandHooker.installRadius` | 同上 + `mBlurRadius` 字段 |
| 通知高光跟随媒体 | `FluidCloudHook.applyLockNotifHighlightColor` / `hookLockNotifHighlight` | `FluidCloudAppearanceHooker.installHighlightTint` | 4 个 getter 名 + `setStrokeLineColor`/`setShadowColor` |
| 媒体封面色探针 | `MediaSeedling.updateSeedlings` | `FluidCloudAppearanceHooker.installMediaColorProbe` | `MediaSeedling` 类名 + 颜色字段名 |

## 2. 各 hook 依赖的「稳定锚点」

这些都是**未混淆 / AOSP 稳定**的，OPPO 月更一般不动；一旦 MISS，就是它们变了：

| 锚点 | 全名 | 说明 |
| :--- | :--- | :--- |
| 模糊管理 | `com.oplus.systemui.notification.blur.ViewBlurManager`（`requireBlurProxyForView`） | 锁屏/音乐行 material |
| 高光参数 | `com.oplus.systemui.notification.blur.NotificationPlatFormBlurParamsManager` | 4 个 getter |
| 模糊模式 | `com.oplus.systemui.notification.row.material.NotificationBlurMode` | 分类参数 |
| 媒体苗 | `com.oplus.systemui.media.seedling.MediaSeedling`（`updateSeedlings`） | 封面色来源 |
| 岛背景模糊 | `com.android.internal.graphics.drawable.BackgroundBlurDrawable`（`setColor` / `setBlurRadius`） | **AOSP 稳定，岛的真正入口** |
| 岛卡片视图 | 简单类名：`CardView` / `CardContainer` / `CardBackgroundView` / `CardGradientOverlayView` / `InstantContainer` | 1.1.4 resolver tier-1 的稳定名 |
| 旧包前缀 | `com.oplus.systemui.plugins.seedling.card.` / `...seedling.`（排除 `.capsule.`） | 老版本兜底 |

## 3. 日志口径（真机第一眼）

设置里打开外观调校后，日志 tag `ONextBox-FluidTuning`：

- `Fluid Cloud island appearance active on BackgroundBlurDrawable (2)` — 岛 hook 装好（2=color+radius）。
- `Fluid Cloud symbols: blur=ok mode=ok platformBlur=ok seedling=ok` — 主 hook 四个符号齐全；任一 `MISS` 看第 4 节。
- `Fluid Cloud surface X [mode] -> SURFACE` — 分类结果，改 `classify` 依据。
- `Fluid Cloud notification rim follows the media cover colour (4)` — 高光命中 4 个。
- `No cover colour on MediaSeedling; fields=...` — 探针字段全不匹配，拿这行回来加映射。

## 4. 月更失效 SOP（30 分钟）

1. 搜 `ONextBox-FluidTuning`，看哪条 `MISS` / 没有 `island appearance active`。
2. **锁屏/音乐档没了** → 第 2 节前 4 个锚点类名变了，改 `FluidCloudTargetResolver` 里的常量或让 DEX 扫描兜底。
3. **岛档没了**（最常见）→ 先确认 `BackgroundBlurDrawable` 还在；再抓 `isIslandCardName` 用的简单类名是否被 R8 改了
   - 拿到真机 `com.oplus.systemui.plugins.r8.*` 类名后，往 `FluidCloudAppearanceRules.ISLAND_CARD_SIMPLE_NAMES` 加新简单名即可（**只加名，不改结构**）。
   - 或者用本机 jadx 看插件 APK：`D:\AI\Agent\tmp\c17_apk\tools\bin\jadx.bat`。
4. 改完 CI 必须绿；真机装后按第 3 节核对日志。

## 5. 与 C17 的对齐情况

1. **岛降到透明时的底色**：**已严格对齐**。`FluidCloudAppearanceRules.islandColor` 逐条移植了 1.1.4
   `computeDirectBbdColorArgb` 的非自定义分支——RGB 固定为 `0x1A1A1F`，仅随不透明度缩放 alpha
   （`clamp(round(174 × 不透明度/100), 0, 255)`）。

2. **锁屏/音乐不透明度**：**已严格对齐**。`FluidCloudMixBuilder` 逐条移植了 1.1.4 的
   `computeExpectedMixFgColorsForOpacity`（含 `easeAodProgress` 缓动、通道向 `0x3D` 混合、alpha 向 `0x88` 混合）
   与 `buildMixForOpacity`（反射构造 `MixColorWithShader(int,int,int,int)` → `BlurMixSingle/MultiWithShader`，带哈希缓存）。
   仍然是 C17 的 `getMixConfig` / `customCardPlatformMixConfig` seam，返回重建的 mix。

> **全部外观行为与 1.1.4 同源同算法，无已知差异。** 锁屏/音乐走 `FluidCloudMixBuilder`，岛走 `islandColor` + `FluidCloudIslandHooker`，均照 1.1.4 逐条还原。

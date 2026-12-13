# 流体云 C17 移植与固件适配手册（v1）

> 用途：ColorOS 月更后流体云某处样式失效时，30 分钟内定位并修复，不从零反编译。
> 基线：ONextBox `17.0.3.232-CI-a506d853`（commit `a506d85`），真机 ColorOS 17 已验证通过。
> 记录时间：2026-12-13。

## 一、先记住这五条

1. **代码不抄混淆名**。全部按「全限定稳定名 → 简单类名 → DEX 结构」三级兜底定位，宁可不动也不误配。
2. **每个功能都有独立开关**，失效时先确认开关是否还开着，再怀疑固件。
3. **任何 hook 都包在 `runCatching` 里**，装不上就打一行日志退回原生，不会崩 SystemUI。所以「样式没变」通常不是崩溃，是锚点没命中。
4. **`FluidCloudMaterialHooker` 现在只管通知栏面板卡片和普通通知 AOD**。展开卡片、单卡片、小卡片、手电筒已全部交回原生绘制（详见第五节）。
5. **外观调校（透明度/模糊/高光/岛）与材质覆盖是两条独立的线**，互不依赖。修一条不要动另一条。

## 二、分层结构

| 层 | 文件 | 职责 | 改这里会波及 |
| :--- | :--- | :--- | :--- |
| 配置层 | `LspConfig.kt`、`LspXposedReads.kt`、各 `*Settings.kt` | 开关读写，App 侧走 SharedPreferences，SystemUI 侧走 persist prop + settings global | 设置页、搜索索引、恢复默认 |
| 激活层 | `SystemUiHookActivation.install(...)` | 按偏好键集合决定是否安装 hook，支持热重载回放 | 所有 hooker 的生效时机 |
| 解析层 | `FluidCloudTargetResolver.kt` | SystemUI 符号解析，已知名失败后走 DEX 结构扫描，输出 `symbols: ...` 摘要 | 外观调校全部功能 |
| 规则层 | `FluidCloud*Rules.kt` | 纯函数、无反射，可单测 | 只影响对应功能的判定逻辑 |
| 执行层 | `FluidCloud*Hooker.kt` | 反射 + hook 安装 + 绘制后处理 | 对应功能本体 |

## 三、功能清单与失效定位

### 3.1 外观调校（C17 移植主线）

| 功能 | 设置键 | 代码落点 | 关键固件锚点 | 失效表现 |
| :--- | :--- | :--- | :--- | :--- |
| 锁屏/音乐行不透明度 | `systemui_fluid_cloud_opacity_lockscreen` / `_immersive` | `FluidCloudAppearanceHooker` + `FluidCloudMixBuilder` + `FluidCloudLockMixEngine` | `ViewBlurManager.getMixConfig`、`customCardPlatformMixConfig`；`com.oplusos.systemui.common.blurability.MixColorWithShader`、`BlurMixConfig$BlurMixSingleWithShader`/`MultiWithShader` 构造器 | 滑杆无效，卡片仍原生不透明 |
| 模糊强度 | `systemui_fluid_cloud_blur_percent` | 同上 `applyBlurScale` | `ViewBlurManager.requireBlurProxyForView`、proxy 的 `blurRadius` 字段 | 模糊档位无变化 |
| 顶部展开卡不透明度/模糊 | `systemui_fluid_cloud_opacity_island` | `FluidCloudIslandHooker` | `com.android.internal.graphics.drawable.BackgroundBlurDrawable` 的 `setColor`/`setBlurRadius`；简单类名 `CardView`/`CardContainer`/`CardBackgroundView`/`CardGradientOverlayView`/`InstantContainer` | 岛完全不受控（最常见） |
| 通知高光跟随媒体 | `systemui_fluid_cloud_highlight_follows_media` | `FluidCloudAppearanceHooker.installHighlightTint` | `NotificationPlatFormBlurParamsManager` 的 4 个 getter + `setStrokeLineColor`/`setShadowColor`；`MediaSeedling.updateSeedlings` 取封面色 | 描边仍是原生白色 |
| 锁屏遮罩去除 | `systemui_fluid_cloud_remove_lockscreen_mask` | `FluidCloudLockMixEngine` | `NotificationBackgroundViewExtImp` | 遮罩仍在 |
| 通知栏遮罩去除 | `systemui_fluid_cloud_remove_shade_mask` | 同上 | 同上 | 遮罩仍在 |
| 岛遮罩去除 | `systemui_fluid_cloud_remove_island_mask` | `FluidCloudIslandHooker` | 同岛锚点 | 岛底部多一层黑 |

### 3.2 其他 C17 移植功能

| 功能 | 设置键 | 代码落点 | 关键固件锚点 | 失效表现 |
| :--- | :--- | :--- | :--- | :--- |
| 沉浸式指纹 | `systemui_fluid_cloud_immersive_fp` | `FluidCloudFingerprintHooker` | `OplusBiometricAuthController`、`OnScreenFpControl`、`OplusImmersiveTouchHandler`、`OnScreenFingerprintUiMech` | 沉浸态指纹不亮 |
| 胶囊下指纹淡出 | `systemui_fluid_cloud_hide_fp_on_capsule` | `FluidCloudFingerprintHideHooker` | `NotificationCapsuleContainer`、`CapsuleItemView`、`CapsuleConfig`、`LockScreenNotificationExtStateManager`、`OnScreenFingerprintIcon`、`KeyguardFingerprintUtils` | 胶囊出现时指纹图标不淡出 |
| AOD 通知半透明 | `systemui_fluid_cloud_aod_notif_translucent` | `FluidCloudAodTranslucentHooker` | `NotificationPlatFormBlurParamsManager`、`NotificationBlurMode` | AOD 通知仍是实心 |
| 流体云电量 | `systemui_fluid_cloud_battery` | `FluidCloudBatteryHooker` | `com.oplus.systemui.statusbar.pipeline.battery` 包内 | 电量不显示在图标外 |
| 默认浏览器 | `fluid_cloud_default_browser_enabled` | `FluidCloudBrowserHooker` | `com.oplus.textintent.distribution.bean.TextIntent`、`com.heytap.browser` | 点流体云链接不跳浏览器 |
| 媒体黑名单 | `systemui_fluid_cloud_media_blacklist_enabled` / `_packages` | `FluidCloudMediaBlacklistHooker` | `OplusMediaSeedlingController`、`MediaSeedling`、`SeedlingMediaData` | 黑名单应用仍上云 |
| 最近任务保留 | `fluid_cloud_keep_in_recents` | `FluidCloudRecentsHooker` | 胶囊相关容器类 | 上滑后被清掉 |

### 3.3 通知栏面板材质（当前保留范围）

`FluidCloudMaterialHooker` 只在**外观调校开关打开**时安装，作用是把通知栏里的流体云卡片改成走原生通知材质：

| hook | 目标 | 作用 |
| :--- | :--- | :--- |
| `normal:aodColor/aodMask/aodUpdate` | `NormalBgAodColor`、`NormalBgAodWrapper`、`NotificationAodBackgroundChanger` | 普通通知 AOD 保留唤醒态背景色，内容/特效仍走原生渐隐 |
| `panel:aodProgress` | `NotificationDetailColorChanger.changeAodCustomRowColor` | 面板卡片 AOD 同步 |
| `panel:getMixConfig` / `getGradientStrokeLineParams` / `getInnerShadowParams` | `ViewBlurManager`、`NotificationPlatFormBlurParamsManager` | 把 `CUSTOM` 卡片类型换成 `NOTIFICATION` 材质 |
| `panel:getContentBgColor` / `getGradientBgColors` / `gradientFade` | `NotificationBackgroundCustomRowHandler` | 去掉模板自带底色/渐变 |
| `panel:immersiveMix` / `immersiveMask` | `ViewBlurManager.customCardPlatformMixConfig`、`OplusCustomRow.setImmersiveProgress` | 沉浸态保留原生 shader，去掉多余黑遮罩 |
| `panel:preserveMix` | `BlurConfig.setPlatformMixConfig` | 防止原生把暗色 recipe 写回 |
| `panel:draw` / `drawDispatch` / `aodMask` | `NotificationBackgroundViewExtImp.draw`、`ScrimUtil.isBPAnimLevel` | 选择原生通知绘制路径 |
| `style:updateResource/updateRowsBlur/setCurrentMaterialColor` | `ViewBlurManager`、`MaterialColorManager` | 资源/颜色变化时失效缓存 |

## 四、固件锚点稳定性分级

| 级别 | 锚点 | 月更风险 |
| :--- | :--- | :--- |
| 极稳（AOSP） | `com.android.internal.graphics.drawable.BackgroundBlurDrawable`、`android.widget.FrameLayout`、`ExpandableNotificationRow` | 低 |
| 稳定（OPPO 未混淆 SystemUI） | `com.oplus.systemui.notification.blur.ViewBlurManager`、`NotificationPlatFormBlurParamsManager`、`OplusCustomRow`、`NotificationBackgroundViewExtImp`、`MediaSeedling`、`OplusBiometricAuthController` | 中低，但**包路径可能搬家** |
| 易变（插件 APK，会被 R8 重混淆） | `com.oplus.systemui.plugins.seedling.card.ui.view.*`、`plugins.shared.template.page.entity.*` | 高，月更常见失效点 |

**易变区的处理原则**：只用简单类名匹配（`CardView`、`CardBackgroundView`、`CardGradientOverlayView`、`InstantContainer`），不改结构假设；拿到新名字就往简单名集合里加一条，不做大改。

## 五、已移除：统一卡片材质（不要加回来）

2026-12-13 按需求整条移除，原因：该功能在 C17 上对开片卡片/小卡片不生效，强行接包装器会导致展开卡片丢失不透明底板、透出桌面图标。

移除内容：

- 展开卡片材质覆盖 `FluidCloudExpandedMaterialHooks` / `FluidCloudExpandedMaterialRules`
- 单卡片/小卡片模板覆盖 `FluidCloudTemplateMaterialHooks`
- 手电筒卡片 `FluidCloudFlashlightMaterial`
- 插件 loader 监听 `watchPluginFactory` / `installPlugin` / `installTemplates`
- 开关本体：`KEY_FLUID_CLOUD_MATERIAL`、设置页开关行、搜索索引、9 个语言包文案、恢复默认调用

保留的行为：通知栏面板卡片由外观调校开关驱动，走原生通知材质；展开卡片/小卡片/手电筒回原生绘制。

若将来要做 C17 开片材质统一，必须**先摸清 `by0/j00` 配置 Bundle 键与原生底板的关系**再立项，不能复用旧链路。

## 六、月更后 30 分钟修复 SOP

1. **装机后先抓日志**，tag 分别是：
   - `ONextBox-FluidTuning`：外观调校、岛、指纹、AOD 半透明、锁屏 mix
   - `ONextBox-FluidMaterial`：通知栏面板材质
   - `ONextBox-FluidBattery` / `FluidCloudBrowser` / `FluidCloudMediaBlacklist` / `FluidCloudRecents`：其他小功能
2. **看符号摘要**：`Fluid Cloud symbols: blur=ok mode=ok platformBlur=ok seedling=ok`。哪个 `MISS` 就修哪个锚点。
3. **看岛是否装好**：`Fluid Cloud island appearance active on BackgroundBlurDrawable (2)`。没有这行，先确认 `BackgroundBlurDrawable` 还在，再看简单类名是否被 R8 改。
4. **看面板材质**：有 `Panel Fluid Cloud cards use ordinary notification material` 才算生效；出现 `Native content wrappers absent on this host` 属正常说明（C17 插件结构变了，保留原生）。
5. **改哪里**：
   - 锁屏/音乐失效 → `FluidCloudTargetResolver` 常量，或让 DEX 扫描兜底
   - 岛失效 → `FluidCloudAppearanceRules.ISLAND_CARD_SIMPLE_NAMES` 加简单名
   - 面板材质失效 → `FluidCloudMaterialRules` 的 `CUSTOM`/`NOTIFICATION` 枚举名、`ViewBlurManager$CardType` 字段名
6. **验证链路**：改完推送 main → GitHub Actions 必须绿 → 下载 `ci-latest` 的 release APK → 验签 → `adb install -r -d` → `killall com.android.systemui` → 按第 2 步重新核对日志。

## 七、工具与命令

| 用途 | 位置/命令 |
| :--- | :--- |
| 反编译插件 APK | `D:\AI\Agent\tmp\c17_apk\tools\bin\jadx.bat` |
| adb | `D:\AI\Agent\tools\android-sdk\platform-tools\adb.exe`，设备 `3B15AF013EA00000` |
| 验签 | `D:\AI\Agent\tools\android-sdk\build-tools\37.0.0\apksigner.bat verify --print-certs` |
| 期望签名 | SHA-256 `6519c04ebc539cf1acfbefbc255fbd1ea1939d2f46a0bcb522bf2573e8ba639e` |
| 日志目录 | `/data/adb/lspd/log/modules_*.log`（取最新一个） |
| 本机编译 | 不可用（缺 JDK 21 / SDK 37，且 Gradle 分发下载被墙），一律走 CI |
| 下载产物加速 | GitHub 直连限速严重，用 8 段 Range 并发下载再拼接 |

## 八、相关文档

| 文档 | 内容 |
| :--- | :--- |
| `docs/FluidCloudAppearance_维护对照.md` | 外观调校逐条对照 C17 1.1.4 源码，含算法细节 |
| `docs/FluidCloudAppearance_接入说明.md` | 外观调校的改动清单与文件职责 |
| `docs/COLOROS16_ADAPTATION.md` | C16 时期的适配记录，含被移除功能的原始口径 |

## 九、变更记录

| 日期 | 版本 | 内容 |
| :--- | :--- | :--- |
| 2026-12-13 | v1 | 首版。基线 `a506d85`；记录统一卡片材质整条移除；整理外观调校/指纹/AOD/浏览器/黑名单/最近任务的锚点与修复 SOP |

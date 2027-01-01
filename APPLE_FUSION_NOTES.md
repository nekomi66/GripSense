# GripSense · Apple 设计语言融合说明（v42 融合版）

本工作副本以 `G:\GripSense-LingSeq-Bugfix-source.zip`（灵序 v9 / v10 / v11 bugfix 源码）为基底，
把 `Desktop\GripSense-Apple-Design`（Apple 设计语言重设计原型）中的 **胶囊外观体系** 与 **界面风格** 融合进来；
灵序的全部识别 / 校准 / 换手算法与修复保持原样，未做改动。

> 原始压缩包 `G:\GripSense-2.26.0.zip`、`G:\GripSense-LingSeq-Bugfix-source.zip` 均未修改。

---

## 1. 融合内容

### 1.1 胶囊形态（10 种）

| 枚举 `CapsuleFormStyle` | 名称 | 说明 |
| --- | --- | --- |
| `CLASSIC_BUTTONS` | 经典双键 | 原版 |
| `SWIPE_VERTICAL` | 上下滑动 | 原版 |
| `BUBBLE_SLIM` | 极窄气泡 | 原版 |
| `HORIZONTAL_BAR` | 横向药丸 | 原版 |
| `MINI_FLOATING` | 极简微丸 | 原版 |
| `TRIO` | 三键纵排 | 已接入 |
| `PUCK` | 贴边圆盘 | 134×132dp 半圆盘；头像隐藏、接听键 54dp |
| `RIBBON` | 双段侧条 | 30×196dp；上段系统绿接听、下段系统红拒接；白字竖排；不吃皮肤/材质；接通后回落经典三键 |
| `CARD` | 来电名片 | 236dp 宽；头像 38dp；底部两枚带图标文字的药丸动作键（接听 / 挂断） |
| `WAVE` | 声波律动 | 72dp 宽；7 根 3dp 声波条错相律动（`WaveBarsView`，仅可见且附着窗口时运行） |

### 1.2 材质 / 皮肤 / 按键

- 材质 `CapsuleMaterialMode` 4 档：`SYSTEM_BLUR` / `FROSTED` / `LIQUID` / `SOLID`（纯色：0 噪点、0 流光、0 内发光）。
- 皮肤 `CapsuleSkinPreset` 13 套：原 7 套 + `GRAPHITE` 石墨灰调、`OCEAN` 深海蓝调、`SUNSET` 落日余晖、`LIME` 青柠汽水、`ROSE` 玫瑰暗夜 + `CUSTOM`。
- 按键 `CapsuleButtonStyle` 3 式：`FILL` 实心 / `OUTLINE` 描边 / `SOFT` 柔和（描边与柔和统一压深色衬底，任意皮肤上图标对比度 ≥3:1）。
- 自定义三色：主色 A / 辅色 B / 内发光色（`capsule_custom_color_a/b/glow`，主色 A 兼容旧键 `capsule_custom_tint`）。

### 1.3 外观修饰（原型「尺寸与质感」全部落地）

| 维度 | 枚举 | 取值 |
| --- | --- | --- |
| 尺寸 | `CapsuleSizePreset` | S 0.88 / M 1.00 / L 1.14（主体宽度、内边距、按键、侧条/声波高度同步缩放） |
| 圆角 | `CapsuleCornerStyle` | EDGE 贴边 / ROUND 24dp / PILL 全圆（玻璃、投影轮廓、侧条三处同步） |
| 高光边框 | `CapsuleEdgeStyle` | OFF / STD（0.72dp 渐变描边）/ STRONG（1.5dp + 顶部 1dp 镜面线） |
| 投影 | `CapsuleShadowStyle` | OFF 0dp / STD 6dp / STRONG 14dp；窗口内侧预留 16 / 30dp 避免阴影被裁 |
| 滑入动效 | `CapsuleAnimStyle` | SLIDE 弹簧侧滑 / FADE 淡入 / ZOOM 缩放 / NONE 无（入场、收起、换边一致） |
| 纵向位置 | `CapsulePositionPreset` | MID 居中 / HIGH 偏高（-12dp）/ LOW 偏低（+14dp） |
| 毛玻璃模糊 | `capsule_blur_radius_dp` | 0–30dp 滑块；0 时不加 `FLAG_BLUR_BEHIND` |
| 显示来电信息 | `capsule_show_head` | 关闭后只保留头像与按键（通话名片整块头部隐藏）；上下滑动 / 双段侧条形态下开关置灰并说明 |

### 1.4 其他

- 「横屏时不显示胶囊」：`CallRuntime.showRealSession` 在 `isNewArrival` 且屏幕方向为横屏时静默跳过弹出；已接通面板不受影响。
- 界面风格：`uiStyleName` 默认 `fresh`（Apple 外观），设置中仍可一键切回 `original`。
- 设置页 IA：改造成 **「设置首页（分组入口行）+ 9 个子页」**（对齐原型的 iOS 分组列表与子页导航）：
  来电胶囊 / 识别与传感 / 交互与避让 / 权限与环境自检 / Shizuku 特权增强 / 更新与公告 / 配置存档 / 界面风格 / 关于智感握姿；
  每个入口行带动态摘要（材质 · 形态、模型 · 灵敏度、黑名单数 · 避让状态等），顶部子页栏带「‹ 设置」返回，
  系统返回键 / 再次点按底部「设置」标签会回到设置首页。原首页的「更新与公告」卡已迁入对应子页（首页保留新版本提示横幅）。
- 设计令牌：`values/colors.xml` 与 `values-night/colors.xml` 的 `hm_*` 对齐 Apple HIG 调色板；新增 `capsule_accept` 等 4 个对比度修正色。

---

## 2. 本次新增 / 修改的文件

新增（7 个）

- `app/src/main/java/com/gripsense/caller/overlay/CapsuleExtras.kt`
  修饰枚举（尺寸 / 圆角 / 高光 / 投影 / 动效 / 位置）、`CapsuleMetrics`（宽高与投影预留的唯一计算源）、`RibbonStripView`、`WaveBarsView`
- `app/src/main/res/drawable/bg_btn_accept_outline.xml`、`bg_btn_accept_soft.xml`、`bg_btn_decline_outline.xml`、`bg_btn_decline_soft.xml`
- `app/src/main/res/layout/item_nav_setting.xml`（设置首页分组入口行：标题 + 摘要 + 箭头）
- `APPLE_FUSION_NOTES.md`（本说明）

修改（17 个）

- 胶囊层：`CapsuleView.kt`、`CapsuleSkin.kt`、`CapsuleFormStyle.kt`、`CapsuleAnimator.kt`、`GlassSurfaceDrawable.kt`、`OverlayWindowController.kt`
- 数据：`PrefsRepository.kt`、`ConfigBackupManager.kt`
- 页面：`MainActivity.kt`、`activity_main.xml`
- 运行时：`CallRuntime.kt`、`PermissionHealthChecker.kt`
- 资源：`values/colors.xml`、`values-night/colors.xml`、`bg_btn_accept.xml`、`bg_btn_decline.xml`、`bg_btn_speaker_off.xml`

---

## 3. 关键实现说明

- **宽度唯一来源**：`CapsuleMetrics.bodyWidthPx(context, form, sizePreset, inCall)` 同时被 `CapsuleView.desiredBodyWidthPx` 与
  `OverlayWindowController.bodyWidthPx / bodyWindowWidthPx / windowTotalWidthPx` 使用，窗口与主体不会分叉。
- **投影预留**：`bodyWindowWidthPx = bodyWidth + CapsuleMetrics.shadowInsetPx(...)`；主体仍贴屏幕外侧边，多出的像素留在内侧给阴影。
- **位置偏移**：`currentTargetRatio` 始终保存「握持高度比例」（不含位置偏移），
  `applyTargetRatio` 定位时 `+offsetPx`，反推 `currentTargetRatio` 时 `-offsetPx`；拖拽 `onDragVerticalBy` 同样扣减，避免偏移累加或被学习进热区。
- **动效**：`CapsuleAnimator.animStyle` 由 `OverlayWindowController.bindCapsule` 每次从偏好同步；
  `slideIn / slideOut / switchAroundSide` 都会取消属性动画并复位 `alpha / scale`，避免淡出被打断后残留透明。
- **TRIO 来电态「免提」**：来电时中间键是免提（扬声器图标），点击 → 接听并在接通后自动开一次扬声器
  （`CallRuntime.answerWithSpeakerPending`，仅生效一次；接听失败 / 收尾时清除）。
- **形态无内容时的处理**：`primaryCenterOffsetInView()` 对 `RIBBON` 与来电态 `CARD` 改用主体中心定位，避免使用已隐藏按键的旧坐标。
- **侧条接通回落**：`CapsuleView.bind` 用「渲染用外观」`appearance.copy(formStyle = 生效形态)`，侧条接通回落经典三键时玻璃内圆角同步按经典计算。
- **设置页导航**：`settingsHomeContainer`（分组入口）与 `settingsSubContainer`（子页 + 返回栏）互斥显示；
  `openSettingsSubpage(index)` 记录 `currentSettingsSubIndex`，`OnBackPressedCallback` 拦截返回键关闭子页并恢复默认行为（调用后重新启用回调，避免二次失效）。

---

## 4. 未做 / 已知限制

- **本机无 Android 构建环境**（无 gradle / kotlinc / Android SDK），未编译、未运行单测；仅做了静态校验（见第 5 节）。
- 设置页子页与原型 9 个子页的差异：原型的「不再弹出的应用」独立成页，本工程仍放在「交互与避让」子页内；
  原型在概览页用右上角铃铛进入「更新与公告」，本工程改为设置首页「更新与公告」子页入口（首页只保留新版本提示横幅）。
- 投影预留会让悬浮窗在内侧多出 16dp（标准）/ 30dp（强）的透明区，该区域内的触摸不会穿透到下层窗口（与极窄气泡外伸区同理）。
- `TRIO` 形态的宽度沿用 74dp 体系（原型为 68dp），按钮 42dp（原型 40dp），以复用现有 dimen 与触控面积。
- `RIBBON` 色块固定为系统绿 / 红，不响应皮肤与按键样式（与原型一致）。
- 部分间距为近似值（如 `TRIO` 仍显示分隔线），其余 4 个新形态的空隙按原型补齐（圆盘 5dp、名片 12dp、声波 8dp）。

---

## 5. 静态校验记录

| 项目 | 结果 |
| --- | --- |
| `res/**/*.xml` 良构（ElementTree） | 55 个文件全部通过 |
| Kotlin 花括号 / 圆括号平衡（相对灵序原件） | 无新增不平衡 |
| 枚举 `when` 分支完整性（10 个枚举） | 无遗漏分支（仅 2 处 `TouchMode` 为静态脚本误报） |
| `R.id` 引用 ↔ 布局定义 | 缺 4 个均为 Android 框架 / Material 内部 ID（`icon`、`text1`、`text2`、`checkbox`），非本工程缺失 |
| `R.drawable / dimen / string / style / color` 引用 | 全部可解析（`R.style.Theme_GripSenseCaller_Style*` 对应 `Theme.GripSenseCaller.Style*`） |
| 布局重复 id | `activity_main.xml` 0 个重复 id |
| 枚举 / 顶层类重名检查 | 无重复定义 |

**在 Android Studio 中构建**：直接用 Android Studio 打开本目录，或 `gradlew assembleDebug`（需要 Android SDK 与 JDK 17）。

---

## 6. 保留的灵序能力（未改动）

v9 校准 / 识别 / 换手修复、`LingSeqModel`（默认）、个人训练数据采集（`PersonalTrainingManager`、`PersonalTraceRecorder`）、
`HandLrModel`、`GripHealthStats`、`GateEvaluator` 横屏判定、`ConfigBackupManager` 既有的全部键与校准段等均保持灵序原样。

# 握姿健康统计集成说明（GripHealthStats）

引擎已就绪：`app/src/main/java/com/gripsense/caller/engine/GripHealthStats.kt`
（纯 Kotlin、无 Android 依赖，8 个单元测试在 `GripHealthStatsTest`）。
本文是后续轮次把它接进 App 的步骤，本轮未改 MainActivity/CallRuntime，避免并行冲突。

## 1. 数据接入（CallRuntime 侧）

在 CallRuntime 持有一个实例，启动时从 Prefs 恢复、周期性落盘：

```kotlin
private val healthStats = GripHealthStats(
    GripHealthStats.Config(
        zoneOffsetMs = java.util.TimeZone.getDefault().getOffset(System.currentTimeMillis()).toLong()
    )
)
// init: healthStats.decode(prefs.gripHealthStatsText)
// 每分钟或侧别变化时: prefs.gripHealthStatsText = healthStats.encode()
```

事件喂入点（都用 System.currentTimeMillis()，注意引擎用墙钟做跨天/小时桶，
不要用 elapsedRealtime）：

| 事件 | 调用 | 建议位置 |
|---|---|---|
| 侧别判定 | `onSideEvent(now, side, confidence)` | 融合引擎提交侧别变化时；或每秒喂当前判定+置信度 |
| 触摸活跃 | `onTouchActivity(now)` | TouchFeatureSnapshot 到达且有真实触点时（节流到每 5~10 秒一次足够，租约 60 秒） |
| 息屏/亮屏 | `onScreenInteractive(now, interactive)` | 现有屏幕广播监听处 |

置信度来源：融合引擎的 directionScore 绝对值或姿态置信度，映射到 0..1；
低于 0.5 引擎自动按 UNKNOWN 处理，不污染统计。

## 2. 提醒触发

每 30~60 秒（可挂在现有遥测/状态刷新循环）调用 `evaluateReminders(now)`，
返回非空时发本地通知（或胶囊小提示），文案已在 `GripReminder.message` 里。
引擎自带 10 分钟冷却，换手后换手提醒重新允许。设置页加两个开关：
「换手提醒」「休息提醒」，默认开，阈值先用默认（同手 20 分钟 / 连续 45 分钟），
后续可做成滑杆。

## 3. PrefsRepository 接入

新增一个字符串键即可，引擎自带紧凑序列化：

```kotlin
var gripHealthStatsText: String?
    get() = prefs.getString(KEY_GRIP_HEALTH_STATS, null)
    set(value) { prefs.edit().putString(KEY_GRIP_HEALTH_STATS, value).apply() }
```

注意：恢复后活跃租约不保留（进程重启间隔不算握持），这是刻意的防误统计。

## 4. MainActivity 统计卡片（Apple 风格草图）

在「实时握姿」卡片下方新增分组「握姿健康」，一张 inset grouped 白卡（圆角 12）：

```
┌─────────────────────────────────┐
│ 今日握持            换手 12 次   │  ← 标题 16sp + 右侧次级色小字
│ 左手 38%  ▓▓▓▓▓▓░░░░░░  右手 62% │  ← 双色比例条：左 systemBlue、右 systemGreen，高 8dp 圆角
│ 左手 1小时24分      右手 2小时10分 │  ← 次级色 13sp
│ ─────────────────────────────── │  ← 发丝线
│ 当前连续右手 14 分钟              │  ← 接近阈值时文字变 systemOrange
│ ▁▂▅▇▅▃▁ 活跃时段（24h 迷你柱状）  │  ← hourlyActiveMs 归一化，柱色 systemBlue 60%
└─────────────────────────────────┘
```

- 数据全部来自 `healthStats.snapshot(now)`，界面每分钟或 onResume 刷新；
- 无数据时空状态文案：「校准并正常使用后，这里会统计你的左右手握持习惯」；
- 深色模式用现有语义色（card_bg/text_primary/text_secondary/apple_blue/apple_green），
  与 v11 界面一致，不新增色值。

## 5. 已知取舍

- 只统计「活跃握持」（有触摸租约），纯看视频握持不计——宁可少计，不误报；
- 换手防抖 2 秒内的时长记旧侧，比例误差可忽略；
- 跨天只保留当日，历史趋势需后续加多日存储（可按 dayKey 存 encode 字符串列表）。

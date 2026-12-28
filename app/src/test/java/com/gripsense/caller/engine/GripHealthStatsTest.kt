package com.gripsense.caller.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GripHealthStatsTest {

    // 基准：2026-12-28 00:00 (UTC+8) 的 epoch ms，t(h) 即当日 h 点
    private val dayStartUtc = 1_798_387_200_000L
    private fun t(hour: Int, min: Int = 0, sec: Int = 0): Long =
        dayStartUtc + hour * 3_600_000L + min * 60_000L + sec * 1_000L

    private fun stats() = GripHealthStats(
        GripHealthStats.Config(
            touchActiveWindowMs = 60_000,
            minDwellMs = 2_000,
            switchHandThresholdMs = 20 * 60_000,
            takeBreakThresholdMs = 45 * 60_000,
            breakResetIdleMs = 5 * 60_000,
            reminderCooldownMs = 10 * 60_000
        )
    )

    /** 在 [from, to] 内每 30 秒喂一次触摸活跃，保持租约不断。 */
    private fun keepActive(s: GripHealthStats, from: Long, to: Long) {
        var cur = from
        while (cur <= to) {
            s.onTouchActivity(cur)
            cur += 30_000
        }
    }

    @Test
    fun ratioAndDurations() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.9f)
        keepActive(s, t(10), t(10, 10))
        s.onSideEvent(t(10, 10), GripSide.RIGHT, 0.9f)
        keepActive(s, t(10, 10), t(10, 15))
        val snap = s.snapshot(t(10, 15))
        // 左手约 10 分钟（换手确认的 2 秒防抖记在左手），右手约 5 分钟
        assertTrue("left=${snap.leftMs}", snap.leftMs in 590_000..615_000)
        assertTrue("right=${snap.rightMs}", snap.rightMs in 285_000..305_000)
        assertTrue(snap.leftRatio in 0.64f..0.69f)
        assertEquals(1, snap.switchCount)
        assertEquals(GripSide.RIGHT, snap.currentSide)
        assertTrue(snap.hourlyActiveMs[10] > 0)
        assertEquals(snap.totalActiveMs, snap.hourlyActiveMs.sum())
    }

    @Test
    fun lowConfidenceAndUnknownNotCounted() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.3f) // 低置信，按 UNKNOWN
        keepActive(s, t(10), t(10, 10))
        var snap = s.snapshot(t(10, 10))
        assertEquals(0, snap.totalActiveMs)
        assertEquals(GripSide.UNKNOWN, snap.currentSide)

        s.onSideEvent(t(10, 10), GripSide.RIGHT, 0.9f)
        keepActive(s, t(10, 10), t(10, 12))
        snap = s.snapshot(t(10, 12))
        assertTrue(snap.rightMs > 0)
        assertEquals(0, snap.leftMs)
    }

    @Test
    fun noTouchAndScreenOffStopCounting() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.9f)
        s.onTouchActivity(t(10)) // 租约 60 秒
        var snap = s.snapshot(t(10, 30)) // 半小时后才看
        assertTrue("left=${snap.leftMs}", snap.leftMs in 55_000..65_000)

        // 息屏立即停计，亮屏后无触摸不恢复
        s.onTouchActivity(t(10, 30))
        s.onScreenInteractive(t(10, 30, 30), false)
        s.onScreenInteractive(t(10, 40), true)
        snap = s.snapshot(t(11))
        assertTrue("left=${snap.leftMs}", snap.leftMs in 80_000..95_000)
    }

    @Test
    fun switchFlapDebounced() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.9f)
        keepActive(s, t(10), t(10, 1))
        // 抖动：右手只出现 1 秒又回左手，不应计换手
        s.onSideEvent(t(10, 1), GripSide.RIGHT, 0.9f)
        s.onSideEvent(t(10, 1, 1), GripSide.LEFT, 0.9f)
        keepActive(s, t(10, 1), t(10, 2))
        val snap = s.snapshot(t(10, 2))
        assertEquals(0, snap.switchCount)
        assertEquals(GripSide.LEFT, snap.currentSide)
    }

    @Test
    fun switchHandReminderAndCooldown() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.RIGHT, 0.9f)
        keepActive(s, t(10), t(10, 19))
        assertTrue(s.evaluateReminders(t(10, 19)).isEmpty())

        keepActive(s, t(10, 19), t(10, 21))
        val first = s.evaluateReminders(t(10, 21))
        assertEquals(1, first.size)
        assertEquals(GripReminderType.SWITCH_HAND, first[0].type)

        // 冷却期内不重复
        keepActive(s, t(10, 21), t(10, 25))
        assertTrue(s.evaluateReminders(t(10, 25)).isEmpty())

        // 真换手后 streak 清零，不再提醒
        s.onSideEvent(t(10, 25), GripSide.LEFT, 0.9f)
        keepActive(s, t(10, 25), t(10, 30))
        assertTrue(s.evaluateReminders(t(10, 30)).isEmpty())
        assertEquals(1, s.snapshot(t(10, 30)).switchCount)
    }

    @Test
    fun takeBreakReminderAndIdleReset() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.9f)
        keepActive(s, t(10), t(10, 46))
        val reminders = s.evaluateReminders(t(10, 46))
        assertTrue(reminders.any { it.type == GripReminderType.TAKE_BREAK })

        // 休息 10 分钟（无触摸）后连续使用计时清零
        s.onTouchActivity(t(10, 57))
        val snap = s.snapshot(t(10, 57))
        assertTrue("session=${snap.sessionActiveMs}", snap.sessionActiveMs < 60_000)
    }

    @Test
    fun crossDayReset() {
        val s = stats()
        s.onSideEvent(t(23, 50), GripSide.LEFT, 0.9f)
        keepActive(s, t(23, 50), t(23, 59))
        var snap = s.snapshot(t(23, 59))
        assertTrue(snap.leftMs > 0)

        // 次日 00:10 继续用右手：当日统计从零起，昨日不带入
        val nextDay = t(24, 10)
        s.onSideEvent(nextDay, GripSide.RIGHT, 0.9f)
        keepActive(s, nextDay, nextDay + 5 * 60_000)
        snap = s.snapshot(nextDay + 5 * 60_000)
        // 换手防抖的 2 秒保守记在旧侧（左手），其余应为右手；昨日 9 分钟不带入
        assertTrue("left=${snap.leftMs}", snap.leftMs <= 2_000)
        assertTrue(snap.rightMs > 0)
        assertTrue(snap.hourlyActiveMs[0] > 0)
        assertEquals(0, snap.hourlyActiveMs[23])
    }

    @Test
    fun encodeDecodeRoundTrip() {
        val s = stats()
        s.onSideEvent(t(10), GripSide.LEFT, 0.9f)
        keepActive(s, t(10), t(10, 10))
        s.onSideEvent(t(10, 10), GripSide.RIGHT, 0.9f)
        keepActive(s, t(10, 10), t(10, 15))
        val before = s.snapshot(t(10, 15))

        val restored = stats()
        assertTrue(restored.decode(s.encode()))
        val after = restored.snapshot(t(10, 15))
        assertEquals(before.leftMs, after.leftMs)
        assertEquals(before.rightMs, after.rightMs)
        assertEquals(before.switchCount, after.switchCount)
        assertEquals(before.hourlyActiveMs, after.hourlyActiveMs)
        assertEquals(before.currentSide, after.currentSide)

        // 恢复后无触摸不继续计时（重启间隔不算握持）
        val later = restored.snapshot(t(11))
        assertEquals(after.totalActiveMs, later.totalActiveMs)

        // 坏数据不崩溃
        assertTrue(!stats().decode("garbage"))
        assertTrue(!stats().decode(null))
    }
}

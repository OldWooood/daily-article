package com.deatrg.dailyarticle.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 右侧进度条纯计算逻辑的回归测试（1.1.1 修复过"提前贴底粘底"）。 */
class ReadingProgressTest {

    @Test
    fun oneScreenArticleNeedsNoBar() {
        val p = computeProgress(
            totalItems = 3,
            firstIndex = 0,
            offsetPx = 0f,
            viewportH = 500f,
            known = mapOf(0 to 100, 1 to 100, 2 to 100),
            liveAvg = 100f,
        )
        assertTrue("一屏读完不应显示进度条", p.fraction < 0f)
    }

    @Test
    fun fractionGrowsWithScrollAndClampsAtBottom() {
        val known = (0 until 10).associateWith { 100 }
        val top = computeProgress(10, 0, 0f, 400f, known, 100f)
        val mid = computeProgress(10, 3, 50f, 400f, known, 100f)
        val bottom = computeProgress(10, 9, 100f, 400f, known, 100f)

        assertEquals(0f, top.fraction, 1e-6f)
        assertTrue(mid.fraction > top.fraction)
        assertTrue(mid.fraction < 1f)
        assertEquals("滚到底应恰好贴底而非超出", 1f, bottom.fraction, 1e-6f)
        assertEquals(0.4f, top.thumbRatio, 1e-6f)
    }

    @Test
    fun unseenItemsEstimatedBySeenAverage() {
        // 只见过前两条（各 200px），其余 8 条按 200 估算：总高 2000
        val p = computeProgress(
            totalItems = 10,
            firstIndex = 1,
            offsetPx = 0f,
            viewportH = 400f,
            known = mapOf(0 to 200, 1 to 200),
            liveAvg = 0f,
        )
        assertEquals(0.125f, p.fraction, 1e-6f) // 200 / (2000 - 400)
        assertEquals(0.2f, p.thumbRatio, 1e-4f) // 400 / 2000
    }

    @Test
    fun liveAverageUsedWhenNothingSeen() {
        val p = computeProgress(
            totalItems = 20,
            firstIndex = 0,
            offsetPx = 0f,
            viewportH = 600f,
            known = emptyMap(),
            liveAvg = 120f,
        )
        assertEquals(0f, p.fraction, 1e-6f)
        assertEquals(0.25f, p.thumbRatio, 1e-6f) // 600 / 2400
    }

    @Test
    fun noHeightsAndNoLiveAverageMeansNoBar() {
        val p = computeProgress(
            totalItems = 5,
            firstIndex = 0,
            offsetPx = 0f,
            viewportH = 500f,
            known = emptyMap(),
            liveAvg = 0f,
        )
        assertTrue(p.fraction < 0f)
    }
}

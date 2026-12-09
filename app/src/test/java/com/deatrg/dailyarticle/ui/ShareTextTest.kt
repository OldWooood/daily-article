package com.deatrg.dailyarticle.ui

import com.deatrg.dailyarticle.data.Article
import com.deatrg.dailyarticle.data.Block
import org.junit.Assert.assertEquals
import org.junit.Test

class ShareTextTest {

    @Test
    fun shareTextIncludesTitleAuthorAndTextBlocks() {
        val a = Article(
            title = "标题",
            author = "作者",
            blocks = listOf(
                Block.Para("正文一"),
                Block.Subhead("小节"),
                Block.Image("https://img.example.com/1.jpg", "图注文字"),
                Block.Image("https://img.example.com/2.jpg", ""),
                Block.Para("正文二"),
            ),
            source = "example.com",
        )
        assertEquals(
            "标题\n作者\n\n正文一\n\n小节\n\n图注文字\n\n正文二\n\n",
            articleToShareText(a),
        )
    }

    @Test
    fun heightsTrackerKeepsMaxAndIncrementalSum() {
        val t = HeightsTracker()
        t.record(0, 100)
        t.record(1, 200)
        t.record(0, 50) // 变矮不回退（保留最大）
        assertEquals(300L, t.knownSumPx)
        t.record(0, 150) // 变高按差累加
        assertEquals(350L, t.knownSumPx)
        assertEquals(2, t.known.size)
    }

    @Test
    fun sumsVariantMatchesMapVariant() {
        val known = mapOf(0 to 120, 1 to 200, 3 to 80)
        val byMap = computeProgress(6, 2, 30f, 400f, known, 100f)
        val bySums = computeProgressFromSums(
            totalItems = 6,
            firstIndex = 2,
            offsetPx = 30f,
            viewportH = 400f,
            knownCount = known.size,
            knownSumPx = known.values.sumOf { it.toLong() }.toFloat(),
            knownHeight = { known[it] },
            liveAvg = 100f,
        )
        assertEquals(byMap, bySums)
    }
}

package com.deatrg.dailyarticle.data

import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 记录调用顺序的假数据源；[result] 决定这次"抓取"成功还是抛异常。 */
private class FakeSource(
    override val name: String,
    private val calls: MutableList<String>,
    private val result: suspend () -> Article,
) : ArticleSource {
    override suspend fun fetchDaily(): Article = record()
    override suspend fun fetchRandom(): Article = record()
    private suspend fun record(): Article {
        calls.add(name)
        return result()
    }
}

private fun articleFrom(source: String) = Article(
    title = "标题",
    author = "作者",
    blocks = listOf(Block.Para("正文")),
    source = source,
)

class SourceChainTest {

    @Test
    fun dailyStartsAtDayRotatedSource() {
        val calls = mutableListOf<String>()
        val sources = (0 until 3).map { i -> FakeSource("s$i", calls) { articleFrom("s$i") } }
        val article = runBlocking { SourceChain(sources).daily() }
        val expectedStart = Math.floorMod(LocalDate.now().dayOfYear, sources.size)
        assertEquals("s$expectedStart", calls.first())
        assertEquals("s$expectedStart", article.source)
    }

    @Test
    fun firstSuccessSkipsFailingSources() {
        val calls = mutableListOf<String>()
        // 按当天轮换起点把固定尝试顺序 [bad1, good, bad2] 放进数组，
        // 这样断言不依赖运行日期（旧写法在轮换起点恰好是 good 时必失败）。
        val start = Math.floorMod(LocalDate.now().dayOfYear, 3)
        val slots = arrayOfNulls<FakeSource>(3)
        slots[start] = FakeSource("bad1", calls) { throw ArticleException.NetworkError("bad1") }
        slots[(start + 1) % 3] = FakeSource("good", calls) { articleFrom("good") }
        slots[(start + 2) % 3] = FakeSource("bad2", calls) { throw ArticleException.NetworkError("bad2") }
        val sources = slots.map { it!! }
        val article = runBlocking { SourceChain(sources).daily() }
        assertEquals("good", article.source)
        // 命中即停：good 之后不再尝试
        assertEquals(listOf("bad1", "good"), calls)
    }

    @Test
    fun allSourcesFailedThrowsAggregate() {
        val calls = mutableListOf<String>()
        val sources = (0 until 3).map { i ->
            FakeSource("s$i", calls) { throw ArticleException.EmptyContent("s$i") }
        }
        val e = assertThrows(ArticleException.AllSourcesFailed::class.java) {
            runBlocking { SourceChain(sources).daily() }
        }
        assertEquals(3, e.errors.size)
        assertEquals(3, calls.size)
    }

    @Test
    fun cancellationIsNotSwallowed() {
        val calls = mutableListOf<String>()
        val sources = listOf(
            FakeSource("a", calls) { throw CancellationException("cancelled") },
            FakeSource("b", calls) { throw CancellationException("cancelled") },
        )
        var caught: Throwable? = null
        runBlocking {
            try {
                SourceChain(sources).daily()
            } catch (e: Throwable) {
                caught = e
            }
        }
        assertTrue("取消必须向上传播，不能被当作源失败", caught is CancellationException)
        assertEquals("取消后不应继续尝试后面的源", 1, calls.size)
    }

    @Test
    fun randomReturnsArticleFromAnySource() {
        val calls = mutableListOf<String>()
        val sources = listOf(FakeSource("only", calls) { articleFrom("only") })
        val article = runBlocking { SourceChain(sources).random() }
        assertEquals("only", article.source)
    }

    @Test
    fun randomRetriesWhenMatchingExcludeTitle() {
        var count = 0
        val calls = mutableListOf<String>()
        val sources = listOf(
            FakeSource("s0", calls) {
                count++
                Article(
                    title = if (count == 1) "旧文章" else "新文章",
                    author = "作者",
                    blocks = listOf(Block.Para("正文")),
                    source = "s0",
                )
            }
        )
        val article = runBlocking { SourceChain(sources).random(excludeTitle = "旧文章") }
        assertEquals("新文章", article.title)
        assertEquals(2, calls.size)
    }

    @Test
    fun chainTimeoutThrowsAggregateInsteadOfHanging() {
        val calls = mutableListOf<String>()
        val slow = FakeSource("slow", calls) {
            delay(30_000)
            articleFrom("slow")
        }
        val started = System.nanoTime()
        assertThrows(ArticleException.AllSourcesFailed::class.java) {
            runBlocking { SourceChain(listOf(slow), timeoutMs = 150).daily() }
        }
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("超时应快速收敛而不是等满源的延迟: ${elapsedMs}ms", elapsedMs < 5_000)
    }

    @Test
    fun randomGivesUpAfterRetriesWhenTitleAlwaysSame() {
        val calls = mutableListOf<String>()
        val sources = listOf(
            FakeSource("s0", calls) {
                Article(
                    title = "旧文章",
                    author = "作者",
                    blocks = listOf(Block.Para("正文")),
                    source = "s0",
                )
            }
        )
        val article = runBlocking { SourceChain(sources).random(excludeTitle = "旧文章") }
        assertEquals("旧文章", article.title)
        // 首次 + 再抽 2 次后放弃去重，返回最后一次结果（不再无限抽）
        assertEquals(3, calls.size)
    }

    @Test
    fun tryPoolCapsRetriesAndPropagatesCancellation() {
        val calls = mutableListOf<Int>()
        val dummy = FakeSource("dummy", mutableListOf()) { articleFrom("dummy") }
        val pool = (0 until 20).toList()

        // 1. 超过 maxTries (默认 3) 即停，不会把 20 条全试一遍
        assertThrows(ArticleException.NetworkError::class.java) {
            runBlocking {
                dummy.tryPool(pool, startIdx = 0) { item ->
                    calls.add(item)
                    throw ArticleException.NetworkError("fail $item")
                }
            }
        }
        assertEquals(listOf(0, 1, 2), calls)

        // 2. 遇到 CancellationException 立即向上抛，不继续试下一条
        calls.clear()
        assertThrows(CancellationException::class.java) {
            runBlocking {
                dummy.tryPool(pool, startIdx = 0) { item ->
                    calls.add(item)
                    throw CancellationException("cancelled")
                }
            }
        }
        assertEquals(listOf(0), calls)
    }
}

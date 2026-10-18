package com.deatrg.dailyarticle.data

import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 记录调用顺序的假数据源；[result] 决定这次"抓取"成功还是抛异常。 */
private class FakeSource(
    override val name: String,
    private val calls: MutableList<String>,
    private val result: () -> Article,
) : ArticleSource {
    override suspend fun fetchDaily(): Article = record()
    override suspend fun fetchRandom(): Article = record()
    private fun record(): Article {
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
        val sources = listOf(
            FakeSource("bad1", calls) { throw ArticleException.NetworkError("bad1") },
            FakeSource("good", calls) { articleFrom("good") },
            FakeSource("bad2", calls) { throw ArticleException.NetworkError("bad2") },
        )
        val article = runBlocking { SourceChain(sources).daily() }
        assertEquals("good", article.source)
        // 命中即停：good 之后不再尝试
        assertEquals("good", calls.last())
        assertTrue(calls.size in 2..3)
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
}

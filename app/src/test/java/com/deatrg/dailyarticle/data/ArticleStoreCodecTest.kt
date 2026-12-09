package com.deatrg.dailyarticle.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ArticleStore 纯编解码回归：标题等以列为准，blocks JSON 往返无损，坏数据返回 null 走网络。 */
class ArticleStoreCodecTest {

    private val article = Article(
        title = "标题\"引号\"与换行\n",
        author = "作者",
        blocks = listOf(
            Block.Para("第一段，含<尖括号>&符号"),
            Block.Subhead("小节"),
            Block.Image("https://img.example.com/1.jpg", "图注"),
            Block.Para("第二段"),
        ),
        source = "example.com",
    )

    private fun row(blocksJson: String) = ArticleRow(
        id = "x",
        title = article.title,
        author = article.author,
        source = article.source,
        blocks = blocksJson,
        cachedAt = 1L,
        isDaily = false,
        date = "2026-12-09",
    )

    @Test
    fun blocksRoundTripThroughJson() {
        val encoded = encodeBlocks(article.blocks)
        assertEquals(article, row(encoded).toArticle())
    }

    @Test
    fun emptyOrGarbageBlocksDecodeToNull() {
        assertNull(row(encodeBlocks(emptyList())).toArticle())
        assertNull(row("not-json").toArticle())
        assertNull(row("""[{"t":"x","c":"未知类型"}]""").toArticle())
    }

    @Test
    fun stableIdIsDeterministicAndContentSensitive() {
        val id1 = article.stableId()
        assertEquals(id1, article.stableId())
        assertTrue(id1.startsWith("article_"))
        assertEquals(24, id1.length)
        val changed = article.copy(blocks = listOf(Block.Para("完全不同的首段内容")))
        assertNotEquals(id1, changed.stableId())
    }
}

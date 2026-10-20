package com.deatrg.dailyarticle.data

import org.jsoup.Jsoup
import java.time.LocalDate
import kotlin.random.Random

/**
 * 备源：ONE·一个 官方 JSON 接口（v3.wufazhuce.com:8000，独立域名）
 * 内容库已冻结归档，接口不会再变，比爬 HTML 稳。
 * 列表 /api/channel/reading/more/{游标} 首屏游标 0，翻页游标取末条 id；
 * 详情 /api/essay/{item_id} 的 data.hp_content 为全文 HTML。
 */
class OneSource : ArticleSource {

    override val name = "wufazhuce.com"

    private data class Item(val id: String, val title: String, val author: String)

    @Volatile
    private var cachedPool: List<Item>? = null

    override suspend fun fetchDaily(): Article {
        val pool = pool()
        // 按 dayOfYear 取模，同一天命中同一篇
        val idx = Math.floorMod(LocalDate.now().dayOfYear, pool.size)
        return tryPool(pool, idx) { fetchEssay(it) }
    }

    override suspend fun fetchRandom(): Article {
        val pool = pool()
        return tryPool(pool, Random.nextInt(pool.size)) { fetchEssay(it) }
    }

    /**
     * 抓 3 页约 30 篇做候选池；单页失败不影响已有成果。
     * ONE 内容库已冻结归档，进程内缓存候选池即可，避免每次换文串行跑 3 次列表请求。
     */
    private suspend fun pool(): List<Item> {
        cachedPool?.let { if (it.isNotEmpty()) return it }
        val out = mutableListOf<Item>()
        var cursor = "0"
        var lastError: Throwable? = null
        for (page in 0 until PAGES) {
            val result = runCatchingCancellable {
                Http.getJson("$LIST_BASE/more/$cursor").optJSONArray("data")
                    ?: throw ArticleException.ParseError(name, "列表字段缺失")
            }
            val arr = result.getOrElse {
                lastError = it
                break
            }
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("item_id")
                if (id.isNotBlank()) {
                    out.add(
                        Item(
                            id,
                            o.optString("title"),
                            o.optJSONObject("author")?.optString("user_name").orEmpty()
                        )
                    )
                }
            }
            val nextCursor = arr.optJSONObject(arr.length() - 1)?.optString("id").orEmpty()
            if (nextCursor.isBlank() || nextCursor == cursor) break
            cursor = nextCursor
        }
        if (out.isEmpty()) throw (lastError ?: ArticleException.EmptyContent(name))
        return out.also { cachedPool = it }
    }

    private suspend fun fetchEssay(item: Item): Article {
        val d = Http.getJson("$ESSAY_BASE/${item.id}").optJSONObject("data")
            ?: throw ArticleException.ParseError(name, "详情字段缺失: ${item.id}")
        val title = d.optString("hp_title").ifBlank { item.title }.ifBlank { "ONE·一个" }
        val author = d.optString("hp_author").ifBlank { item.author }
        val content = d.optString("hp_content")

        val blocks = mutableListOf<Block>()
        // 传 baseUri 让 abs:src 能补全正文里的相对图片路径，并按文档流顺序提取段落与插图
        val body = Jsoup.parseBodyFragment(content, ESSAY_BASE)
        for (el in body.select("h2, h3, p, img")) {
            when (el.tagName()) {
                "img" -> {
                    val src = el.attr("abs:src").ifBlank { el.attr("src") }.trim()
                    if (src.isNotBlank()) blocks.add(Block.Image(src, el.attr("alt").trim()))
                }

                "h2", "h3" -> el.text().trim().takeIf { it.isNotEmpty() }
                    ?.let { blocks.add(Block.Subhead(it)) }

                else -> el.text().trim().takeIf { it.isNotEmpty() }
                    ?.let { blocks.add(Block.Para(it)) }
            }
        }
        // hp_content 偶尔不用 <p> 包裹而直接用 <br> 分行，按 <br> 切分兜底
        if (blocks.none { it is Block.Para }) {
            splitHtmlBrToParas(content).forEach { blocks.add(Block.Para(it)) }
        }
        if (blocks.none { it is Block.Para }) throw ArticleException.EmptyContent(name)
        return Article(title, author, blocks, name)
    }

    private companion object {
        /** 列表接口：/api/channel/reading/more/{游标} */
        const val LIST_BASE = "http://v3.wufazhuce.com:8000/api/channel/reading"
        /** 详情接口：/api/essay/{item_id}，注意不在 channel/reading 下面 */
        const val ESSAY_BASE = "http://v3.wufazhuce.com:8000/api/essay"
        const val PAGES = 3
    }
}

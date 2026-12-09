package com.deatrg.dailyarticle.data

import org.jsoup.Jsoup
import java.time.LocalDate
import kotlin.random.Random

/**
 * 备源：ONE·一个 官方 JSON 接口（v3.wufazhuce.com:8000，独立域名）
 * 内容库已冻结归档，接口不会再变，比爬 HTML 稳。
 * 列表 /api/channel/reading/more/{游标} 首屏游标 0，翻页游标取末条 id；
 * 详情 /api/essay/{item_id} 的 data.hp_content 为全文 HTML。
 *
 * 因为是明文 HTTP（源站只有 HTTP），返回的图片 URL 也统一在解析层升级 https
 * （见 [Element.toArticleBlocks]），本站图片 CDN 支持 https。
 */
class OneSource : ArticleSource {

    override val name = "wufazhuce.com"

    internal data class Item(val id: String, val title: String, val author: String)

    /** 候选池进程内缓存（带 TTL 与单飞）：避免每次换文串行跑 3 次列表请求。 */
    private val poolCache = PoolCache<Item>(PoolCache.TTL_MS)

    override suspend fun fetchDaily(): Article {
        val today = LocalDate.now()
        val pool = poolCache.get { pool() }
        return tryPool(pool, dayIndex(pool.size, today)) { fetchEssay(it) }
    }

    override suspend fun fetchRandom(): Article {
        val pool = poolCache.get { pool() }
        return tryPool(pool, Random.nextInt(pool.size)) { fetchEssay(it) }
    }

    /**
     * 抓 3 页约 30 篇做候选池；单页失败不影响已有成果。
     */
    private suspend fun pool(): List<Item> {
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
        return out
    }

    private suspend fun fetchEssay(item: Item): Article {
        val d = Http.getJson("$ESSAY_BASE/${item.id}").optJSONObject("data")
            ?: throw ArticleException.ParseError(name, "详情字段缺失: ${item.id}")
        val title = d.optString("hp_title").ifBlank { item.title }.ifBlank { "ONE·一个" }
        val author = d.optString("hp_author").ifBlank { item.author }
        return parseEssay(d.optString("hp_content"), title, author)
    }

    /** 纯解析（无网络），便于单测用 HTML 片段回归。 */
    internal fun parseEssay(content: String, title: String, author: String): Article {
        // 传 baseUri 让 abs:src 能补全正文里的相对图片路径，并按文档流顺序提取段落与插图
        val body = Jsoup.parseBodyFragment(content, ESSAY_BASE)
        val blocks = body.toArticleBlocks().toMutableList()
        // hp_content 偶尔不用 <p> 包裹而直接用 <br> 分行，按 <br> 切分兜底
        if (blocks.none { it is Block.Para }) {
            splitHtmlBrToParas(content).forEach { blocks.add(Block.Para(it)) }
        }
        blocks.requirePara(name)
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

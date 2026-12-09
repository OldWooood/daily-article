package com.deatrg.dailyarticle.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jsoup.Jsoup
import java.time.LocalDate
import kotlin.random.Random

/**
 * 备源：散文网（sanwenwang.com，原 sanwen.net，独立域名，无需登录）
 * 分类列表页（散文/随笔/杂文）做候选池，详情页 div.content 为正文。
 * 实测：真人投稿散文，单篇数千字，文学定位与主源一致。
 * 必须用桌面 UA，否则会被 302 到 m.sanwen.net（另一套移动站，链接规则不同）。
 */
class SanwenwangSource : ArticleSource {

    override val name = "sanwenwang.com"

    private val poolCache = PoolCache<String>(PoolCache.TTL_MS)

    override suspend fun fetchDaily(): Article {
        val today = LocalDate.now()
        val pool = poolCache.get { pool() }
        return tryPool(pool, dayIndex(pool.size, today)) { fetchDetail(it) }
    }

    override suspend fun fetchRandom(): Article {
        val pool = poolCache.get { pool() }
        return tryPool(pool, Random.nextInt(pool.size)) { fetchDetail(it) }
    }

    /**
     * 3 个分类列表各取约 26 篇，凑 70+ 篇候选池；并行抓取，单分类失败记日志但不影响其他。
     * 全部分类都因网络失败时抛原始异常（便于排查），否则抛内容为空。
     */
    private suspend fun pool(): List<String> = coroutineScope {
        var last: Throwable? = null
        val results = CATEGORIES.map { cat ->
            async(Dispatchers.IO) {
                runCatchingCancellable {
                    val doc = Jsoup.parse(Http.get("$BASE$cat", desktopUa = true, timeoutMs = 10_000), BASE)
                    doc.select("a[href]").mapNotNull { it.attr("abs:href") }
                        .filter { it.startsWith("$BASE$cat") && it.endsWith(".html") }
                }.onFailure {
                    Log.w(TAG, "列表页失败: $cat", it)
                }
            }
        }.awaitAll()
        val out = mutableListOf<String>()
        for (r in results) {
            val list = r.getOrNull()
            if (list != null) out.addAll(list)
            else r.exceptionOrNull()?.let { last = it }
        }
        val distinct = out.distinct()
        if (distinct.isEmpty()) {
            // 一个都没抓到且全是请求失败：抛原始异常，别报"列表为空"误导排查
            val e = last
            if (e != null) throw e
            throw ArticleException.EmptyContent(name)
        }
        distinct
    }

    private suspend fun fetchDetail(url: String): Article =
        parseDetail(Http.get(url, desktopUa = true, timeoutMs = 10_000), url)

    /** 纯解析（无网络），便于单测用 HTML 片段回归。 */
    internal fun parseDetail(html: String, url: String): Article {
        val page = Jsoup.parse(html, url)
        val title = page.selectFirst("div.title h1")?.text()?.trim()
            ?: page.selectFirst("h1")?.text()?.trim().orEmpty()
        // div.info：日期 作者:<a>独自行走</a> …，取作者链接文本
        val info = page.selectFirst("div.info")
        val author = info?.selectFirst("a")?.text()?.trim().orEmpty()
        val body = page.selectFirst("div.content")
            ?: throw ArticleException.ParseError(name, "正文容器未找到")
        // 去广告与隐藏 SEO 文案（left:-100000px 的灌水 span），否则混入正文
        body.select("script, .adcontent, .adsbygoogle, [style*=-100000], .share, .copyright, .tags").remove()
        // 站内"首发散文网：https://…"宣传段与页脚来源重复，直接丢弃
        val blocks = body.toArticleBlocks(
            paraFilter = { text ->
                !text.startsWith("首发") && "sanwenwang.com" !in text && "sanwen.net" !in text
            },
            imageFilter = { it.attr("abs:src").ifBlank { it.attr("src") }.trim().startsWith("http") },
        ).requirePara(name)
        return Article(title.ifBlank { "散文网" }, author, blocks, name)
    }

    private companion object {
        const val TAG = "DailyArticle"
        const val BASE = "https://www.sanwenwang.com"
        /** 散文/随笔/杂文：长文分类；诗歌太短不收。 */
        val CATEGORIES = listOf("/sanwen/", "/suibi/", "/zawen/")
    }
}

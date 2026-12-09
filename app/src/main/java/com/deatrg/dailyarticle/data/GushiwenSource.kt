package com.deatrg.dailyarticle.data

import org.jsoup.Jsoup
import java.time.LocalDate
import kotlin.random.Random
import kotlinx.coroutines.delay

/**
 * 备源：古文岛/原古诗文网（gushiwen.cn，独立域名，无需登录）
 * 诗文列表做候选池，详情页 div.contson 为原诗（<br> 分行）。
 * 译文/赏析走 JS 异步接口，静态抓不到，只取原诗 + 作者朝代——
 * 短，但全是经典，适合做「每日一诗」。
 * 必须用桌面 UA：移动 UA 只返回 158 字节的占位页，没有诗文链接。
 */
class GushiwenSource : ArticleSource {

    override val name = "gushiwen.cn"

    private val poolCache = PoolCache<String>(PoolCache.TTL_MS)

    override suspend fun fetchDaily(): Article {
        val today = LocalDate.now()
        val pool = poolCache.get { poolWithRetry() }
        return tryPool(pool, dayIndex(pool.size, today)) { fetchDetail(it) }
    }

    override suspend fun fetchRandom(): Article {
        val pool = poolCache.get { poolWithRetry() }
        return tryPool(pool, Random.nextInt(pool.size)) { fetchDetail(it) }
    }

    /**
     * 诗文列表页的 /shiwenv_xxx.aspx 链接成池（约 10 首，少但稳定）。
     * 单点请求，失败重试 3 次（该站 CDN 偶发 5xx），指数退避。
     * Http 层只补一次重试，这里的退避是源级延迟重试。
     */
    private suspend fun poolWithRetry(): List<String> {
        var last: Throwable = ArticleException.NetworkError(LIST)
        repeat(3) { attempt ->
            val result = runCatchingCancellable { parsePool() }
            result.onSuccess { return it }
            last = result.exceptionOrNull() ?: last
            if (attempt < 2) delay(1000L * (1L shl attempt))
        }
        throw last
    }

    private suspend fun parsePool(): List<String> {
        val doc = Jsoup.parse(Http.get(LIST, desktopUa = true, timeoutMs = 10_000), LIST)
        val out = LinkedHashSet<String>()
        doc.select("a[href]").forEach {
            val href = it.attr("abs:href")
            if ("/shiwenv_" in href && href.endsWith(".aspx")) out.add(href.substringBefore("#"))
        }
        if (out.isEmpty()) throw ArticleException.EmptyContent(name)
        return out.toList()
    }

    private suspend fun fetchDetail(url: String): Article =
        parseDetail(Http.get(url, desktopUa = true, timeoutMs = 10_000), url)

    /** 纯解析（无网络），便于单测用 HTML 片段回归。 */
    internal fun parseDetail(html: String, url: String): Article {
        val page = Jsoup.parse(html, url)
        val title = page.selectFirst("h1")?.text()?.trim().orEmpty()
        // p.source：<a>阎选</a> <a>〔五代〕</a>
        val source = page.selectFirst("p.source")
        val links = source?.select("a")?.map { it.text().trim() }.orEmpty()
        val author = listOf(
            links.getOrNull(0).orEmpty(),
            links.getOrNull(1).orEmpty(),
        ).filter { it.isNotEmpty() }.joinToString("")
        val poem = page.selectFirst("div.contson")
            ?: throw ArticleException.ParseError(name, "正文容器未找到")
        // 原诗以 <br> 分行：按 br 切行，每行一段
        val blocks = splitHtmlBrToParas(poem.html()).map { Block.Para(it) }.requirePara(name)
        return Article(title.ifBlank { "古诗文" }, author, blocks, name)
    }

    private companion object {
        const val LIST = "https://www.gushiwen.cn/shiwens/"
    }
}

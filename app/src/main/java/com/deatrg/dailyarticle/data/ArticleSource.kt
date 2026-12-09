package com.deatrg.dailyarticle.data

import android.util.Log
import java.time.LocalDate
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

/**
 * 文章源统一接口。实现类必须做到：抓不到内容就抛异常，绝不返回空文章，
 * 这样 [SourceChain] 才能正确切到下一个备源（永不白屏）。
 *
 * 所有实现都是 suspend：上层统一在 Dispatchers.IO 调用，内部可用
 * coroutineScope/async 做并行（如散文网多分类列表页）。
 */
interface ArticleSource {
    /** 域名，用于日志与页脚标注 */
    val name: String

    /** 当天的文章。同一自然日应稳定返回同一篇。 */
    suspend fun fetchDaily(): Article

    /** 随机一篇文章。 */
    suspend fun fetchRandom(): Article
}

/**
 * 协程友好的 [runCatching]：遇到 [CancellationException] 立即重抛，
 * 避免源内降级循环把“用户取消”当成普通失败而继续请求剩余候选。
 */
internal inline fun <T> runCatchingCancellable(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

/**
 * 从候选池 [pool] 的 [startIdx] 开始顺延尝试，最多试 [maxTries] 个条目，
 * 避免单源详情大面积失效时把几十条候选全部串行请求一遍。
 */
internal suspend inline fun <T> ArticleSource.tryPool(
    pool: List<T>,
    startIdx: Int,
    maxTries: Int = 3,
    crossinline fetch: suspend (T) -> Article,
): Article {
    var last: Throwable = ArticleException.ParseError(name, "没有可用条目")
    val tries = minOf(pool.size, maxTries)
    for (offset in 0 until tries) {
        val item = pool[Math.floorMod(startIdx + offset, pool.size)]
        val result = runCatchingCancellable { fetch(item) }
        result.onSuccess { return it }
        last = result.exceptionOrNull() ?: last
    }
    throw last
}

/** 当天在大小为 [size] 的池中稳定命中的下标（单次调用应只取一次日期，见各源 fetchDaily）。 */
internal fun dayIndex(size: Int, date: LocalDate = LocalDate.now()): Int =
    if (size <= 0) 0 else Math.floorMod(date.dayOfYear, size)

private val BR_REGEX = Regex("<br\\s*/?>", RegexOption.IGNORE_CASE)
private val TAG_REGEX = Regex("<[^>]+>")

/** 将以 `<br>` 分行的 HTML 片段反转义并去标签，拆为非空段落文本列表。 */
internal fun splitHtmlBrToParas(html: String): List<String> =
    Parser.unescapeEntities(html.replace(BR_REGEX, "\n"), false)
        .split("\n")
        .map { it.replace(TAG_REGEX, "").trim() }
        .filter { it.isNotEmpty() }

/** 将 http:// URL 升级为 https://（用于支持 HTTPS 的源站图片与详情链接）。 */
internal fun String.upgradeHttps(): String =
    if (startsWith("http://")) "https://" + removePrefix("http://") else this

/**
 * 各 HTML 源共用的正文 DOM → Block 转换：按文档流顺序遍历标题/段落/插图。
 * 源站差异通过参数注入：[paraFilter] 丢弃推广段落、[imageUrl] 自定义图片取址
 * （如知乎的 data-original）、[imageFilter] 丢弃头像等装饰图、[splitBrToParas] 按 <br> 拆段。
 * 图片 URL 统一升级 https。抓到却没有正文段落的，用 [requirePara] 判空切备源。
 */
internal fun Element.toArticleBlocks(
    selector: String = "h2, h3, p, img",
    splitBrToParas: Boolean = false,
    paraFilter: (String) -> Boolean = { true },
    imageUrl: (Element) -> String = { el -> el.attr("abs:src").ifBlank { el.attr("src") } },
    imageFilter: (Element) -> Boolean = { true },
    withCaption: Boolean = true,
): List<Block> {
    val blocks = mutableListOf<Block>()
    for (el in select(selector)) {
        when (el.tagName()) {
            "img" -> {
                val src = imageUrl(el).trim().upgradeHttps()
                if (src.isBlank() || !imageFilter(el)) continue
                blocks.add(Block.Image(src, if (withCaption) el.attr("alt").trim() else ""))
            }

            "h2", "h3" -> el.text().trim().takeIf { it.isNotEmpty() && paraFilter(it) }
                ?.let { blocks.add(Block.Subhead(it)) }

            else -> {
                if (splitBrToParas) {
                    splitHtmlBrToParas(el.html())
                        .filter(paraFilter)
                        .forEach { blocks.add(Block.Para(it)) }
                } else {
                    val text = el.text().trim()
                    if (text.isNotEmpty() && paraFilter(text)) blocks.add(Block.Para(text))
                }
            }
        }
    }
    return blocks
}

/** 抓到页面但正文为空（无任何段落）也算失败：抛 [ArticleException.EmptyContent] 切下一个备源。 */
internal fun List<Block>.requirePara(source: String): List<Block> {
    if (none { it is Block.Para }) throw ArticleException.EmptyContent(source)
    return this
}

/**
 * 列表页候选池的进程内缓存：TTL 内复用、过期后单飞刷新（Mutex 保证并发请求只拉一次）。
 * 换随机文章时不再每次重拉列表页；loader 失败不缓存，下次仍可重试。
 */
internal class PoolCache<T>(private val ttlMs: Long) {

    private data class Entry<T>(val items: List<T>, val createdAtMs: Long)

    @Volatile
    private var entry: Entry<T>? = null

    private val mutex = Mutex()

    suspend fun get(loader: suspend () -> List<T>): List<T> {
        fresh()?.let { return it }
        return mutex.withLock {
            fresh()?.let { return@withLock it }
            loader().also { entry = Entry(it, System.currentTimeMillis()) }
        }
    }

    private fun fresh(): List<T>? {
        val e = entry ?: return null
        return e.items.takeIf { System.currentTimeMillis() - e.createdAtMs < ttlMs }
    }

    companion object {
        const val TTL_MS = 10 * 60 * 1000L
    }
}

/**
 * 故障转移链：按轮换后的顺序逐个尝试，第一个成功的结果胜出。
 * 各源均为独立域名，避免"一起挂"。
 *
 * 轮换规则（解决"链首源垄断"）：
 * - daily：起始下标 = dayOfYear % 源数量。同一自然日内顺序固定（当天稳定同一篇），
 *   跨天主源轮换，各家源的"当日篇"轮流见面；缓存层按天存，当天只抓一次。
 * - random：起始下标完全随机，故障时顺延，保证每次都有跨源开盲盒感。
 * 无论从哪开始，整条链都会走完，故障转移语义不变——但有总超时兜底（见 [CHAIN_TIMEOUT_MS]），
 * 避免某个源只挂起不报错时把用户晾在 Loading 上数分钟。
 */
class SourceChain(
    private val sources: List<ArticleSource>,
    private val timeoutMs: Long = CHAIN_TIMEOUT_MS,
) {

    /** 依次尝试 daily，返回首个成功结果；整链超时或全失败抛汇总异常触发上层缓存兜底。 */
    suspend fun daily(): Article {
        val start = if (sources.isEmpty()) 0
        else Math.floorMod(LocalDate.now().dayOfYear, sources.size)
        return firstSuccessWithTimeout(rotated(start)) { it.fetchDaily() }
    }

    suspend fun random(excludeTitle: String? = null): Article {
        if (sources.isEmpty()) throw ArticleException.AllSourcesFailed(emptyList())
        var best = firstSuccessWithTimeout(rotated(Random.nextInt(sources.size))) { it.fetchRandom() }
        if (excludeTitle.isNullOrBlank()) return best
        // 撞上当前正在读的同一篇时最多再抽两次（旧实现只抽一次，仍可能同篇让用户以为按钮坏了）
        repeat(2) {
            if (best.title != excludeTitle) return best
            val again = runCatchingCancellable {
                firstSuccessWithTimeout(rotated(Random.nextInt(sources.size))) { it.fetchRandom() }
            }.getOrNull() ?: return best
            best = again
        }
        return best
    }

    /** 把链转一下使下标 start 的源排第一，其余顺序不变。 */
    private fun rotated(start: Int): List<ArticleSource> {
        if (sources.isEmpty()) return sources
        val n = sources.size
        return List(n) { sources[Math.floorMod(start + it, n)] }
    }

    /**
     * 整条链的总超时：到点取消所有在途请求并按“全部失败”汇总，
     * 让上层走缓存兜底/错误页，而不是无限转圈。
     * 用户主动取消（换文重点击）仍是 CancellationException 直抛，与超时区分开。
     */
    private suspend fun firstSuccessWithTimeout(
        ordered: List<ArticleSource>,
        block: suspend (ArticleSource) -> Article,
    ): Article {
        return withTimeoutOrNull(timeoutMs) {
            firstSuccess(ordered, block)
        } ?: throw ArticleException.AllSourcesFailed(
            listOf(ArticleException.NetworkError("source-chain", java.io.IOException("数据源链超时 ${timeoutMs}ms")))
        )
    }

    /** 逐个尝试，任一源抛异常就跳到下一个；全部失败才抛出汇总异常。 */
    private suspend inline fun firstSuccess(
        ordered: List<ArticleSource>,
        crossinline block: suspend (ArticleSource) -> Article,
    ): Article {
        val errors = mutableListOf<Throwable>()
        for (s in ordered) {
            try {
                val article = block(s)
                Log.i(TAG, "命中数据源: ${s.name}")
                return article
            } catch (e: CancellationException) {
                // 取消不是源失败：必须向上传播，否则换文后旧链会把剩下的源
                // 全部真实请求一遍，还可能把 AllSourcesFailed 当成真实错误。
                throw e
            } catch (e: Throwable) {
                // 关键：不能静默吞掉，否则主源常年失效也看不出来
                Log.w(TAG, "数据源失败: ${s.name}", e)
                errors.add(e)
            }
        }
        val failed = ArticleException.AllSourcesFailed(errors.toList())
        Log.e(TAG, "全部数据源均失败", failed)
        throw failed
    }

    private companion object {
        const val TAG = "DailyArticle"
        const val CHAIN_TIMEOUT_MS = 60_000L
    }
}

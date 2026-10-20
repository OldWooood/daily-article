package com.deatrg.dailyarticle.data

import android.util.Log
import java.time.LocalDate
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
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
 * 故障转移链：按轮换后的顺序逐个尝试，第一个成功的结果胜出。
 * 各源均为独立域名，避免"一起挂"。
 *
 * 轮换规则（解决"链首源垄断"）：
 * - daily：起始下标 = dayOfYear % 源数量。同一自然日内顺序固定（当天稳定同一篇），
 *   跨天主源轮换，各家源的"当日篇"轮流见面；缓存层按天存，当天只抓一次。
 * - random：起始下标完全随机，故障时顺延，保证每次都有跨源开盲盒感。
 * 无论从哪开始，整条链都会走完，故障转移语义不变。
 */
class SourceChain(private val sources: List<ArticleSource>) {

    /** 依次尝试 daily，返回首个成功结果；全失败则抛全部异常汇总。 */
    suspend fun daily(): Article {
        val start = if (sources.isEmpty()) 0
        else Math.floorMod(LocalDate.now().dayOfYear, sources.size)
        return firstSuccess(rotated(start)) { it.fetchDaily() }
    }

    suspend fun random(excludeTitle: String? = null): Article {
        if (sources.isEmpty()) throw ArticleException.AllSourcesFailed(emptyList())
        val first = firstSuccess(rotated(Random.nextInt(sources.size))) { it.fetchRandom() }
        if (excludeTitle.isNullOrBlank() || first.title != excludeTitle) return first
        // 偶发撞上当前正在读的同一篇时再抽一次；二次尝试失败则保留首次结果兜底
        return runCatchingCancellable {
            firstSuccess(rotated(Random.nextInt(sources.size))) { it.fetchRandom() }
        }.getOrDefault(first)
    }

    /** 把链转一下使下标 start 的源排第一，其余顺序不变。 */
    private fun rotated(start: Int): List<ArticleSource> {
        if (sources.isEmpty()) return sources
        val n = sources.size
        return List(n) { sources[Math.floorMod(start + it, n)] }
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

    private companion object { const val TAG = "DailyArticle" }
}

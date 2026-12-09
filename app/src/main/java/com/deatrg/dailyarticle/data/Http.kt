package com.deatrg.dailyarticle.data

import android.util.Log
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Cache
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 基于 OkHttp 的 HTTP 客户端：连接池复用、单次应用层重试（尊重 Retry-After）、
 * 响应体大小上限、安全 GZIP 解码、协程可取消。文本与图片（Coil）共用同一个 client 与磁盘缓存。
 *
 * 注意：不在这里做证书固定（CertificatePinner）。Pinner 只是系统信任校验通过后
 * 的额外校验，修不好“老系统缺根证书”的握手失败，反而会在 CA 轮换时让主源永久
 * 不可用。如需兼容老系统，应自定义 TrustManager，而非加 Pin。
 */
object Http {

    private const val TAG = "DailyArticle"

    private const val UA =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val DEFAULT_TIMEOUT_MS = 15_000

    private const val CACHE_SIZE_BYTES = 10L * 1024 * 1024

    /** 单个响应解码后上限：正常文章页远小于此，超限视为异常响应直接失败切备源，防 gzip 炸弹/超大页面吃内存。 */
    internal const val MAX_BODY_BYTES = 8 * 1024 * 1024

    private const val MAX_RETRY_DELAY_MS = 3_000L
    private const val DEFAULT_RETRY_DELAY_MS = 300L

    private val HEADER_CHARSET_REGEX =
        Regex("charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)

    private val META_CHARSET_REGEX =
        Regex("<meta[^>]+charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)

    /**
     * 磁盘响应缓存目录。由 [installCache] 在首次请求前装入（DailyArticleApp.onCreate，
     * 早于任何 Activity / ViewModel）。原先装的 android.net.http.HttpResponseCache
     * 只对 HttpURLConnection 生效，这里用 OkHttp 自己的 Cache。
     */
    @Volatile
    private var cacheDir: File? = null

    @Volatile
    private var clientBuilt = false

    /** 安装磁盘响应缓存；必须在首次请求前调用（已构建的 client 不会事后补装，会打警告日志）。 */
    fun installCache(dir: File) {
        if (clientBuilt) {
            Log.w(TAG, "Http.installCache 在客户端已构建后调用，磁盘缓存不会生效")
            return
        }
        cacheDir = dir
    }

    /** 共用给 Coil 的 client：同一连接池、磁盘缓存与超时起点，避免两套图片/文本缓存。 */
    fun sharedClient(): OkHttpClient = baseClient

    private val baseClient: OkHttpClient by lazy {
        clientBuilt = true
        OkHttpClient.Builder()
            // lazy 先于首次请求初始化，这里读到的一定是 installCache 装好的目录
            .apply { cacheDir?.let { dir -> cache(Cache(dir, CACHE_SIZE_BYTES)) } }
            .connectTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                // 应用层重试：只补一次 5xx/429。429 时尊重 Retry-After（上限 3s），
                // 5xx 给一个短延迟，避免对故障源连续猛打、把单次请求拖成几十秒。
                var response = chain.proceed(chain.request())
                val code = response.code
                if (!response.isSuccessful && (code in 500..599 || code == 429)) {
                    val delayMs = retryDelayMs(response.header("Retry-After"))
                    response.close()
                    if (delayMs > 0) Thread.sleep(delayMs)
                    response = chain.proceed(chain.request())
                }
                response
            }
            .build()
    }

    /** 按超时克隆的 client 缓存：newBuilder 会共享连接池/Dispatcher，只是超时不同。 */
    private val clientCache = ConcurrentHashMap<Int, OkHttpClient>()

    private fun clientFor(timeoutMs: Int): OkHttpClient {
        if (timeoutMs <= 0 || timeoutMs == DEFAULT_TIMEOUT_MS) return baseClient
        return clientCache.getOrPut(timeoutMs) {
            baseClient.newBuilder()
                .connectTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
                .build()
        }
    }

    /**
     * 返回响应体文本；非 2xx 抛 [ArticleException.NetworkError]。
     * 绑定协程取消：用户换文取消旧请求时，立即调 `call.cancel()` 中断底层 socket。
     */
    suspend fun get(
        url: String,
        desktopUa: Boolean = false,
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
    ): String = suspendCancellableCoroutine { cont ->
        // 不手动设 Accept-Encoding：交给 OkHttp 透明 gzip（与磁盘缓存配合也能正确处理），
        // 读流时保留 magic bytes 兜底。
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (desktopUa) UA_DESKTOP else UA)
            .header("Accept", "*/*")
            .build()

        val call = clientFor(timeoutMs).newCall(request)
        cont.invokeOnCancellation {
            try {
                call.cancel()
            } catch (_: Exception) {
                // 取消失败无事可做，底层 socket 会随超时收敛
            }
        }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isCancelled) return
                cont.resumeWithException(ArticleException.NetworkError(url, e))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    val text = response.use { resp ->
                        ensureSuccessful(resp, url)
                        val bytes = readBodyLimited(resp.body.byteStream(), url)
                        if (bytes.isEmpty()) throw ArticleException.EmptyContent(url)
                        val decoded = decodeBytes(bytes, resp.header("Content-Type"))
                        if (decoded.isBlank()) throw ArticleException.EmptyContent(url)
                        decoded
                    }
                    if (cont.isActive) cont.resume(text)
                } catch (e: Throwable) {
                    if (cont.isCancelled) return
                    val wrapped = when (e) {
                        is ArticleException -> e
                        else -> ArticleException.NetworkError(url, e)
                    }
                    cont.resumeWithException(wrapped)
                }
            }
        })
    }

    /** GET 并解析为 JSON。 */
    suspend fun getJson(url: String, timeoutMs: Int = DEFAULT_TIMEOUT_MS): JSONObject =
        JSONObject(get(url, timeoutMs = timeoutMs))

    private fun ensureSuccessful(response: Response, url: String) {
        if (!response.isSuccessful) {
            throw ArticleException.NetworkError(url, IOException("HTTP ${response.code}"))
        }
    }

    /**
     * 流式读取并限制总字节数（超限抛错走备源）。OkHttp 默认已透明解压协商过的 gzip；
     * 内容若仍是 gzip（服务端未协商直接回）则在 [gunzipIfNeeded] 里同样限额解压。
     */
    private fun readBodyLimited(stream: InputStream?, url: String): ByteArray {
        if (stream == null) return ByteArray(0)
        val raw = stream.use { readLimited(it, MAX_BODY_BYTES, url) }
        return gunzipIfNeeded(raw, url)
    }

    /** Retry-After 秒数 → 毫秒（上限 [MAX_RETRY_DELAY_MS]）；缺失/非法走默认短延迟。 */
    internal fun retryDelayMs(retryAfterHeader: String?): Long {
        val secs = retryAfterHeader?.trim()?.toLongOrNull() ?: return DEFAULT_RETRY_DELAY_MS
        if (secs <= 0) return DEFAULT_RETRY_DELAY_MS
        return (secs * 1000).coerceAtMost(MAX_RETRY_DELAY_MS)
    }

    /** 按 响应头 charset → HTML meta charset → UTF-8 的顺序解码。纯函数，便于单测。 */
    internal fun decodeBytes(bytes: ByteArray, contentType: String?): String {
        val name = charsetOf(contentType) ?: metaCharset(bytes) ?: Charsets.UTF_8.name()
        return runCatching { String(bytes, charset(name)) }.getOrElse { String(bytes, Charsets.UTF_8) }
    }

    internal fun charsetOf(contentType: String?): String? =
        contentType?.let { HEADER_CHARSET_REGEX.find(it)?.groupValues?.getOrNull(1) }

    /** 只扫描前 4KB 的 meta，避免对全文做正则。 */
    internal fun metaCharset(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        return META_CHARSET_REGEX.find(head)?.groupValues?.getOrNull(1)
    }

    /** gzip magic bytes 兜底解压（限额）。非 gzip 原样返回。纯函数，便于单测。 */
    internal fun gunzipIfNeeded(bytes: ByteArray, urlForError: String = ""): ByteArray {
        if (bytes.size < 2 || bytes[0] != 0x1f.toByte() || bytes[1] != 0x8b.toByte()) return bytes
        return GZIPInputStream(bytes.inputStream()).use { readLimited(it, MAX_BODY_BYTES, urlForError) }
    }

    private fun readLimited(stream: InputStream, maxBytes: Int, urlForError: String): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 8192))
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                throw ArticleException.NetworkError(urlForError, IOException("响应体超过上限 $maxBytes 字节"))
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

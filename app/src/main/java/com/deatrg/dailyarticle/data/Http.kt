package com.deatrg.dailyarticle.data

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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 基于 OkHttp 的 HTTP 客户端：连接池复用、单次应用层重试、安全 GZIP 解码、协程可取消。
 *
 * 注意：不在这里做证书固定（CertificatePinner）。Pinner 只是系统信任校验通过后
 * 的额外校验，修不好“老系统缺根证书”的握手失败，反而会在 CA 轮换时让主源永久
 * 不可用。如需兼容老系统，应自定义 TrustManager，而非加 Pin。
 */
object Http {

    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    private const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    private const val DEFAULT_TIMEOUT_MS = 15_000

    private const val CACHE_SIZE_BYTES = 10L * 1024 * 1024

    private val HEADER_CHARSET_REGEX =
        Regex("charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)

    private val META_CHARSET_REGEX =
        Regex("<meta[^>]+charset\\s*=\\s*[\"']?([\\w-]+)", RegexOption.IGNORE_CASE)

    /**
     * 磁盘响应缓存目录。由 [installCache] 在首次请求前装入（MainActivity.onCreate）。
     * 原先装的 android.net.http.HttpResponseCache 只对 HttpURLConnection 生效，
     * 迁移到 OkHttp 后一直是空转；这里换成 OkHttp 自己的 Cache。
     */
    @Volatile
    private var cacheDir: File? = null

    /** 安装磁盘响应缓存；必须在首次请求前调用一次。 */
    fun installCache(dir: File) {
        cacheDir = dir
    }

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            // lazy 先于首次请求初始化，这里读到的一定是 installCache 装好的目录
            .apply { cacheDir?.let { dir -> cache(Cache(dir, CACHE_SIZE_BYTES)) } }
            .connectTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .readTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(DEFAULT_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(true)
            .addInterceptor { chain ->
                // 应用层重试：只补一次 5xx/429，不做退避睡眠。
                // 退避重试交给各 Source（如 Gushiwen 的 pool 重试），避免多层相乘
                // 把单次请求拖成几十秒。
                var response = chain.proceed(chain.request())
                if (!response.isSuccessful) {
                    val code = response.code
                    if (code in 500..599 || code == 429) {
                        response.close()
                        response = chain.proceed(chain.request())
                    }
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
        // readBytes 里保留 magic bytes 兜底。
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", if (desktopUa) UA_DESKTOP else UA)
            .header("Accept", "*/*")
            .build()

        val call = clientFor(timeoutMs).newCall(request)
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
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
                        val bytes = readBytes(resp)
                        if (bytes.isEmpty()) throw ArticleException.EmptyContent(url)
                        val decoded = decode(bytes, resp.header("Content-Type"))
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
     * 读取响应体。OkHttp 默认透明解压 gzip（见 [get] 里不手动设 Accept-Encoding），
     * 这里保留 magic bytes 兜底：个别服务端会在未协商时直接回 gzip 内容。
     */
    private fun readBytes(response: Response): ByteArray {
        val bytes = response.body?.bytes() ?: return ByteArray(0)
        // GZIP magic bytes: 0x1f 0x8b
        if (bytes.size >= 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()) {
            return GZIPInputStream(bytes.inputStream()).use { it.readBytes() }
        }
        return bytes
    }

    /** 按 响应头 charset → HTML meta charset → UTF-8 的顺序解码。 */
    private fun decode(bytes: ByteArray, contentType: String?): String {
        val name = charsetOf(contentType) ?: metaCharset(bytes) ?: Charsets.UTF_8.name()
        return runCatching { String(bytes, charset(name)) }.getOrElse { String(bytes, Charsets.UTF_8) }
    }

    private fun charsetOf(contentType: String?): String? =
        contentType?.let { HEADER_CHARSET_REGEX.find(it)?.groupValues?.getOrNull(1) }

    /** 只扫描前 4KB 的 meta，避免对全文做正则。 */
    private fun metaCharset(bytes: ByteArray): String? {
        val head = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        return META_CHARSET_REGEX.find(head)?.groupValues?.getOrNull(1)
    }
}

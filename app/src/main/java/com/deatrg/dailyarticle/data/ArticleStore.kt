package com.deatrg.dailyarticle.data

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.core.content.edit
import com.deatrg.dailyarticle.data.db.ArticleDbHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Locale

/**
 * 文章存储接口。实现类必须做到线程安全；
 * 所有方法内部自带 IO 调度，调用方无需（也不应）再切线程、更不需要传 Context。
 */
interface ArticleStore {
    /** 保存每日文章 */
    suspend fun saveDaily(a: Article)

    /** 加载今天的每日文章；不是今天的（或没缓存过）返回 null */
    suspend fun loadDailyToday(): Article?

    /** 加载最近一次缓存的每日文章（不限日期），兜底用 */
    suspend fun loadDailyAny(): Article?

    /** 保存上次在读的文章 */
    suspend fun saveLastRead(a: Article, isRandom: Boolean)

    /** 加载上次在读的文章与阅读位置 */
    suspend fun loadLastRead(): Restored?

    /** 最近缓存的文章列表（newest first），供历史页使用；解析坏掉的行跳过。 */
    suspend fun loadHistory(limit: Int = 30): List<Article>

    /** 更新阅读位置（只写 SharedPreferences：高频小数据，apply() 异步落盘）。 */
    suspend fun saveScroll(index: Int, offset: Int)

    /**
     * 清除阅读位置（返回键退出时调用）。SP 同步 commit：调用方要用
     * 不会被 Activity 销毁取消的作用域（AppModule.applicationScope）保证执行。
     */
    suspend fun clearScroll()

    /** 恢复出来的状态 */
    data class Restored(
        val article: Article,
        val isRandom: Boolean,
        /** 这篇被读到的日期，yyyy-MM-dd */
        val date: String,
        val scrollIndex: Int,
        val scrollOffset: Int,
    )
}

/**
 * DB 行。title/author/source 以列为准（单一数据源），
 * blocks 列只存 Block 数组的 JSON（v2 起不再把标题等抄一份进 JSON 形成双份真相）。
 */
internal data class ArticleRow(
    val id: String,
    val title: String,
    val author: String,
    val source: String,
    val blocks: String,
    val cachedAt: Long,
    val isDaily: Boolean,
    val date: String,
)

/**
 * SQLite 实现：文章数据存 DB，阅读位置以 SharedPreferences 为准（高频小数据）。
 * 不用 Room/KSP，避免 AGP 内置 Kotlin 与 KSP 的版本三角冲突；表结构与 Room 版一致。
 */
class SqliteArticleStore(context: Context) : ArticleStore {

    private val appContext = context.applicationContext
    private val helper: ArticleDbHelper = ArticleDbHelper.getInstance(appContext)

    // 阅读位置仍用 SharedPreferences：高频小数据，apply() 异步写盘更合适
    private val sp: SharedPreferences =
        appContext.getSharedPreferences("article_scroll", Context.MODE_PRIVATE)

    private val currentArticleId: String?
        get() = sp.getString(K_CURRENT_ID, null)

    override suspend fun saveDaily(a: Article) = withContext(Dispatchers.IO) {
        val today = LocalDate.now().toString()
        val id = "daily_$today"
        upsert(
            ArticleRow(
                id = id,
                title = a.title,
                author = a.author,
                source = a.source,
                blocks = encodeBlocks(a.blocks),
                cachedAt = System.currentTimeMillis(),
                isDaily = true,
                date = today,
            )
        )
        sp.edit {
            putString(K_CURRENT_ID, id)
            putString(K_LAST_DATE, today)
            putBoolean(K_LAST_RANDOM, false)
            putInt(K_SCROLL_INDEX, 0)
            putInt(K_SCROLL_OFFSET, 0)
        }
        prune()
    }

    override suspend fun loadDailyToday(): Article? = withContext(Dispatchers.IO) {
        val today = LocalDate.now().toString()
        queryOne(
            selection = "isDaily = 1 AND date = ?",
            args = arrayOf(today),
            orderBy = null,
        )?.toArticle()
    }

    override suspend fun loadDailyAny(): Article? = withContext(Dispatchers.IO) {
        queryOne(
            selection = "isDaily = 1",
            args = null,
            orderBy = "cachedAt DESC",
        )?.toArticle()
    }

    override suspend fun saveLastRead(a: Article, isRandom: Boolean): Unit =
        withContext(Dispatchers.IO) {
            val today = LocalDate.now().toString()
            val dailyId = "daily_$today"
            // 若是当日文章且 daily_ 行已存在，直接复用该主键，避免同一篇序列化与落盘两份
            val reuseDailyRow = !isRandom && queryById(dailyId) != null
            val id = if (reuseDailyRow) dailyId else a.stableId()
            if (!reuseDailyRow) {
                // 先落 DB 再写 SP 指针：两步之间被杀也不会留下指向缺行记录的指针
                upsert(
                    ArticleRow(
                        id = id,
                        title = a.title,
                        author = a.author,
                        source = a.source,
                        blocks = encodeBlocks(a.blocks),
                        cachedAt = System.currentTimeMillis(),
                        isDaily = false,
                        date = today,
                    )
                )
            }
            sp.edit {
                putString(K_CURRENT_ID, id)
                putString(K_LAST_DATE, today)
                putBoolean(K_LAST_RANDOM, isRandom)
                putInt(K_SCROLL_INDEX, 0)
                putInt(K_SCROLL_OFFSET, 0)
            }
            if (!reuseDailyRow) prune()
        }

    override suspend fun loadLastRead(): ArticleStore.Restored? = withContext(Dispatchers.IO) {
        val id = currentArticleId ?: return@withContext null
        val row = queryById(id) ?: return@withContext null
        val article = row.toArticle() ?: return@withContext null
        ArticleStore.Restored(
            article = article,
            isRandom = sp.getBoolean(K_LAST_RANDOM, false),
            date = sp.getString(K_LAST_DATE, "").orEmpty(),
            scrollIndex = sp.getInt(K_SCROLL_INDEX, 0).coerceAtLeast(0),
            scrollOffset = sp.getInt(K_SCROLL_OFFSET, 0),
        )
    }

    override suspend fun loadHistory(limit: Int): List<Article> = withContext(Dispatchers.IO) {
        val db = helper.readableDatabase
        db.query(
            "articles", COLUMNS, null, null, null, null, "cachedAt DESC", limit.toString()
        ).use { c ->
            val out = mutableListOf<Article>()
            while (c.moveToNext()) {
                rowOf(c).toArticle()?.let { out.add(it) }
            }
            out
        }
    }

    override suspend fun saveScroll(index: Int, offset: Int) = withContext(Dispatchers.IO) {
        sp.edit {
            putInt(K_SCROLL_INDEX, index.coerceAtLeast(0))
            putInt(K_SCROLL_OFFSET, offset)
        }
    }

    // 同步 commit 是刻意的：返回键退出后进程可能立即被回收，apply() 的异步落盘有丢失窗口。
    @SuppressLint("ApplySharedPref")
    override suspend fun clearScroll() = withContext(Dispatchers.IO) {
        sp.edit(commit = true) {
            putInt(K_SCROLL_INDEX, 0)
            putInt(K_SCROLL_OFFSET, 0)
        }
    }

    // ---------------- DB 原语 ----------------

    private fun upsert(row: ArticleRow) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("id", row.id)
            put("title", row.title)
            put("author", row.author)
            put("source", row.source)
            put("blocks", row.blocks)
            put("cachedAt", row.cachedAt)
            put("isDaily", if (row.isDaily) 1 else 0)
            put("date", row.date)
        }
        db.insertWithOnConflict("articles", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun queryById(id: String): ArticleRow? = queryOne(
        selection = "id = ?",
        args = arrayOf(id),
        orderBy = null,
    )

    private fun queryOne(selection: String?, args: Array<String>?, orderBy: String?): ArticleRow? {
        val db = helper.readableDatabase
        db.query(
            "articles", COLUMNS, selection, args, null, null, orderBy, "1"
        ).use { c ->
            if (!c.moveToFirst()) return null
            return rowOf(c)
        }
    }

    /** 删除 30 天前的缓存，防止随机文章无限堆积（兜底用的最近一篇每日文章与当前在读文章不受影响）。 */
    private fun prune() {
        try {
            val cutoff = (System.currentTimeMillis() - RETENTION_MS).toString()
            val keepCurrent = currentArticleId.orEmpty()
            helper.writableDatabase.delete(
                "articles",
                "cachedAt < ? AND id != ? AND id != COALESCE((SELECT id FROM articles WHERE isDaily = 1 ORDER BY cachedAt DESC LIMIT 1), '')",
                arrayOf(cutoff, keepCurrent),
            )
        } catch (_: Exception) {
            // 清理失败忽略：下次保存时还会再清
        }
    }

    companion object {
        private const val K_CURRENT_ID = "current_id"
        private const val K_LAST_DATE = "last_date"
        private const val K_LAST_RANDOM = "last_is_random"
        private const val K_SCROLL_INDEX = "scroll_index"
        private const val K_SCROLL_OFFSET = "scroll_offset"
        private const val RETENTION_MS = 30L * 24 * 3600 * 1000
        private val COLUMNS = arrayOf(
            "id", "title", "author", "source", "blocks", "cachedAt", "isDaily", "date"
        )

        /** 列下标用列名解析而非硬编码位置，避免 COLUMNS 顺序调整时取错列。 */
        private fun rowOf(c: Cursor): ArticleRow {
            return ArticleRow(
                id = c.getString(c.getColumnIndexOrThrow("id")),
                title = c.getString(c.getColumnIndexOrThrow("title")),
                author = c.getString(c.getColumnIndexOrThrow("author")),
                source = c.getString(c.getColumnIndexOrThrow("source")),
                blocks = c.getString(c.getColumnIndexOrThrow("blocks")),
                cachedAt = c.getLong(c.getColumnIndexOrThrow("cachedAt")),
                isDaily = c.getInt(c.getColumnIndexOrThrow("isDaily")) == 1,
                date = c.getString(c.getColumnIndexOrThrow("date")),
            )
        }
    }
}

// ---------------- 行/文章互转（纯逻辑，top-level 便于 JVM 单测用样本编解码回归）----------------

/**
 * 内容稳定的文章 ID：标题/作者/来源 + 前 5 个块的 SHA-256。
 * 原来的 title.hashCode + blocks.size 碰撞率太高（同标题同段数即撞车），
 * 会导致 loadLastRead 取错文章。
 */
internal fun Article.stableId(): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val sb = StringBuilder()
    sb.append(title).append('\n').append(author).append('\n').append(source).append('\n')
    for (b in blocks.take(5)) {
        when (b) {
            is Block.Para -> sb.append('p').append(b.text.take(200))
            is Block.Subhead -> sb.append('s').append(b.text.take(200))
            is Block.Image -> sb.append('i').append(b.url.take(200))
        }
        sb.append('\n')
    }
    val hex = digest.digest(sb.toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }.take(16)
    return "article_$hex"
}

/** 只编码 blocks 数组；标题/作者/来源以 DB 列为准，不再在 JSON 里存第二份。 */
internal fun encodeBlocks(blocks: List<Block>): String {
    val arr = JSONArray()
    for (b in blocks) {
        when (b) {
            is Block.Para -> arr.put(JSONObject().put("t", "p").put("c", b.text))
            is Block.Subhead -> arr.put(JSONObject().put("t", "s").put("c", b.text))
            is Block.Image -> arr.put(
                JSONObject().put("t", "i").put("c", b.url).put("d", b.caption)
            )
        }
    }
    return arr.toString()
}

/**
 * 解析失败或正文为空时返回 null（调用方按缓存未命中处理，走网络），
 * 绝不返回空 blocks 的 Article，避免白屏却被当成缓存命中。
 */
internal fun ArticleRow.toArticle(): Article? {
    return runCatching {
        val arr = JSONArray(blocks)
        val decoded = mutableListOf<Block>()
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            when (b.optString("t")) {
                "p" -> decoded.add(Block.Para(b.optString("c")))
                "s" -> decoded.add(Block.Subhead(b.optString("c")))
                "i" -> decoded.add(Block.Image(b.optString("c"), b.optString("d")))
            }
        }
        if (decoded.isEmpty()) null
        else Article(
            title = title,
            author = author,
            blocks = decoded,
            source = source,
        )
    }.getOrNull()
}

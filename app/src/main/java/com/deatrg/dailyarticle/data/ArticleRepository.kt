package com.deatrg.dailyarticle.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 文章仓库：封装数据源链和缓存策略。
 * ViewModel 只与 Repository 交互，不直接操作数据源。
 */
class ArticleRepository(
    private val store: ArticleStore,
    private val chain: SourceChain
) {

    /**
     * 获取每日文章：优先缓存，否则走源链。
     * ViewModel 在调用前已做一次 loadDailyToday 快检（避免缓存命中时闪 Loading），
     * 这里再查一次是防并调用的二次确认，两次都是索引主键查询，开销可忽略。
     */
    suspend fun getDaily(ctx: Context): Article = withContext(Dispatchers.IO) {
        // 1. 今天缓存命中
        store.loadDailyToday(ctx)?.let {
            store.saveLastRead(ctx, it, isRandom = false)
            return@withContext it
        }

        // 2. 走源链（saveDaily 内部已同步更新 lastRead 状态，无需重复落盘）
        val article = chain.daily()
        store.saveDaily(ctx, article)
        article
    }

    /** 仅检查今日缓存，不触发网络请求；命中时同步更新在读状态 */
    suspend fun loadDailyToday(ctx: Context): Article? =
        withContext(Dispatchers.IO) {
            store.loadDailyToday(ctx)?.also {
                store.saveLastRead(ctx, it, isRandom = false)
            }
        }

    /** 获取随机文章：直接走源链，尽量避开当前正在读的同一篇 */
    suspend fun getRandom(ctx: Context, excludeTitle: String? = null): Article =
        withContext(Dispatchers.IO) {
            val article = chain.random(excludeTitle)
            store.saveLastRead(ctx, article, isRandom = true)
            article
        }

    /** 加载上次在读的文章 */
    suspend fun loadLastRead(ctx: Context): ArticleStore.Restored? =
        withContext(Dispatchers.IO) { store.loadLastRead(ctx) }

    /** 兜底：任意一天的每日文章 → 上次在读的文章 */
    suspend fun loadFallback(ctx: Context): Article? = withContext(Dispatchers.IO) {
        store.loadDailyAny(ctx) ?: store.loadLastRead(ctx)?.article
    }

    /** 更新阅读位置 */
    suspend fun saveScroll(ctx: Context, index: Int, offset: Int) =
        withContext(Dispatchers.IO) { store.saveScroll(ctx, index, offset) }

    /** 清除阅读位置（挂起写，SP 部分同步落盘） */
    suspend fun clearScroll(ctx: Context) = withContext(Dispatchers.IO) { store.clearScroll(ctx) }
}

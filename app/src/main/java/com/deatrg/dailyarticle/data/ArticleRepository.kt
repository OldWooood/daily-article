package com.deatrg.dailyarticle.data

/**
 * 文章仓库：封装数据源链和缓存策略。
 * ViewModel 只与 Repository 交互，不直接操作数据源；线程调度由 [store] 内部负责。
 */
class ArticleRepository(
    private val store: ArticleStore,
    private val chain: SourceChain
) {

    /**
     * 获取每日文章：优先缓存，否则走源链。
     * ViewModel 在调用前已做一次 loadDailyToday 快检（避免缓存命中时闪 Loading），
     * 这里再查一次是防并发调用的二次确认，两次都是索引主键查询，开销可忽略。
     */
    suspend fun getDaily(): Article {
        // 1. 今天缓存命中
        val cached = store.loadDailyToday()
        if (cached != null) {
            store.saveLastRead(cached, isRandom = false)
            return cached
        }

        // 2. 走源链（saveDaily 内部已同步更新 lastRead 状态，无需重复落盘）
        val article = chain.daily()
        store.saveDaily(article)
        return article
    }

    /** 仅检查今日缓存，不触发网络请求；命中时同步更新在读状态 */
    suspend fun loadDailyToday(): Article? =
        store.loadDailyToday()?.also {
            store.saveLastRead(it, isRandom = false)
        }

    /** 获取随机文章：直接走源链，尽量避开当前正在读的同一篇 */
    suspend fun getRandom(excludeTitle: String? = null): Article {
        val article = chain.random(excludeTitle)
        store.saveLastRead(article, isRandom = true)
        return article
    }

    /** 加载上次在读的文章 */
    suspend fun loadLastRead(): ArticleStore.Restored? = store.loadLastRead()

    /** 最近缓存的文章（历史页） */
    suspend fun loadHistory(limit: Int = 30): List<Article> = store.loadHistory(limit)

    /** 记某篇为上次在读（历史页打开文章时用，位置回顶由 store 内部处理） */
    suspend fun saveLastRead(a: Article, isRandom: Boolean) = store.saveLastRead(a, isRandom)

    /** 兜底：任意一天的每日文章 → 上次在读的文章 */
    suspend fun loadFallback(): Article? = loadDailyAny() ?: store.loadLastRead()?.article

    /** 最近一次缓存的每日文章 */
    suspend fun loadDailyAny(): Article? = store.loadDailyAny()

    /** 更新阅读位置 */
    suspend fun saveScroll(index: Int, offset: Int) = store.saveScroll(index, offset)

    /** 清除阅读位置（挂起写，SP 部分同步落盘） */
    suspend fun clearScroll() = store.clearScroll()
}

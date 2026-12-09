package com.deatrg.dailyarticle

import android.app.Application
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.deatrg.dailyarticle.data.Article
import com.deatrg.dailyarticle.data.ArticleException
import com.deatrg.dailyarticle.data.ArticleRepository
import com.deatrg.dailyarticle.di.AppModule
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

sealed interface UiState {
    data object Loading : UiState
    data class Done(
        val article: Article,
        val isRandom: Boolean,
        val initialScroll: Scroll = Scroll(0, 0),
        val version: Int = 0,
    ) : UiState
    data class Error(val msg: String, val isRandom: Boolean) : UiState
}

/** 阅读位置：LazyColumn 的首个可见条目下标 + 像素偏移。 */
data class Scroll(val index: Int, val offset: Int)

class ArticleViewModel(app: Application) : AndroidViewModel(app) {

    private val repository: ArticleRepository = AppModule.provideRepository(app)

    private val _state = MutableStateFlow<UiState>(UiState.Loading)
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** 正在换随机文章：老文章继续显示，顶部只露一条细进度条，避免整屏闪成菊花。 */
    private val _randomLoading = MutableStateFlow(false)
    val randomLoading: StateFlow<Boolean> = _randomLoading.asStateFlow()

    /** 历史页（最近缓存文章列表）是否打开。 */
    private val _showHistory = MutableStateFlow(false)
    val showHistory: StateFlow<Boolean> = _showHistory.asStateFlow()

    private val _history = MutableStateFlow<List<Article>>(emptyList())
    val history: StateFlow<List<Article>> = _history.asStateFlow()

    /** 当前正在进行的网络任务，用于在换文时取消上一次请求，避免慢响应覆盖新文章。 */
    private var fetchJob: Job? = null

    /**
     * 任务编号，每次 [load] 自增。被取消的旧任务可能晚于新任务结束，
     * 它的 finally 不能顺手把新任务的换文进度条关掉。
     */
    private var fetchToken = 0

    /** 每次切换展示文章时自增，驱动 UI 重建 LazyListState（即便偶发抽中同篇也能回顶）。 */
    private var renderVersion = 0

    /** 最近一次已记录的位置（去重用），UI 侧恢复走 saveable LazyListState / SP，本类不对外暴露流。 */
    @Volatile
    private var lastScroll = Scroll(0, 0)

    /**
     * 阅读位置单写者通道：滚动写盘串行化在一条协程上，杜绝并发 launch 到 IO 后乱序落盘
     * （旧值覆盖新值）。CONFLATED 保证慢写盘时只保留最新位置。
     */
    private val scrollWrites = Channel<Scroll>(Channel.CONFLATED)

    /**
     * 用户按了返回键：不再缓存这次的阅读进度。
     * 文章本身保留（下次进来还是同一篇），但位置清零回到顶部。
     * 后续的滚动上报会被忽略，避免退出瞬间落盘把旧位置写回去。
     */
    @Volatile
    private var backPressed = false

    init {
        viewModelScope.launch {
            for (s in scrollWrites) {
                repository.saveScroll(s.index, s.offset)
            }
        }
        restore()
    }

    fun loadDaily() = load(daily = true)

    fun loadRandom() = load(daily = false)

    /** 打开历史页：加载最近缓存的文章（newest first）。 */
    fun openHistory() {
        viewModelScope.launch {
            _history.value = runCatching { repository.loadHistory() }.getOrDefault(emptyList())
            _showHistory.value = true
        }
    }

    fun closeHistory() {
        _showHistory.value = false
    }

    /** 从历史打开一篇：记为上次在读（位置回顶）后展示。 */
    fun openHistoryArticle(article: Article) {
        _showHistory.value = false
        viewModelScope.launch { repository.saveLastRead(article, isRandom = true) }
        show(article, isRandom = true)
    }

    /**
     * 冷启动：优先回到用户上次在读的位置，而不是把用户弹回当天的「每日一篇」。
     * 这样点过「随机一篇」之后退出再进来，看到的还是那一篇。
     */
    private fun restore() {
        viewModelScope.launch {
            // 恢复失败（如缓存数据库损坏）不能让启动直接崩，退回加载每日一篇
            val restored = runCatching { repository.loadLastRead() }.getOrNull()
            if (restored == null) {
                load(daily = true)
                return@launch
            }
            // 随机文章跨天永远保持原样；当天的每日文章也直接恢复原阅读位置。
            // 若是过期的每日文章（跨天冷启动），直接加载今日新文，避免先闪昨日旧文再突然跳新文。
            if (restored.isRandom || restored.date == LocalDate.now().toString()) {
                show(
                    a = restored.article,
                    isRandom = restored.isRandom,
                    scroll = Scroll(restored.scrollIndex, restored.scrollOffset),
                )
            } else {
                load(daily = true)
            }
        }
    }

    private fun load(daily: Boolean) {
        fetchJob?.cancel()
        val token = ++fetchToken
        fetchJob = viewModelScope.launch {
            if (daily) {
                // 当天缓存命中直接显示，不请求网络
                val cached = repository.loadDailyToday()
                if (cached != null) {
                    show(cached, isRandom = false)
                    return@launch
                }
            }
            // 随机换文且已有文章在读：保留老文章，只亮顶部进度条
            val currentDone = _state.value as? UiState.Done
            val keepVisible = !daily && currentDone != null
            if (keepVisible) _randomLoading.value = true
            else _state.value = UiState.Loading

            try {
                val a = if (daily) {
                    repository.getDaily()
                } else {
                    repository.getRandom(excludeTitle = currentDone?.article?.title)
                }
                show(a, isRandom = !daily)
            } catch (e: CancellationException) {
                throw e // 用户又点了一次，属正常打断
            } catch (e: Exception) {
                Log.w(TAG, "load(daily=$daily) failed", e)
                val errMsg = friendlyError(e)
                if (keepVisible) {
                    // 已有文章在读时换文失败：保留当前文章与阅读位置，仅轻提示错误，不拿旧缓存覆盖
                    Toast.makeText(getApplication<Application>(), errMsg, Toast.LENGTH_SHORT).show()
                } else {
                    // 兜底顺序：任意一天的每日文章 → 上次在读的文章 → 报错
                    val fallback = repository.loadFallback()
                    if (fallback != null) show(fallback, isRandom = false)
                    else _state.value = UiState.Error(errMsg, isRandom = !daily)
                }
            } finally {
                // 只有最新任务才有资格关进度条：旧任务被取消后可能姗姗来迟
                if (token == fetchToken) _randomLoading.value = false
            }
        }
    }

    /** 把领域异常映射成面向用户的友好文案；原始细节只进 Log，不给用户看“9 个源失败”之类。 */
    private fun friendlyError(e: Throwable): String {
        val app = getApplication<Application>()
        return when (e) {
            is ArticleException.AllSourcesFailed -> app.getString(R.string.error_all_sources_failed)
            is ArticleException.NetworkError -> app.getString(R.string.error_network)
            is ArticleException.EmptyContent -> app.getString(R.string.error_empty)
            is ArticleException.ParseError -> app.getString(R.string.error_parse)
            else -> app.getString(
                R.string.load_failed,
                e.message ?: app.getString(R.string.network_error),
            )
        }
    }

    /** 显示一篇文章，并把阅读位置重置到顶部（恢复场景可传入保存的位置）。 */
    private fun show(a: Article, isRandom: Boolean, scroll: Scroll = Scroll(0, 0)) {
        backPressed = false
        lastScroll = scroll
        _state.value = UiState.Done(
            article = a,
            isRandom = isRandom,
            initialScroll = scroll,
            version = ++renderVersion,
        )
    }

    /** 滚动时记录位置（UI 层已做防抖；此处去重后投递给单写者通道）。 */
    fun onScrolled(index: Int, offset: Int) {
        if (backPressed) return
        val next = Scroll(index, offset)
        if (next == lastScroll) return
        lastScroll = next
        scrollWrites.trySend(next)
    }

    /** 返回键退出：清掉阅读进度，下次从顶部开始读。 */
    fun onBackPressed() {
        backPressed = true
        lastScroll = Scroll(0, 0)
        // Activity 紧接着 finish()，viewModelScope 会被取消；改用应用级作用域，
        // 保证这次清理（SP commit）一定执行完，下次进来才是顶部。
        AppModule.applicationScope.launch { repository.clearScroll() }
    }

    private companion object { const val TAG = "DailyArticle" }
}

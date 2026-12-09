package com.deatrg.dailyarticle

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deatrg.dailyarticle.ui.ArticleBody
import com.deatrg.dailyarticle.ui.HistoryScreen
import com.deatrg.dailyarticle.ui.SaveScrollPosition

@Composable
fun DailyScreen(vm: ArticleViewModel = viewModel()) {
    // 生命周期感知收集：应用退到后台时不再收流
    val state by vm.state.collectAsStateWithLifecycle()
    val showHistory by vm.showHistory.collectAsStateWithLifecycle()
    val history by vm.history.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // 历史页打开时返回键先关历史页回当前文（位置不动）；否则退出应用:
    // 退出清进度，下次进来从顶部开始读（文章本身保留）。
    BackHandler {
        if (showHistory) {
            vm.closeHistory()
        } else {
            vm.onBackPressed()
            (context as? Activity)?.finish()
        }
    }

    // 根容器必须提供 background + contentColor，否则默认文字颜色是黑色，
    // 深色模式下黑字压在深色窗口背景上完全看不见（本次 bug）。
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background,
        contentColor = MaterialTheme.colorScheme.onBackground,
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            if (showHistory) {
                HistoryScreen(articles = history, onOpen = vm::openHistoryArticle)
                return@Box
            }
            when (val s = state) {
                is UiState.Loading -> CircularProgressIndicator(Modifier.align(Alignment.Center))

                is UiState.Error -> Column(
                    Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(s.msg, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(16.dp))
                    Button(onClick = { if (s.isRandom) vm.loadRandom() else vm.loadDaily() }) {
                        Text(stringResource(R.string.action_retry))
                    }
                }

                is UiState.Done -> {
                    // 按展示序号 key 隔离：每次换文都创建全新列表状态（即便偶发抽中同篇也能回顶）。
                    // 用可保存的 LazyListState：旋转屏幕/切深色/改字号等配置变更时，
                    // 系统保存的滚动位置会恢复回来，不必依赖 show 时的 initialScroll；
                    // 冷启动没有已保存状态时，才用 initialFirstVisible*（SP 恢复位置）首帧直达目标行。
                    key(s.version) {
                        val maxIndex = s.article.blocks.size + 1
                        val initIndex = s.initialScroll.index.coerceIn(0, maxIndex)
                        val initOffset = if (initIndex == s.initialScroll.index) {
                            s.initialScroll.offset.coerceAtLeast(0)
                        } else {
                            0
                        }
                        val listState = rememberSaveable(saver = LazyListState.Saver) {
                            LazyListState(initIndex, initOffset)
                        }
                        val randomLoading by vm.randomLoading.collectAsStateWithLifecycle()

                        SaveScrollPosition(listState, s.article, vm::onScrolled)

                        ArticleBody(
                            article = s.article,
                            listState = listState,
                            onRandom = vm::loadRandom,
                            randomLoading = randomLoading,
                            onHistory = vm::openHistory,
                        )
                    }
                }
            }
        }
    }
}

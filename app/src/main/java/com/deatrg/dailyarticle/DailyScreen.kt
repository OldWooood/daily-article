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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.deatrg.dailyarticle.ui.ArticleBody
import com.deatrg.dailyarticle.ui.SaveScrollPosition

@Composable
fun DailyScreen(vm: ArticleViewModel = viewModel()) {
    // 生命周期感知收集：应用退到后台时不再收流
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // 返回键退出：清掉这次的阅读进度，下次进来从顶部开始读（文章本身保留）。
    BackHandler {
        vm.onBackPressed()
        (context as? Activity)?.finish()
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
                    // 按展示序号 key 隔离：每次换文都创建全新 LazyListState（即便偶发抽中同篇也能回顶），
                    // 且通过初始位置直接渲染到目标行，省去首帧先渲染顶部再 scrollToItem 跳转的二次布局。
                    key(s.version) {
                        val maxIndex = s.article.blocks.size + 1
                        val initIndex = s.initialScroll.index.coerceIn(0, maxIndex)
                        val initOffset = if (initIndex == s.initialScroll.index) {
                            s.initialScroll.offset.coerceAtLeast(0)
                        } else {
                            0
                        }
                        val listState = rememberLazyListState(
                            initialFirstVisibleItemIndex = initIndex,
                            initialFirstVisibleItemScrollOffset = initOffset,
                        )
                        val randomLoading by vm.randomLoading.collectAsStateWithLifecycle()

                        SaveScrollPosition(listState, s.article, vm::onScrolled)

                        ArticleBody(
                            article = s.article,
                            listState = listState,
                            onRandom = vm::loadRandom,
                            randomLoading = randomLoading,
                        )
                    }
                }
            }
        }
    }
}

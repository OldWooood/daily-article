package com.deatrg.dailyarticle.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.deatrg.dailyarticle.data.Article
import kotlin.math.roundToInt

/**
 * 右侧阅读进度条。
 *
 * `Modifier.verticalScrollbar` 只存在于 foundation 的 desktop 产物，
 * Android 端没有，所以这里按 LazyListState 的真实滚动量自己算。
 *
 * 旧实现用「首屏平均高度 × 总条目数」估算全文长度，且首屏采样后冻结：
 * 后面懒组成的高条目（长段落、大图、页脚）进来后总数估算不变，
 * 滑块会提前贴底且一直粘在下面。
 * 这里改为像素口径：见过的条目用真实高度，没见过的才按「已见平均」
 * 估算。新内容组成 / 图片加载撑高后总数自动变大，滑块会从底部退回来。
 *
 * 性能：组合阶段只读取布尔值 `showBar`；滑块高度与纵向偏移全部下沉到
 * `Modifier.layout` 阶段按实时 `progress.value` 计算，滚动全程零重组，
 * 且不在每滚 1px 时通过 snapshotFlow 分配中间列表。
 */
@Composable
fun BoxScope.ReadingProgressIndicator(listState: LazyListState, article: Article) {
    // 每篇文章独立一份：index -> 见过的最大高度。在 measure 内同步更新，避免
    // snapshotFlow 每帧创建 Pair 列表及 SnapshotStateMap 二次触发重算。
    val knownHeights = remember(listState, article) { HashMap<Int, Int>() }
    val progress = remember(listState, article) {
        derivedStateOf { measure(listState, knownHeights) }
    }
    // 一屏就能读完，不需要进度条（fraction 为负）
    val showBar by remember(listState, article) {
        derivedStateOf { progress.value.fraction >= 0f }
    }
    if (!showBar) return

    Box(
        Modifier
            .align(Alignment.CenterEnd)
            .padding(end = 3.dp)
            .width(3.dp)
            .fillMaxHeight()
    ) {
        Box(
            Modifier
                // 布局阶段读取 progress：滚动及高度估算更新时只走 layout，零重组
                .layout { measurable, constraints ->
                    val p = progress.value
                    val trackH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                    val minThumbPx = 36.dp.toPx()
                    val thumbH = (trackH * p.thumbRatio)
                        .coerceAtLeast(minThumbPx)
                        .coerceAtMost(trackH)
                        .roundToInt()
                    val travelPx = (trackH - thumbH).coerceAtLeast(0f)
                    val y = (travelPx * p.fraction.coerceIn(0f, 1f)).roundToInt()
                    val placeable = measurable.measure(
                        Constraints.fixed(constraints.maxWidth, thumbH)
                    )
                    layout(constraints.maxWidth, constraints.maxHeight) {
                        placeable.place(0, y)
                    }
                }
                .clip(RoundedCornerShape(50))
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.85f))
        )
    }
}

/** 进度条度量：fraction 为负表示一屏能读完，不需要进度条。 */
internal data class Progress(val fraction: Float, val thumbRatio: Float)

private fun measure(listState: LazyListState, known: MutableMap<Int, Int>): Progress {
    val info = listState.layoutInfo
    val items = info.visibleItemsInfo
    if (items.isEmpty() || info.viewportSize.height <= 0) return Progress(-1f, 0f)
    var sum = 0
    for (item in items) {
        val size = item.size
        sum += size
        val prev = known[item.index]
        if (prev == null || size > prev) {
            known[item.index] = size
        }
    }
    val liveAvg = sum.toFloat() / items.size
    return computeProgress(
        totalItems = info.totalItemsCount,
        firstIndex = listState.firstVisibleItemIndex,
        offsetPx = listState.firstVisibleItemScrollOffset.toFloat(),
        viewportH = info.viewportSize.height.toFloat(),
        known = known,
        liveAvg = liveAvg,
    )
}

/**
 * 像素口径的进度与滑块占比（纯函数，便于单测）。
 * - 已滚像素 = 首个可见条目之前所有条目的真实/估算高度之和 + 首项内的偏移。
 * - 全文总高 = 每个下标的真实高度（见过）或已见平均（没见过）之和。
 * - 尾部新条目组成、图片撑高时总高变大，已滚不变，fraction 自动从 1 回落，
 *   滑块离开底部；旧实现总数恒定，所以一直粘底。
 */
internal fun computeProgress(
    totalItems: Int,
    firstIndex: Int,
    offsetPx: Float,
    viewportH: Float,
    known: Map<Int, Int>,
    liveAvg: Float,
): Progress {
    if (totalItems <= 1 || viewportH <= 0f) return Progress(-1f, 0f)
    val seenAvg = if (known.isNotEmpty()) known.values.average().toFloat() else 0f
    val avgH = when {
        seenAvg > 0f -> seenAvg
        liveAvg > 0f -> liveAvg
        else -> return Progress(-1f, 0f)
    }

    var scrolledPx = offsetPx
    for (i in 0 until firstIndex) scrolledPx += known[i]?.toFloat() ?: avgH
    var totalPx = 0f
    for (i in 0 until totalItems) totalPx += known[i]?.toFloat() ?: avgH
    if (totalPx <= viewportH) return Progress(-1f, 0f)
    return Progress(
        fraction = (scrolledPx / (totalPx - viewportH)).coerceIn(0f, 1f),
        thumbRatio = (viewportH / totalPx).coerceIn(0f, 1f),
    )
}

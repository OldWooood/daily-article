package com.deatrg.dailyarticle.ui

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextIndent
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import com.deatrg.dailyarticle.R
import com.deatrg.dailyarticle.data.Article
import com.deatrg.dailyarticle.data.Block
import com.deatrg.dailyarticle.data.upgradeHttps

/**
 * 一篇分享出来的纯文本：标题 + 作者 + 正文段落（图片留图注或跳过）。
 * 纯函数，便于单测。
 */
internal fun articleToShareText(article: Article): String = buildString {
    append(article.title)
    if (article.author.isNotBlank()) append("\n").append(article.author)
    append("\n\n")
    for (b in article.blocks) {
        when (b) {
            is Block.Para -> append(b.text).append("\n\n")
            is Block.Subhead -> append(b.text).append("\n\n")
            is Block.Image -> if (b.caption.isNotBlank()) append(b.caption).append("\n\n")
        }
    }
}

private fun shareArticle(context: Context, article: Article) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, article.title)
        putExtra(Intent.EXTRA_TEXT, articleToShareText(article))
    }
    val chooser = Intent.createChooser(send, article.title)
    context.startActivity(chooser)
}

/**
 * 正文。
 * - 「读完了，随机一篇」放在列表最后一项：读完整篇才看到，而不是一直占着屏幕底部。
 * - 右侧常驻细进度条：让用户知道这篇有多长、现在读到哪了。
 * - 全文可选：长按可复制句子；文末可分享全文、打开历史。
 */
@Composable
fun ArticleBody(
    article: Article,
    listState: LazyListState,
    onRandom: () -> Unit,
    randomLoading: Boolean,
    onHistory: () -> Unit = {},
) {
    val context = LocalContext.current
    // 限宽解码尺寸：源站横幅图常 2700px+，按屏宽解码即可，省 CPU/内存，也省电；
    // Coil 磁盘缓存照常命中。只算一次，不在每个图片条目里重复读配置。
    // containerSize 已是窗口像素宽，直接限幅（代替 screenWidthDp→px 换算）
    val maxImageSidePx = LocalWindowInfo.current.containerSize.width.coerceIn(1, 1080)
    // 首行缩进走样式（不拼全角空格进正文：复制/朗读不会带走那两个空格），行高与原来保持一致
    val bodyLarge = MaterialTheme.typography.bodyLarge
    val paraStyle = remember(bodyLarge) {
        bodyLarge.copy(
            lineHeight = bodyLarge.lineHeight * 1.6,
            textIndent = TextIndent(firstLine = 2.em),
        )
    }
    // 图片加载前/失败时的占位色块：提前占住高度区间，图片到位不再大幅推挤正文
    val placeholderColor = MaterialTheme.colorScheme.surfaceVariant
    val imagePlaceholder = remember(placeholderColor) { ColorPainter(placeholderColor) }

    Box(Modifier.fillMaxSize()) {
        SelectionContainer {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 22.dp),
                contentPadding = PaddingValues(vertical = 20.dp)
            ) {
                item(key = "header") {
                    Column(Modifier.fillMaxWidth()) {
                        Text(
                            article.title,
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onBackground,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (article.author.isNotBlank()) {
                            Spacer(Modifier.height(8.dp))
                            Text(
                                article.author,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        Spacer(Modifier.height(16.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Spacer(Modifier.height(16.dp))
                    }
                }

                itemsIndexed(
                    items = article.blocks,
                    key = { index, _ -> index },
                    contentType = { _, b ->
                        when (b) {
                            is Block.Para -> 0
                            is Block.Subhead -> 1
                            is Block.Image -> 2
                        }
                    },
                ) { _, b ->
                    Column(Modifier.fillMaxWidth()) {
                        when (b) {
                            is Block.Subhead -> {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    b.text,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Spacer(Modifier.height(6.dp))
                            }

                            is Block.Para -> {
                                Text(
                                    b.text,
                                    style = paraStyle,
                                    color = MaterialTheme.colorScheme.onBackground,
                                )
                                Spacer(Modifier.height(10.dp))
                            }

                            is Block.Image -> {
                                AsyncImage(
                                    model = ImageRequest.Builder(context)
                                        // 历史缓存里可能残留 http 图片：入口再统一升级一次
                                        .data(b.url.upgradeHttps())
                                        .size(maxImageSidePx)
                                        .build(),
                                    contentDescription = b.caption.ifBlank { null },
                                    placeholder = imagePlaceholder,
                                    error = imagePlaceholder,
                                    fallback = imagePlaceholder,
                                    // contentScale = Fit + 不裁切，避免小图被拉成巨图；
                                    // heightIn 下限让加载前也有确定高度，减少跳动
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 160.dp, max = 420.dp)
                                        .background(placeholderColor)
                                        .padding(vertical = 10.dp)
                                )
                                if (b.caption.isNotBlank()) {
                                    Text(
                                        b.caption,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                            }
                        }
                    }
                }

                item(key = "footer", contentType = "footer") {
                    DisableSelection {
                        Column(Modifier.fillMaxWidth()) {
                            if (article.source.isNotBlank()) {
                                Spacer(Modifier.height(12.dp))
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    stringResource(R.string.source_label, article.source),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                )
                            }

                            Spacer(Modifier.height(36.dp))

                            // 全 App 主操作按钮，出现在正文末尾
                            Button(
                                onClick = onRandom,
                                enabled = !randomLoading,
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(stringResource(R.string.action_random)) }

                            Spacer(Modifier.height(4.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                TextButton(onClick = { shareArticle(context, article) }) {
                                    Text(stringResource(R.string.action_share))
                                }
                                TextButton(onClick = onHistory) {
                                    Text(stringResource(R.string.action_history))
                                }
                            }

                            Spacer(Modifier.height(8.dp))
                            Text(
                                stringResource(R.string.app_name),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth(),
                                textAlign = TextAlign.Center,
                            )
                            Spacer(Modifier.height(16.dp))
                        }
                    }
                }
            } // LazyColumn
        } // SelectionContainer

        // 换文中：顶部细进度条，老文章保留可读
        if (randomLoading) {
            LinearProgressIndicator(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth()
            )
        }

        ReadingProgressIndicator(listState, article)
    }
}

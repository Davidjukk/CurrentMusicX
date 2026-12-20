package io.github.currencortex.music.feature.navidrome

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.currencortex.music.data.navidrome.NavidromeEntry
import io.github.currencortex.music.ui.component.MusicCover
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme

/**
 * 首页「最近添加的专辑」板块：两行横向滚动的专辑网格。
 *
 * 渲染在首页 LazyColumn 的单个 item 内，用两个上下叠放的 [LazyRow] 组成两行，
 * 不嵌套 LazyColumn。当 [albums] 为空时整个组件不渲染（不显示标题）。
 */
@Suppress("UNUSED_PARAMETER")
@Composable internal fun RecentAlbumsSection(
    albums: List<NavidromeEntry>,
    onOpen: (NavidromeEntry) -> Unit,
    onPlay: (NavidromeEntry) -> Unit,
) {
    if (albums.isEmpty()) return
    val half = (albums.size + 1) / 2
    Column {
        NavHomeSectionHeader("最近添加的专辑")
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            RecentAlbumRow(albums.take(half), onOpen)
            RecentAlbumRow(albums.drop(half), onOpen)
        }
    }
}

@Composable private fun RecentAlbumRow(
    albums: List<NavidromeEntry>,
    onOpen: (NavidromeEntry) -> Unit,
) {
    if (albums.isEmpty()) return
    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(albums, key = { it.id }) { entry -> RecentAlbumCard(entry, onOpen) }
    }
}

@Composable private fun RecentAlbumCard(entry: NavidromeEntry, onOpen: (NavidromeEntry) -> Unit) {
    Column(
        modifier = Modifier
            .width(140.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = { onOpen(entry) }),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        MusicCover(
            entry.cover,
            Modifier.fillMaxWidth().aspectRatio(1f),
            pixels = 300,
            cornerRadius = 14.dp,
        )
        Text(
            entry.name,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            color = COUITheme.colorScheme.labelPrimary,
        )
        if (entry.subtitle.isNotBlank()) NavHint(entry.subtitle)
    }
}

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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.currencortex.music.data.navidrome.NavidromeEntry
import io.github.currencortex.music.ui.component.MusicCover
import io.github.suqi8.coui.kmp.basic.Text

/**
 * 首页「最后播放的专辑」板块。
 *
 * 渲染在首页 LazyColumn 的单个 item 内，专辑用横向 [LazyRow] 展示。
 * 当 [albums] 为空时整个组件不渲染（不显示标题）。
 */
@Composable internal fun LastPlayedAlbumsSection(
    albums: List<NavidromeEntry>,
    onOpen: (NavidromeEntry) -> Unit,
    onPlay: (NavidromeEntry) -> Unit,
) {
    if (albums.isEmpty()) return
    Column {
        NavHomeSectionHeader("最后播放的专辑")
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(albums) { entry ->
                Column(
                    Modifier
                        .width(140.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(role = Role.Button, onClick = { onOpen(entry) }),
                    verticalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    MusicCover(entry.cover, Modifier.fillMaxWidth().aspectRatio(1f), pixels = 300, cornerRadius = 14.dp)
                    Text(
                        entry.name,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (entry.subtitle.isNotBlank()) NavHint(entry.subtitle)
                }
            }
        }
    }
}

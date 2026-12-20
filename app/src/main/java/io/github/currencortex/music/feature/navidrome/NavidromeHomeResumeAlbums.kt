package io.github.currencortex.music.feature.navidrome

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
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

@Composable internal fun ResumeAlbumsSection(
    albums: List<NavidromeEntry>,
    onOpen: (NavidromeEntry) -> Unit,
    onPlay: (NavidromeEntry) -> Unit,
) {
    if (albums.isEmpty()) return
    Column(Modifier.fillMaxWidth()) {
        NavHomeSectionHeader("继续播放专辑")
        LazyRow(
            Modifier.fillMaxWidth(),
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(albums, key = { it.id }) { entry ->
                ResumeAlbumCard(entry, onOpen, onPlay)
            }
        }
    }
}

@Composable private fun ResumeAlbumCard(
    entry: NavidromeEntry,
    onOpen: (NavidromeEntry) -> Unit,
    onPlay: (NavidromeEntry) -> Unit,
) {
    Column(
        Modifier
            .width(140.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { onOpen(entry) },
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Box {
            MusicCover(entry.cover, Modifier.fillMaxWidth().aspectRatio(1f), pixels = 300, cornerRadius = 14.dp)
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(6.dp)
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(COUITheme.colorScheme.primary)
                    .clickable { onPlay(entry) },
                contentAlignment = Alignment.Center,
            ) {
                Text("▶", fontSize = 15.sp, color = COUITheme.colorScheme.labelOnColor)
            }
        }
        Text(
            entry.name,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (entry.subtitle.isNotBlank()) NavHint(entry.subtitle)
    }
}

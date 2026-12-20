package io.github.currencortex.music.feature.navidrome

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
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
import io.github.currencortex.music.ui.component.nativeui.GlassActionButton
import io.github.suqi8.coui.kmp.basic.Text
import io.github.suqi8.coui.kmp.theme.COUITheme

@Suppress("UNUSED_PARAMETER")
@Composable internal fun ContinueListeningSection(
    entry: NavidromeEntry?,
    onOpen: (NavidromeEntry) -> Unit,
    onPlay: (NavidromeEntry) -> Unit,
) {
    if (entry == null) return
    NavHomeSectionHeader("继续收听")
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(COUITheme.colorScheme.cardBackground)
            .clickable { onPlay(entry) }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MusicCover(entry.cover, Modifier.size(72.dp), cornerRadius = 12.dp)
        Column(
            Modifier.weight(1f).padding(horizontal = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(entry.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (entry.subtitle.isNotBlank()) NavHint(entry.subtitle)
        }
        GlassActionButton("播放", { onPlay(entry) }, fillWidth = false)
    }
}

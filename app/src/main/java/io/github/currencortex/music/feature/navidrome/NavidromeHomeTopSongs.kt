package io.github.currencortex.music.feature.navidrome

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import io.github.currencortex.music.data.song.Song
import io.github.currencortex.music.feature.library.PlaylistTrack

/**
 * 首页「最常播放的歌曲」板块。
 *
 * 渲染在首页 LazyColumn 的单个 item 内，歌曲列表用普通 [Column] 循环即可，
 * 不要嵌套 LazyColumn。当 [songs] 为空时整个组件不渲染（不显示标题）。
 */
@Composable internal fun TopSongsSection(
    songs: List<Song>,
    onPlay: (List<Song>, Int) -> Unit,
) {
    if (songs.isEmpty()) return
    Column {
        NavHomeSectionHeader("最常播放的歌曲")
        songs.forEachIndexed { index, song ->
            PlaylistTrack(
                song = song,
                selected = false,
                liked = false,
                play = { onPlay(songs, index) },
                next = {},
                enqueue = {},
                extra = {},
            )
        }
    }
}

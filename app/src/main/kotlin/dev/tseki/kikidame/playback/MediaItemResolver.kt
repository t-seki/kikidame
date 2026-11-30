package dev.tseki.kikidame.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import dev.tseki.kikidame.domain.LibraryRepository

/** コントローラから来た [MediaItem] は `mediaId`（各回 ID）だけを信頼し、URI とメタデータは [library] から引き直す。 */
class MediaItemResolver(private val library: LibraryRepository) {
    /** 手元に無い回は落とす。 */
    suspend fun resolve(mediaItems: List<MediaItem>): List<MediaItem> = mediaItems.mapNotNull { resolveOrNull(it) }

    /**
     * 開始の指定つきの解決。項目が落ちると後ろの index がずれるので、[startIndex] は目当ての回（`mediaItems[startIndex]`）の
     * 解決後の位置に付け直す。目当ての回そのものが落ちたら、別の回を鳴らさないよう空のキュー
     * （[C.INDEX_UNSET]・[C.TIME_UNSET]）を返す。[startIndex] が [mediaItems] のどれも指さなければ（[C.INDEX_UNSET] を含む）、
     * 開始の指定は来たまま返す。
     */
    // MediaItemsWithStartPosition は unstable API
    @OptIn(UnstableApi::class)
    suspend fun resolve(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): MediaSession.MediaItemsWithStartPosition {
        val resolved = mediaItems.map { resolveOrNull(it) }
        val items = resolved.filterNotNull()
        if (startIndex !in mediaItems.indices) return MediaSession.MediaItemsWithStartPosition(items, startIndex, startPositionMs)
        if (resolved[startIndex] == null) return MediaSession.MediaItemsWithStartPosition(emptyList(), C.INDEX_UNSET, C.TIME_UNSET)
        val resolvedIndex = resolved.subList(0, startIndex).count { it != null }
        return MediaSession.MediaItemsWithStartPosition(items, resolvedIndex, startPositionMs)
    }

    private suspend fun resolveOrNull(item: MediaItem): MediaItem? {
        val episodeId = EpisodeMediaItems.episodeId(item) ?: return null
        val episode = library.getEpisode(episodeId)?.takeIf { it.isPlayable } ?: return null
        val program = library.getProgram(episode.episode.programId)
        return EpisodeMediaItems.toMediaItem(episode, program)
    }
}

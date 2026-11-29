package dev.tseki.kikidame.testing

import dev.tseki.kikidame.domain.DownloadNoticeRepository
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.NoticedEpisode
import kotlin.time.Instant

/** 溜めた回をメモリで持つ [DownloadNoticeRepository]。[episodes] は持っている順で返す（並べるのは本物の仕事）。 */
class FakeDownloadNoticeRepository : DownloadNoticeRepository {
    val episodes = mutableListOf<NoticedEpisode>()

    /** 回を 1 つ溜める（まだ通知に出していない）。 */
    fun add(id: Long) {
        episodes += NoticedEpisode(EpisodeId(id), "番組", "回 $id", Instant.parse("2026-11-20T00:00:00Z"), posted = false)
    }

    override suspend fun listNoticed(): List<NoticedEpisode> = episodes.toList()

    override suspend fun markNoticePosted(episodeIds: List<EpisodeId>) {
        episodes.replaceAll { if (it.episodeId in episodeIds) it.copy(posted = true) else it }
    }

    override suspend fun clearNotice() = episodes.clear()
}

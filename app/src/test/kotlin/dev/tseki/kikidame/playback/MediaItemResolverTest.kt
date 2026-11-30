package dev.tseki.kikidame.playback

import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.DownloadState
import dev.tseki.kikidame.domain.Episode
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.EpisodeWithState
import dev.tseki.kikidame.domain.LocalFile
import dev.tseki.kikidame.domain.Program
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.testing.InMemoryLibraryRepository
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** コントローラから来た項目の解決。手元に無い回が落ちても、開始の index は目当ての回を指す。 */
@RunWith(AndroidJUnit4::class)
class MediaItemResolverTest {
    private val program = Program(id = ProgramId(1), sourceItemId = null, name = "ハライチのターン！", publisherName = "TBSラジオ")
    private val library = InMemoryLibraryRepository().also { it.programs.value = listOf(program) }
    private val resolver = MediaItemResolver(library)

    private fun episode(id: Long, local: Boolean) =
        EpisodeWithState(
            episode = Episode(
                id = EpisodeId(id),
                sourceItemId = null,
                programId = program.id,
                title = "第 $id 回",
                publishedAt = Instant.parse("2026-09-01T15:00:00Z"),
                addedAt = null,
                runtime = 60.minutes,
                sizeBytes = 1,
                container = "m4a",
            ),
            localFile = if (local) LocalFile(EpisodeId(id), DownloadState.DONE, "/tmp/$id.m4a", pinned = false) else null,
            playback = null,
        )

    /** [onDevice] は手元にある回、[gone] は手元に無い回。 */
    private fun setLibrary(onDevice: List<Long>, gone: List<Long> = emptyList()) {
        library.episodes.value = onDevice.map { episode(it, local = true) } + gone.map { episode(it, local = false) }
    }

    private fun requested(vararg ids: Long) = ids.map { MediaItem.Builder().setMediaId("$it").build() }

    private fun resolve(items: List<MediaItem>, startIndex: Int, startPositionMs: Long) =
        runBlocking { resolver.resolve(items, startIndex, startPositionMs) }

    @Test
    fun theStartIndexFollowsTheTargetWhenAnEarlierItemIsDropped() {
        setLibrary(onDevice = listOf(11, 18, 25), gone = listOf(4))

        val resolved = resolve(requested(4, 11, 18, 25), 2, 3_000)

        assertEquals(listOf("11", "18", "25"), resolved.mediaItems.map { it.mediaId })
        assertEquals(1, resolved.startIndex)
        assertEquals(3_000, resolved.startPositionMs)
    }

    @Test
    fun droppingTheTargetItselfGivesAnEmptyQueue() {
        setLibrary(onDevice = listOf(4, 18), gone = listOf(11))

        val resolved = resolve(requested(4, 11, 18), 1, 3_000)

        assertEquals(emptyList(), resolved.mediaItems)
        assertEquals(C.INDEX_UNSET, resolved.startIndex)
        assertEquals(C.TIME_UNSET, resolved.startPositionMs)
    }

    @Test
    fun anUnsetStartStaysUnset() {
        setLibrary(onDevice = listOf(11), gone = listOf(4))

        val resolved = resolve(requested(4, 11), C.INDEX_UNSET, C.TIME_UNSET)

        assertEquals(listOf("11"), resolved.mediaItems.map { it.mediaId })
        assertEquals(C.INDEX_UNSET, resolved.startIndex)
        assertEquals(C.TIME_UNSET, resolved.startPositionMs)
    }
}

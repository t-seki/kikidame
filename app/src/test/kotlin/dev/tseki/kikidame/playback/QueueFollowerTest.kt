package dev.tseki.kikidame.playback

import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import dev.tseki.kikidame.domain.PlaybackState
import dev.tseki.kikidame.domain.LibraryRepository
import androidx.media3.common.Timeline
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.DownloadState
import dev.tseki.kikidame.domain.Episode
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.EpisodeWithState
import dev.tseki.kikidame.domain.LocalFile
import dev.tseki.kikidame.domain.Program
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.testing.InMemoryLibraryRepository
import dev.tseki.kikidame.testing.InMemoryPlaybackStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** 再生中のキューが、聴いている回の番組の手元の回の増減に追従する。プレイヤーは本物の ExoPlayer（音源は Media3 のテスト用の偽物）。 */
@RunWith(AndroidJUnit4::class)
class QueueFollowerTest {
    private val library = InMemoryLibraryRepository()
    private val playbackStates = InMemoryPlaybackStateRepository(Clock.System)
    /** 非 null の間、追従が回を引くのを待たせる。 */
    private var lookupGate: CompletableDeferred<Unit>? = null
    private val gatedLibrary = object : LibraryRepository by library {
        override suspend fun getEpisode(episodeId: EpisodeId): EpisodeWithState? {
            lookupGate?.await()
            return library.getEpisode(episodeId)
        }
    }
    private val programQueue = ProgramQueue(library, playbackStates)
    private val harai = Program(id = ProgramId(1), sourceItemId = null, name = "ハライチのターン！", publisherName = "TBSラジオ")
    private val ann = Program(id = ProgramId(2), sourceItemId = null, name = "ANN", publisherName = "ニッポン放送")
    private val player: ExoPlayer = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setMediaSourceFactory(FakeMediaSourceFactory())
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    init {
        library.programs.value = listOf(harai, ann)
        QueueFollower(player, gatedLibrary, scope).attach()
    }

    @After
    fun tearDown() {
        scope.cancel()
        player.release()
    }

    private fun episode(id: Long, day: Int, program: Program = harai, local: Boolean = true) =
        EpisodeWithState(
            episode = Episode(
                id = EpisodeId(id),
                sourceItemId = null,
                programId = program.id,
                title = "第 $id 回",
                publishedAt = Instant.parse("2026-09-${day.toString().padStart(2, '0')}T15:00:00Z"),
                addedAt = null,
                runtime = 60.minutes,
                sizeBytes = 1,
                container = "m4a",
            ),
            localFile = if (local) LocalFile(EpisodeId(id), DownloadState.DONE, "/tmp/$id.m4a", pinned = false) else null,
            playback = null,
        )

    private fun setLibrary(vararg episodes: EpisodeWithState) {
        library.episodes.value = episodes.toList()
        settle()
    }

    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    /** 入口（再生画面・Auto・再開）と同じく、番組のキューを積んで [target] から用意する。 */
    private fun open(target: EpisodeWithState) {
        val start = runBlocking { programQueue.startingAt(target) }
        player.setMediaItems(start.items, start.index, start.startMs)
        player.prepare()
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        settle()
    }

    private fun queue(): List<String> = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }

    private val currentId: String? get() = player.currentMediaItem?.mediaId

    @Test
    fun newlyDownloadedEpisodeBecomesTheNextOne() {
        val pinned = episode(4, day = 4)
        setLibrary(pinned, episode(11, day = 11, local = false))
        open(pinned)
        assertEquals(listOf("4"), queue())

        setLibrary(pinned, episode(11, day = 11))

        assertTrue(player.hasNextMediaItem())
        player.seekToNextMediaItem()
        assertEquals("11", currentId)
    }

    /** 足した回は公開日の古い順の位置に入り、聴いている回は項目も位置も変わらない。聴いている回より古い回でも同じ。 */
    @Test
    fun addedEpisodesGoToTheirPlaceWithoutTouchingTheCurrentOne() {
        val target = episode(11, day = 11)
        setLibrary(target, episode(25, day = 25))
        open(target)
        player.seekTo(3_000)
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        val item = player.currentMediaItem
        val discontinuities = recordDiscontinuities()

        setLibrary(target, episode(25, day = 25), episode(18, day = 18), episode(4, day = 4))

        assertEquals(listOf("4", "11", "18", "25"), queue())
        assertEquals(item, player.currentMediaItem)
        assertEquals(1, player.currentMediaItemIndex)
        assertEquals(3_000, player.currentPosition)
        assertEquals(emptyList(), discontinuities)
    }

    @Test
    fun addingWhilePausedDoesNotStartPlayback() {
        val target = episode(11, day = 11)
        setLibrary(target)
        open(target)
        player.play()
        player.pause()
        settle()

        setLibrary(target, episode(18, day = 18))
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()

        assertEquals(listOf("11", "18"), queue())
        assertEquals(false, player.playWhenReady)
        assertEquals(false, player.isPlaying)
        assertEquals("11", currentId)
    }

    /** 最後の回を聴き終えて止まっている（playWhenReady は true のまま）ときに回が増えても、「次へ」が押せるようになるだけ。 */
    @Test
    fun addingAfterTheLastEpisodeEndedDoesNotStartPlayback() {
        val target = episode(11, day = 11)
        setLibrary(target)
        open(target)
        player.play()
        TestPlayerRunHelper.run(player).untilState(Player.STATE_ENDED)

        setLibrary(target, episode(18, day = 18))
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()

        assertEquals(listOf("11", "18"), queue())
        assertEquals(Player.STATE_ENDED, player.playbackState)
        assertEquals(false, player.isPlaying)
        assertEquals("11", currentId)
        assertTrue(player.hasNextMediaItem())
    }

    /** 手元から消えた回は外す。聴いている回は残し、聴いている回でなくなった時点で手元に無ければ外す。 */
    @Test
    fun removedEpisodesLeaveTheQueueButTheCurrentOneStaysUntilItIsLeft() {
        val first = episode(4, day = 4)
        val target = episode(11, day = 11)
        val last = episode(18, day = 18)
        setLibrary(first, target, last)
        open(target)
        player.seekTo(3_000)
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        val item = player.currentMediaItem
        val discontinuities = recordDiscontinuities()

        setLibrary(target, last)
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        assertEquals(listOf("11", "18"), queue())
        assertEquals(item, player.currentMediaItem)
        assertEquals(3_000, player.currentPosition)
        assertEquals(emptyList(), discontinuities)

        setLibrary(last)
        assertEquals(listOf("11", "18"), queue())
        assertEquals("11", currentId)

        player.seekToNextMediaItem()
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        settle()
        assertEquals(listOf("18"), queue())
        assertEquals("18", currentId)
    }

    /** 手元から消えて残っている聴いている回との前後も、公開日の順で決める。 */
    @Test
    fun addedEpisodesAreOrderedAgainstACurrentEpisodeNoLongerOnTheDevice() {
        val target = episode(11, day = 11)
        setLibrary(target)
        open(target)

        setLibrary(episode(18, day = 18))
        setLibrary(episode(18, day = 18), episode(4, day = 4))

        assertEquals(listOf("4", "11", "18"), queue())
        assertEquals("11", currentId)
    }

    @Test
    fun anEmptyQueueIsNotFilled() {
        val target = episode(11, day = 11)
        setLibrary(target)
        open(target)

        player.clearMediaItems()
        settle()
        setLibrary(target, episode(18, day = 18))

        assertEquals(emptyList(), queue())
    }

    /** 別の番組に替わったら、前の番組の変化は映さず、新しい番組に追従する。 */
    @Test
    fun followsTheProgramOfTheCurrentEpisode() {
        val haraiEpisode = episode(11, day = 11)
        val annEpisode = episode(20, day = 20, program = ann)
        setLibrary(haraiEpisode, annEpisode)
        open(haraiEpisode)

        open(annEpisode)
        setLibrary(haraiEpisode, annEpisode, episode(18, day = 18))
        assertEquals(listOf("20"), queue())

        setLibrary(haraiEpisode, annEpisode, episode(18, day = 18), episode(27, day = 27, program = ann))
        assertEquals(listOf("20", "27"), queue())
        assertEquals("ANN", player.getMediaItemAt(1).mediaMetadata.artist)
    }

    /** 別の番組の番組を引いている間に届いた前の番組の変化も、新しいキューに映さない。 */
    @Test
    fun ignoresThePreviousProgramWhileLookingUpTheNewOne() {
        val haraiEpisode = episode(11, day = 11)
        val annEpisode = episode(20, day = 20, program = ann)
        setLibrary(haraiEpisode, annEpisode)
        open(haraiEpisode)

        val lookup = CompletableDeferred<Unit>()
        lookupGate = lookup
        open(annEpisode)
        setLibrary(haraiEpisode, annEpisode, episode(18, day = 18))
        assertEquals(listOf("20"), queue())

        lookup.complete(Unit)
        settle()
        assertEquals(listOf("20"), queue())
    }

    /** 手元の回の集合が変わらない更新（差し替え、題・尺の変化、再生済み・固定の切り替え）ではキューを触らない。 */
    @Test
    fun updatesThatKeepTheSameEpisodesDoNotTouchTheQueue() {
        val first = episode(4, day = 4)
        val target = episode(11, day = 11)
        setLibrary(first, target)
        open(target)
        val items = (0 until player.mediaItemCount).map(player::getMediaItemAt)
        var playlistChanges = 0
        player.addListener(
            object : Player.Listener {
                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) playlistChanges++
                }
            },
        )

        setLibrary(
            first.copy(
                episode = first.episode.copy(title = "改題", runtime = 30.minutes, sizeBytes = 2, publishedAt = Instant.parse("2026-09-30T15:00:00Z")),
                localFile = first.localFile!!.copy(pinned = true, replacing = true),
            ),
            target.copy(playback = PlaybackState(target.episode.id, 10.minutes, played = true, updatedAt = Clock.System.now())),
        )
        TestPlayerRunHelper.run(player).untilPendingCommandsAreFullyHandled()
        settle()

        assertEquals(0, playlistChanges)
        assertEquals(items, (0 until player.mediaItemCount).map(player::getMediaItemAt))
    }

    private fun recordDiscontinuities(): List<Int> {
        val reasons = mutableListOf<Int>()
        player.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    reasons += reason
                }
            },
        )
        return reasons
    }
}

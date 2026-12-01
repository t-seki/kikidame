package dev.tseki.kikidame.playback

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.PlaybackState
import dev.tseki.kikidame.testing.InMemoryPlaybackStateRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * 再生の共有（ADR 0010 の決定 5、ADR 0018）の読み込みを、回を開く場面ごとに数える。
 * 再生サービスと同じく、セッションに渡す包み（[ReadBeforePlayPlayer]）と、中の ExoPlayer に付けた [ResumeOnTransition] をつなぐ。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ReadOnReplaceTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val inner: ExoPlayer = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setMediaSourceFactory(FakeMediaSourceFactory())
        .build()
    private val runtime = 30.minutes
    private val serverPosition = 5.seconds

    /** 読んだ回。 */
    private val reads = ArrayList<EpisodeId>()

    /** 回ごとの読み込みの結果。無い回は取得元の値を採らない（null）。 */
    private val answers = HashMap<EpisodeId, CompletableDeferred<PlaybackState?>>()

    /** 中の ExoPlayer がシークした先（回と位置）。 */
    private val seeks = ArrayList<Pair<String?, Long>>()

    @After
    fun tearDown() = inner.release()

    private fun item(id: Long) = MediaItem.Builder()
        .setMediaId(EpisodeMediaItems.mediaId(EpisodeId(id)))
        .setUri("file:///tmp/$id.m4a")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(runtime.inWholeMilliseconds).build())
        .build()

    private fun items(vararg ids: Long) = ids.map(::item)

    private fun taken(id: Long) = PlaybackState(EpisodeId(id), serverPosition, played = false, updatedAt = now)

    private fun TestScope.settle() = repeat(3) {
        runCurrent()
        TestPlayerRunHelper.run(inner).untilPendingCommandsAreFullyHandled()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** [ids] を積んで先頭の回を用意し、包みを返す。読み込みとシークの記録はここから始める。 */
    private fun TestScope.load(vararg ids: Long, playing: Boolean): ReadBeforePlayPlayer {
        val refresh: suspend (EpisodeId) -> PlaybackState? = { id -> reads += id; answers[id]?.await() }
        val player = ReadBeforePlayPlayer(inner, this, refresh)
        ResumeOnTransition(inner, InMemoryPlaybackStateRepository(Clock.System), this, session = player, refresh = refresh).attach()
        player.setMediaItems(items(*ids), 0, 0)
        player.prepare()
        if (playing) player.play()
        settle()
        reads.clear()
        inner.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks += newPosition.mediaItem?.mediaId to newPosition.positionMs
                }
            },
        )
        return player
    }

    /** 再生画面・Auto が回を開くのと同じく、キューを積んで ▶ する。 */
    private fun TestScope.open(player: Player, items: List<MediaItem>, index: Int) {
        player.setMediaItems(items, index, 0)
        player.prepare()
        player.play()
        settle()
    }

    /** 直した穴: 再生中に差し替えで別の回を開いても、取得元の値を読み、採ると決まったらその位置へ移る。 */
    @Test
    fun replacingWhilePlayingReadsAndMovesToTheServerPosition() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = true)
        answers[EpisodeId(3)] = CompletableDeferred(taken(3))

        open(player, items(3, 4), index = 0)

        assertEquals(listOf(EpisodeId(3)), reads)
        assertEquals(listOf<Pair<String?, Long>>("3" to serverPosition.inWholeMilliseconds), seeks)
        assertTrue(inner.playWhenReady)
    }

    /** 再生し終えて止まっている間（playWhenReady は立ったまま）に差し替えで開いても読む。 */
    @Test
    fun replacingAfterTheQueueEndedReads() = runTest(StandardTestDispatcher()) {
        val player = load(1, playing = true)
        inner.seekTo(inner.duration)
        TestPlayerRunHelper.run(inner).untilState(Player.STATE_ENDED)
        assertTrue(inner.playWhenReady)
        seeks.clear()
        answers[EpisodeId(3)] = CompletableDeferred(taken(3))

        open(player, items(3, 4), index = 0)

        assertEquals(listOf(EpisodeId(3)), reads)
        assertEquals(listOf<Pair<String?, Long>>("3" to serverPosition.inWholeMilliseconds), seeks)
    }

    /** 一時停止中の差し替えでは、遷移の時点では読まない（続く ▶ に任せる）。 */
    @Test
    fun replacingWhilePausedDoesNotReadAtTheTransition() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = false)

        player.setMediaItems(items(3, 4), 0, 0)
        settle()

        assertEquals(emptyList(), reads)
    }

    /** 今と変わらない: 一時停止中に差し替えで開いて ▶ すると、▶ の時点で 1 回だけ読む。 */
    @Test
    fun replacingWhilePausedThenPlayingReadsOnce() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = false)

        open(player, items(3, 4), index = 0)

        assertEquals(listOf(EpisodeId(3)), reads)
    }

    /** 今と変わらない: 再生中に同じ並びの回を開く（包みが seek に替える）と、遷移の時点で 1 回だけ読む。 */
    @Test
    fun openingInTheSameQueueWhilePlayingReadsOnce() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = true)

        open(player, items(1, 2), index = 1)

        assertEquals("2", inner.currentMediaItem?.mediaId)
        assertEquals(listOf(EpisodeId(2)), reads)
    }

    /** ADR 0019: 一時停止中に同じ並びの回を開いて（包みが seek に替える）▶ すると、▶ の時点で 1 回だけ読み、取得元の位置へ移る。 */
    @Test
    fun openingInTheSameQueueWhilePausedThenPlayingReadsOnce() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = false)
        answers[EpisodeId(2)] = CompletableDeferred(taken(2))

        open(player, items(1, 2), index = 1)

        assertEquals("2", inner.currentMediaItem?.mediaId)
        assertEquals(listOf(EpisodeId(2)), reads)
        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** ADR 0019: 一時停止中に次へ・前へで回を移っても遷移の時点では読まず、続く ▶ で 1 回だけ読む。 */
    @Test
    fun movingWhilePausedThenPlayingReadsOnce() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = false)

        player.seekToNextMediaItem()
        settle()
        assertEquals(emptyList(), reads)
        player.seekToPreviousMediaItem()
        settle()
        assertEquals(emptyList(), reads)
        player.play()
        settle()

        assertEquals("1", inner.currentMediaItem?.mediaId)
        assertEquals(listOf(EpisodeId(1)), reads)
    }

    /** ADR 0019: ▶ の読み込みを待っている間に次へで入った回は、鳴らそうとしているので遷移の側で 1 回読み、採ればその位置へ移る。 */
    @Test
    fun movingWhileWaitingForPlayReadsTheNewEpisode() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = false)
        val slow = CompletableDeferred<PlaybackState?>()
        answers[EpisodeId(1)] = slow
        answers[EpisodeId(2)] = CompletableDeferred(taken(2))
        player.play()
        settle()
        assertEquals(listOf(EpisodeId(1)), reads)

        player.seekToNextMediaItem()
        settle()
        slow.complete(null)
        settle()

        assertEquals("2", inner.currentMediaItem?.mediaId)
        assertEquals(listOf(EpisodeId(1), EpisodeId(2)), reads)
        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** 差し替えの遷移で読んでいる間に別の回へ移ったら、読めた値では移らない。 */
    @Test
    fun aReadFinishingAfterMovingOnDoesNotMove() = runTest(StandardTestDispatcher()) {
        val player = load(1, 2, playing = true)
        val slow = CompletableDeferred<PlaybackState?>()
        answers[EpisodeId(3)] = slow
        open(player, items(3, 4), index = 0)
        assertEquals(listOf(EpisodeId(3)), reads)

        player.seekToNextMediaItem()
        settle()
        seeks.clear()
        slow.complete(taken(3))
        settle()

        assertEquals("4", inner.currentMediaItem?.mediaId)
        assertEquals(emptyList(), seeks)
    }

    /** 聴いている回の項目の差し替え（画像を載せる [EpisodeImageAttacher]）では読まない（同じ回に入り直しただけ）。 */
    @Test
    fun replacingTheCurrentItemOfTheSameEpisodeDoesNotRead() = runTest(StandardTestDispatcher()) {
        load(1, 2, playing = true)
        answers[EpisodeId(1)] = CompletableDeferred(taken(1))
        val current = inner.currentMediaItem!!
        val withArtwork = current.buildUpon()
            .setMediaMetadata(current.mediaMetadata.buildUpon().setArtworkData(byteArrayOf(1), MediaMetadata.PICTURE_TYPE_FRONT_COVER).build())
            .build()

        inner.replaceMediaItem(inner.currentMediaItemIndex, withArtwork)
        settle()

        assertEquals(emptyList(), reads)
        assertEquals(emptyList(), seeks)
    }
}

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
import dev.tseki.kikidame.domain.PlaybackStateRepository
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
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * 遷移で入った回の手元の保存位置への移動（[ResumeOnTransition]）は、DB を読み終える前に誰か（▶ の読み込み [ReadBeforePlayPlayer]、
 * 人のシーク）が位置を動かしていたら行わない。DB の読み出しと取得元の読み込みのどちらが先に終わっても、▶ で採った取得元の位置で鳴る。
 * 取得元の読み込みを待っている間に人が動かした位置も、取得元の位置で上書きしない（ADR 0020）。
 * 再生サービスと同じく、セッションに渡す包みと、中の ExoPlayer に付けた [ResumeOnTransition] をつなぐ。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class LocalSeekAfterMovedTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val inner: ExoPlayer = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setMediaSourceFactory(FakeMediaSourceFactory())
        .build()
    private val runtime = 30.minutes
    private val localPosition = 8.seconds
    private val serverPosition = 3.seconds

    /** 人がシークバーで動かした先。ExoPlayer の試しの音源は 10 秒なので、位置はどれもその内に置く。 */
    private val userPosition = 6.seconds

    /** 手元の保存位置。回 1・2 とも [localPosition]。 */
    private val stored = InMemoryPlaybackStateRepository(Clock.System)

    /** 回ごとの DB の読み出しの待ち。無い回はすぐ返す。 */
    private val dbGates = HashMap<EpisodeId, CompletableDeferred<Unit>>()

    /** 回ごとの取得元の読み込みの結果。無い回は取得元の値を採らない（null）。 */
    private val answers = HashMap<EpisodeId, CompletableDeferred<PlaybackState?>>()

    /** 中の ExoPlayer がシークした先（回と位置）。 */
    private val seeks = ArrayList<Pair<String?, Long>>()

    /** 読み出しを [dbGates] で止められる手元の保存位置。 */
    private val repository = object : PlaybackStateRepository by stored {
        override suspend fun get(episodeId: EpisodeId): PlaybackState? {
            dbGates[episodeId]?.await()
            return stored.get(episodeId)
        }
    }

    @After
    fun tearDown() = inner.release()

    private fun item(id: Long) = MediaItem.Builder()
        .setMediaId(EpisodeMediaItems.mediaId(EpisodeId(id)))
        .setUri("file:///tmp/$id.m4a")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(runtime.inWholeMilliseconds).build())
        .build()

    private fun items(vararg ids: Long) = ids.map(::item)

    private fun state(id: Long, position: Duration) = PlaybackState(EpisodeId(id), position, played = false, updatedAt = now)

    private fun TestScope.settle() = repeat(3) {
        runCurrent()
        TestPlayerRunHelper.run(inner).untilPendingCommandsAreFullyHandled()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** 回 1・2 を積み、回 1 で止めておく（または鳴らしておく）。シークの記録はここから始める。 */
    private fun TestScope.load(playing: Boolean): ReadBeforePlayPlayer {
        stored.states.value = mapOf(EpisodeId(1) to state(1, localPosition), EpisodeId(2) to state(2, localPosition))
        val refresh: suspend (EpisodeId) -> PlaybackState? = { id -> answers[id]?.await() }
        val player = ReadBeforePlayPlayer(inner, this, refresh)
        ResumeOnTransition(inner, repository, this, session = player, refresh = refresh).attach()
        player.setMediaItems(items(1, 2), 0, localPosition.inWholeMilliseconds)
        player.prepare()
        if (playing) player.play()
        settle()
        inner.addListener(
            object : Player.Listener {
                override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) seeks += newPosition.mediaItem?.mediaId to newPosition.positionMs
                }
            },
        )
        return player
    }

    /** 直した穴: 一時停止中に同じ並びの回を開いてすぐ ▶ し、取得元の読み込みが DB の読み出しより先に終わっても、取得元の位置で鳴る。 */
    @Test
    fun openingWhilePausedThenPlayingKeepsTheServerPositionWhenTheReadFinishesFirst() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }
        answers[EpisodeId(2)] = CompletableDeferred(state(2, serverPosition))

        player.setMediaItems(items(1, 2), 1, 0)
        player.play()
        settle()
        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
        db.complete(Unit)
        settle()

        assertEquals("2", inner.currentMediaItem?.mediaId)
        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** 今と変わらない: DB の読み出しが先に終わったとき（手元の位置へ移った後に取得元の値が届く）も、取得元の位置で鳴る。 */
    @Test
    fun openingWhilePausedThenPlayingMovesToTheServerPositionWhenTheDatabaseFinishesFirst() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(2)] = it }

        player.setMediaItems(items(1, 2), 1, 0)
        player.play()
        settle()
        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
        read.complete(state(2, serverPosition))
        settle()

        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** 今と変わらない: 取得元の値を採らなければ、DB の読み出しが後に終わっても手元の位置へ移る。 */
    @Test
    fun openingWhilePausedThenPlayingMovesToTheLocalPositionWhenTheServerIsNotTaken() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }

        player.setMediaItems(items(1, 2), 1, 0)
        player.play()
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
    }

    /** 一時停止中の次へも同じ道: 取得元の読み込みが先に終わっても、取得元の位置で鳴る。 */
    @Test
    fun movingNextWhilePausedThenPlayingKeepsTheServerPositionWhenTheReadFinishesFirst() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }
        answers[EpisodeId(2)] = CompletableDeferred(state(2, serverPosition))

        player.seekToNextMediaItem()
        player.play()
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2", inner.currentMediaItem?.mediaId)
        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
    }

    /** 今と変わらない: 一時停止中の次へで、取得元の値を採らなければ、DB の読み出しが ▶ の後に終わっても手元の位置へ移る。 */
    @Test
    fun movingNextWhilePausedThenPlayingMovesToTheLocalPositionWhenTheServerIsNotTaken() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        player.play()
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
    }

    /** 今と変わらない: 鳴らしているときの次へで、人がシークしなければ手元の位置へ移る。 */
    @Test
    fun movingNextWhilePlayingMovesToTheLocalPosition() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
    }

    /** 採った取得元の位置が先頭（遷移の直後の位置と同じ 0）でも、手元の位置で上書きしない。 */
    @Test
    fun aTakenPositionAtTheStartIsNotOverwritten() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }
        answers[EpisodeId(2)] = CompletableDeferred(state(2, Duration.ZERO))

        player.setMediaItems(items(1, 2), 1, 0)
        player.play()
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to 0L, seeks.last())
    }

    /** 鳴らしているときも、DB を読み終える前に人がシークしていたら、手元の位置へ戻さない。 */
    @Test
    fun aSeekWhileReadingTheDatabaseIsNotOverwrittenWhilePlaying() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to userPosition.inWholeMilliseconds, seeks.last())
    }

    /** ADR 0020: 遷移で入り、取得元の読み込みを待っている間に人がシークしたら、採ると決まっても取得元の位置へ移らない。 */
    @Test
    fun aSeekWhileReadingTheServerIsNotOverwritten() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        settle()
        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        read.complete(state(2, serverPosition))
        settle()

        assertEquals("2" to userPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** ADR 0020: 手元の保存位置を読み終える前のシークも、取得元の位置で上書きしない。 */
    @Test
    fun aSeekBeforeTheDatabaseIsReadIsNotOverwrittenByTheServer() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val db = CompletableDeferred<Unit>().also { dbGates[EpisodeId(2)] = it }
        answers[EpisodeId(2)] = CompletableDeferred(state(2, serverPosition))

        player.seekToNextMediaItem()
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        db.complete(Unit)
        settle()

        assertEquals("2" to userPosition.inWholeMilliseconds, seeks.last())
    }

    /** ADR 0020: 再生中の差し替えで入った回でも同じ。 */
    @Test
    fun aSeekWhileReadingAfterAReplaceIsNotOverwritten() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(3)] = it }

        player.setMediaItems(items(3, 4), 0, localPosition.inWholeMilliseconds)
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        read.complete(state(3, serverPosition))
        settle()

        assertEquals("3" to userPosition.inWholeMilliseconds, seeks.last())
    }

    /** 今と変わらない: 誰も動かしていなければ、手元の保存位置へ移った後でも取得元の位置へ移る。 */
    @Test
    fun theServerPositionIsTakenWhenNobodyMoved() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        settle()
        assertEquals("2" to localPosition.inWholeMilliseconds, seeks.last())
        read.complete(state(2, serverPosition))
        settle()

        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
    }

    /** ADR 0020: 読んでいる間に別の回へ移って戻ったのは「動かした」に数えない。前の読み込みで採った位置へ移る。 */
    @Test
    fun leavingAndReturningWhileReadingStillMovesToTheServerPosition() = runTest(StandardTestDispatcher()) {
        val player = load(playing = true)
        val first = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(2)] = it }

        player.seekToNextMediaItem()
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        player.seekToPreviousMediaItem()
        settle()
        // 入り直した後の読み込みは、前の読み込みが手元に入れた値と同じなので採らない
        answers[EpisodeId(2)] = CompletableDeferred<PlaybackState?>(value = null)
        player.seekToNextMediaItem()
        settle()
        first.complete(state(2, serverPosition))
        settle()

        assertEquals("2" to serverPosition.inWholeMilliseconds, seeks.last())
    }

    /** ADR 0020: ▶ の直前の読み込みを待っている間に人がシークしたら、読み終わりを待って、動かした位置から鳴らす。 */
    @Test
    fun aSeekWhileWaitingForPlayIsNotOverwritten() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(1)] = it }

        player.play()
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        assertFalse(inner.playWhenReady)
        read.complete(state(1, serverPosition))
        settle()

        assertEquals("1" to userPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** ADR 0020: ▶ を待っている間に別の回へ移って戻ったのは「動かした」に数えない。 */
    @Test
    fun leavingAndReturningWhileWaitingForPlayStillMovesToTheServerPosition() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        val read = CompletableDeferred<PlaybackState?>().also { answers[EpisodeId(1)] = it }

        player.play()
        settle()
        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        player.seekToNextMediaItem()
        settle()
        answers[EpisodeId(1)] = CompletableDeferred<PlaybackState?>(value = null)
        // 待っている間は包みの使えるコマンドが ▶ の時点のままで「前へ」が効かないので、回を指して戻る
        player.seekToDefaultPosition(0)
        settle()
        read.complete(state(1, serverPosition))
        settle()

        assertEquals("1" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }

    /** 対象外（ADR 0010 の決定 5 のまま）: ▶ を押す前に動かした位置は、▶ の直前に読んで採れば取得元の位置になる。 */
    @Test
    fun aSeekBeforePlayDoesNotPreventTakingTheServerPosition() = runTest(StandardTestDispatcher()) {
        val player = load(playing = false)
        answers[EpisodeId(1)] = CompletableDeferred(state(1, serverPosition))

        player.seekTo(userPosition.inWholeMilliseconds)
        settle()
        player.play()
        settle()

        assertEquals("1" to serverPosition.inWholeMilliseconds, seeks.last())
        assertTrue(inner.playWhenReady)
    }
}

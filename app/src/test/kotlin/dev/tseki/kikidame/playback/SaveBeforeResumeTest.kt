package dev.tseki.kikidame.playback

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.PlaybackSharingRules
import dev.tseki.kikidame.domain.PlaybackState
import dev.tseki.kikidame.domain.PlaybackStateRepository
import dev.tseki.kikidame.domain.SharedPlayState
import dev.tseki.kikidame.domain.SharedPlaybackRecord
import dev.tseki.kikidame.testing.InMemoryPlaybackStateRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * 別の回に入った直後、手元の保存位置へ移る前の位置（0）を、その回の再生位置として手元に保存しない。保存すると行が未送信になり、
 * 再生の共有の衝突の規則（[PlaybackSharingRules.decide]）で手元が勝って、ほかの端末で進めた位置へ移らない。
 * 再生サービスと同じく、[ReadBeforePlayPlayer]・中の ExoPlayer に付けた [PositionPersister] と [ResumeOnTransition] をつなぐ。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class SaveBeforeResumeTest {
    private val before = Instant.parse("2026-12-01T00:00:00Z")
    private val now = Instant.parse("2026-12-02T00:00:00Z")
    private val clock = object : Clock {
        override fun now(): Instant = this@SaveBeforeResumeTest.now
    }
    private val inner: ExoPlayer = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setMediaSourceFactory(longFakeMediaSourceFactory())
        .build()
    private val runtime = 30.minutes

    private val repo = InMemoryPlaybackStateRepository(clock)

    /** 未送信の回。Room の実装と同じく、位置か再生済みが変わったら立てる。 */
    private val pending = HashSet<EpisodeId>()

    /** 回ごとの取得元の値。無い回は、手元の値をそのまま映した（変わっていない）とみなす。 */
    private val server = HashMap<EpisodeId, SharedPlayState>()

    /** 回ごとの「最後に見た取得元の値」。 */
    private val lastSeen = HashMap<EpisodeId, SharedPlayState>()

    /** 回ごとの、手元の読み出しを止める栓。 */
    private val gates = HashMap<EpisodeId, CompletableDeferred<Unit>>()

    private val repository = object : PlaybackStateRepository by repo {
        override suspend fun get(episodeId: EpisodeId): PlaybackState? {
            gates[episodeId]?.await()
            return repo.get(episodeId)
        }

        override suspend fun update(episodeId: EpisodeId, transform: (PlaybackState) -> PlaybackState): PlaybackState {
            val old = repo.get(episodeId)
            val next = repo.update(episodeId, transform)
            val new = repo.get(episodeId)
            if (new != null && (old == null || old.position != new.position || old.played != new.played)) pending += episodeId
            return next
        }
    }

    /** 取得元の読み込み。ネットワークを挟むので遅れて返り、そのときの手元の行で決める。 */
    private suspend fun refresh(id: EpisodeId): PlaybackState? {
        delay(100.milliseconds)
        val value = server[id] ?: return null
        val record = SharedPlaybackRecord(repo.get(id), id in pending, lastSeen[id])
        val decision = PlaybackSharingRules.decide(record, value) as? PlaybackSharingRules.Decision.TakeShared ?: return null
        val taken = PlaybackSharingRules.taken(id, record.local, decision.shared, now) ?: return null
        repo.states.value = repo.states.value + (id to taken)
        pending -= id
        return taken
    }

    @After
    fun tearDown() = inner.release()

    private fun item(id: Long) = MediaItem.Builder()
        .setMediaId(EpisodeMediaItems.mediaId(EpisodeId(id)))
        .setUri("file:///tmp/$id.m4a")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(runtime.inWholeMilliseconds).build())
        .build()

    /** 手元に、取得元と一致した（未送信でない）保存位置がある。 */
    private fun saved(id: Long, position: Duration) {
        val state = PlaybackState(EpisodeId(id), position, played = false, updatedAt = before)
        repo.states.value = repo.states.value + (state.episodeId to state)
        lastSeen[state.episodeId] = SharedPlayState.of(state)
    }

    private fun local(id: Long) = repo.states.value[EpisodeId(id)]

    private fun TestScope.settle() = repeat(3) {
        runCurrent()
        TestPlayerRunHelper.run(inner).untilPendingCommandsAreFullyHandled()
        shadowOf(Looper.getMainLooper()).idle()
        advanceTimeBy(200.milliseconds)
    }

    /** 1〜3 の回を積んで [index] 番目を鳴らし、セッションに渡す包みを返す。 */
    private fun TestScope.playing(index: Int = 0): ReadBeforePlayPlayer {
        val player = ReadBeforePlayPlayer(inner, this) { refresh(it) }
        val resume = ResumeOnTransition(inner, repository, this, session = player, refresh = { refresh(it) })
        PositionPersister(inner, repository, clock, playerScope = backgroundScope, persistScope = this, isResumePending = resume::isResumePending)
            .attach()
        resume.attach()
        player.setMediaItems(listOf(item(1), item(2), item(3)), index, 0)
        player.prepare()
        player.play()
        TestPlayerRunHelper.run(inner).untilState(Player.STATE_READY)
        settle()
        assertTrue(inner.isPlaying)
        return player
    }

    private fun assertPlayingAt(expected: Duration) {
        val position = inner.currentPosition.milliseconds
        assertTrue(position >= expected && position < expected + 30.seconds, "expected about $expected but was $position")
    }

    private fun TestScope.entersNewerServerPosition(from: Int, to: Long, move: (ReadBeforePlayPlayer) -> Unit) {
        saved(to, 8.minutes)
        server[EpisodeId(to)] = SharedPlayState(12.minutes, played = false, lastPlayedAt = before + 1.minutes)
        val player = playing(from)

        move(player)
        settle()

        assertEquals("$to", inner.currentMediaItem?.mediaId)
        assertPlayingAt(12.minutes)
        assertEquals(12.minutes, local(to)?.position)
    }

    @Test
    fun givenNewerServerPositionWhenSkippingToNextThenMovesThere() = runTest(StandardTestDispatcher()) {
        entersNewerServerPosition(from = 0, to = 2) { it.seekToNextMediaItem() }
    }

    @Test
    fun givenNewerServerPositionWhenSkippingToPreviousThenMovesThere() = runTest(StandardTestDispatcher()) {
        entersNewerServerPosition(from = 2, to = 2) { it.seekToPreviousMediaItem() }
    }

    @Test
    fun givenNewerServerPositionWhenOpeningInTheSameQueueThenMovesThere() = runTest(StandardTestDispatcher()) {
        entersNewerServerPosition(from = 0, to = 2) { it.setMediaItems(listOf(item(1), item(2), item(3)), 1, 0) }
    }

    @Test
    fun givenUnchangedServerWhenEnteringThenPlaysFromTheSavedPositionWithoutOverwritingIt() = runTest(StandardTestDispatcher()) {
        saved(2, 8.minutes)
        server[EpisodeId(2)] = lastSeen.getValue(EpisodeId(2))
        val player = playing()

        player.seekToNextMediaItem()
        settle()

        assertPlayingAt(8.minutes)
        assertEquals(PlaybackState(EpisodeId(2), 8.minutes, played = false, updatedAt = before), local(2))
    }

    @Test
    fun givenNotYetResumedWhenSkippingAgainThenKeepsThePassedEpisodesPosition() = runTest(StandardTestDispatcher()) {
        saved(2, 8.minutes)
        val player = playing()
        gates[EpisodeId(2)] = CompletableDeferred()

        player.seekToNextMediaItem()
        settle()
        player.seekToNextMediaItem()
        settle()
        gates.getValue(EpisodeId(2)).complete(Unit)
        settle()

        assertEquals("3", inner.currentMediaItem?.mediaId)
        assertEquals(PlaybackState(EpisodeId(2), 8.minutes, played = false, updatedAt = before), local(2))
    }

    /** 保存位置へ移った後は、今までどおり一時停止で保存する。 */
    @Test
    fun savesOnPauseAfterResuming() = runTest(StandardTestDispatcher()) {
        saved(2, 8.minutes)
        val player = playing()
        player.seekToNextMediaItem()
        settle()

        player.pause()
        settle()

        assertEquals(now, local(2)?.updatedAt)
    }

    /** 保存位置が末尾付近の回は移らずに先頭から鳴る。その後の一時停止は保存する。 */
    @Test
    fun savesOnPauseWhenThereIsNothingToResume() = runTest(StandardTestDispatcher()) {
        saved(2, 29.minutes)
        val player = playing()
        player.seekToNextMediaItem()
        settle()

        player.pause()
        settle()

        assertNotEquals(29.minutes, local(2)?.position)
    }

    /** 保存位置を読み終える前に人が動かした位置は、その回の位置として保存する。 */
    @Test
    fun savesAPositionMovedByHandBeforeResuming() = runTest(StandardTestDispatcher()) {
        saved(2, 8.minutes)
        val player = playing()
        gates[EpisodeId(2)] = CompletableDeferred()
        player.seekToNextMediaItem()
        settle()

        player.seekTo(3.minutes.inWholeMilliseconds)
        player.pause()
        settle()
        gates.getValue(EpisodeId(2)).complete(Unit)
        settle()

        val position = local(2)!!.position
        assertTrue(position >= 3.minutes && position < 3.minutes + 30.seconds, "was $position")
    }
}

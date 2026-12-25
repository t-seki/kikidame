package dev.tseki.kikidame.playback

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.data.repository.PendingPlayback
import dev.tseki.kikidame.domain.EpisodeId
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** 一時停止などの後に未送信の回を送る（再生の共有、ADR 0010 の決定 5）。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class PlaybackSharePusherTest {
    private val player = FakePlayer()
    /** Room の Flow と同じく、中身が同じ一覧ももう一度流れる（StateFlow だと流れない）。 */
    private val pending = MutableSharedFlow<List<PendingPlayback>>(replay = 1).apply { tryEmit(emptyList()) }
    private val sent = ArrayList<Pair<List<Long>, Set<EpisodeId>>>()
    private val runtime = 30.minutes
    private var sendFailure: Exception? = null

    /** 本番と同じ型の未送信の回。[version] が変われば、手元の状態が新しい更新時刻で書かれた扱い。 */
    private fun row(episode: Long, version: Int = 0) =
        PendingPlayback(EpisodeId(episode), Instant.parse("2026-09-16T01:00:00Z") + version.minutes)

    private fun emit(vararg rows: PendingPlayback) = assertTrue(pending.tryEmit(rows.toList()))

    private fun item(id: Long) = MediaItem.Builder()
        .setMediaId(EpisodeMediaItems.mediaId(EpisodeId(id)))
        .setUri("file:///tmp/$id.m4a")
        .setMediaMetadata(MediaMetadata.Builder().setDurationMs(runtime.inWholeMilliseconds).build())
        .build()

    private fun TestScope.setup(): PlaybackSharePusher {
        player.setPlaylist(listOf(item(1), item(2)), listOf(runtime.inWholeMilliseconds, runtime.inWholeMilliseconds))
        player.update { setPlaybackState(Player.STATE_READY) }
        return PlaybackSharePusher(
            player = player,
            scope = this,
            sendScope = this,
            pending = pending,
            send = { rows, except ->
                sent += rows.map { it.episodeId.value } to except
                sendFailure?.let { throw it }
            },
        ).also { it.attach() }
    }

    private fun play(playing: Boolean) = player.update { setPlayWhenReady(playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) }

    @Test
    fun theEpisodeBeingPlayedIsSentWhenPaused() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        play(true)
        runCurrent()
        // 再生中の定期保存で未送信になっても、鳴っている間は送らない
        emit(row(1))
        runCurrent()
        assertEquals(emptyList(), sent)

        play(false)
        runCurrent()

        assertEquals(listOf(listOf(1L) to emptySet<EpisodeId>()), sent)
        pusher.detach()
    }

    @Test
    fun aManualToggleOfAnotherEpisodeIsSentWhilePlaying() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        play(true)
        runCurrent()

        emit(row(1), row(2))
        runCurrent()

        assertEquals(listOf(listOf(2L) to setOf(EpisodeId(1))), sent)
        pusher.detach()
    }

    /** Given 鳴っていない未送信の回があり 1 度送った、When 手元の状態が変わらないまま未送信の一覧がもう一度流れる、Then 送り直さない */
    @Test
    fun theSamePendingListIsNotSentAgain() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        emit(row(2))
        runCurrent()

        emit(row(2))
        runCurrent()

        assertEquals(1, sent.size)
        pusher.detach()
    }

    /** Given 鳴っていない未送信の回があり 1 度送った、When 同じ回の手元の状態が新しい更新時刻で書かれる、Then もう一度送る */
    @Test
    fun aNewerWriteOfTheSameEpisodeIsSentAgain() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        emit(row(2))
        runCurrent()

        emit(row(2, version = 1))
        runCurrent()

        assertEquals(2, sent.size)
        pusher.detach()
    }

    /** Given 未送信の回を送るのに失敗した、When 顔ぶれが変わらない、Then 送り直さず、未送信のまま残る */
    @Test
    fun aFailedSendIsNotRetriedWhileTheListStaysTheSame() = runTest(StandardTestDispatcher()) {
        sendFailure = IllegalStateException("send failed")
        val pusher = setup()
        emit(row(2))
        runCurrent()

        emit(row(2))
        runCurrent()

        assertEquals(1, sent.size)
        pusher.detach()
    }

    /** Given ある回が鳴っている、When その回の位置が定期保存される、Then 送らない */
    @Test
    fun periodicSavesOfThePlayingEpisodeAreNotSent() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        play(true)
        runCurrent()

        for (version in 0..2) {
            emit(row(1, version))
            runCurrent()
        }

        assertEquals(emptyList(), sent)
        pusher.detach()
    }

    /** 鳴っている回が変わっただけで、送る顔ぶれが同じなら送り直さない。 */
    @Test
    fun startingAnotherEpisodeDoesNotResendTheSameList() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        emit(row(2))
        runCurrent()

        play(true)
        runCurrent()

        assertEquals(1, sent.size)
        pusher.detach()
    }

    @Test
    fun movingToTheNextEpisodeSendsThePreviousOne() = runTest(StandardTestDispatcher()) {
        val pusher = setup()
        play(true)
        runCurrent()
        emit(row(1))
        runCurrent()

        player.seekToNextMediaItem()
        player.update { }
        runCurrent()

        assertEquals(listOf(listOf(1L) to setOf(EpisodeId(2))), sent)
        pusher.detach()
    }
}

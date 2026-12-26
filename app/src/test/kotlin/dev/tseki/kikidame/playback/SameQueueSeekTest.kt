package dev.tseki.kikidame.playback

import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.test.utils.FakeMediaSourceFactory
import androidx.media3.test.utils.TestExoPlayerBuilder
import androidx.media3.test.utils.robolectric.TestPlayerRunHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.testing.InMemoryPlaybackStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.time.Clock

/** セッションに渡すプレイヤー（[PlaybackStartPosition]）は、今のキューと同じ並びの `setMediaItems` を、差し替えずに seek に替える。 */
@RunWith(AndroidJUnit4::class)
class SameQueueSeekTest {
    private val inner: ExoPlayer = TestExoPlayerBuilder(ApplicationProvider.getApplicationContext())
        .setMediaSourceFactory(FakeMediaSourceFactory())
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val player = PlaybackStartPosition(inner, InMemoryPlaybackStateRepository(Clock.System), scope) { null }

    /** 中の ExoPlayer の遷移の理由と、キューの差し替え・増減の回数。 */
    private val transitions = mutableListOf<Int>()
    private var playlistChanges = 0

    @After
    fun tearDown() {
        scope.cancel()
        player.release()
    }

    private fun item(id: Int, title: String = "queued") = MediaItem.Builder()
        .setMediaId("$id")
        .setUri("file:///tmp/$id.m4a")
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
        .build()

    /** 呼び出し側（再生画面・Auto）が組み直した項目。中身で積んである項目と見分けられるようにする。 */
    private fun rebuilt(vararg ids: Int) = ids.map { item(it, title = "rebuilt") }

    private fun settle() {
        TestPlayerRunHelper.run(inner).untilPendingCommandsAreFullyHandled()
        shadowOf(Looper.getMainLooper()).idle()
    }

    /** [ids] を積んで [index] 番目を用意し、そこからの変化を記録する。 */
    private fun load(vararg ids: Int, index: Int = 0) {
        inner.setMediaItems(ids.map { item(it) }, index, 0)
        inner.prepare()
        settle()
        inner.addListener(
            object : Player.Listener {
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    transitions += reason
                }

                override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) playlistChanges++
                }
            },
        )
    }

    private fun items() = (0 until inner.mediaItemCount).map(inner::getMediaItemAt)

    @Test
    fun theSameQueueSeeksToTheTargetWithoutReplacingTheItems() {
        load(4, 11, 18)
        val queued = items()

        player.setMediaItems(rebuilt(4, 11, 18), 2, 3_000)
        settle()

        assertEquals("18", inner.currentMediaItem?.mediaId)
        assertEquals(3_000, inner.currentPosition)
        assertEquals(listOf(Player.MEDIA_ITEM_TRANSITION_REASON_SEEK), transitions)
        assertEquals(0, playlistChanges)
        queued.forEachIndexed { index, item -> assertSame(item, inner.getMediaItemAt(index)) }
        assertEquals("18", player.currentMediaItem?.mediaId)
    }

    /** 呼び出し側が並びを組んだ後、届く前に、目当て（18）より前へ項目が足された。 */
    @Test
    fun reachesTheTargetWhenAnItemWasAddedBeforeItInTheMeantime() {
        load(4, 11, 18)
        val built = rebuilt(4, 11, 18)
        inner.addMediaItem(1, item(7))

        player.setMediaItems(built, 2, 3_000)
        settle()

        assertEquals("18", inner.currentMediaItem?.mediaId)
        assertEquals(3_000, inner.currentPosition)
    }

    /** 同じく、目当てより前の項目が外された。 */
    @Test
    fun reachesTheTargetWhenAnItemBeforeItWasRemovedInTheMeantime() {
        load(4, 11, 18, 25)
        val built = rebuilt(4, 11, 18, 25)
        inner.removeMediaItem(1)

        player.setMediaItems(built, 2, 3_000)
        settle()

        assertEquals("18", inner.currentMediaItem?.mediaId)
        assertEquals(3_000, inner.currentPosition)
    }

    /** 開始の index の指定が無いものは、並びが同じでも seek に替えない（差し替わって先頭から）。 */
    @Test
    fun anUnsetStartIndexIsPassedThroughAsAReplacement() {
        load(4, 11, 18, index = 1)

        player.setMediaItems(rebuilt(4, 11, 18))
        settle()

        assertEquals("4", inner.currentMediaItem?.mediaId)
        val defaultPositionMs = inner.currentTimeline.getWindow(0, Timeline.Window()).defaultPositionMs
        assertEquals(defaultPositionMs, inner.currentPosition)
        assertEquals(listOf(Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED), transitions)
        assertEquals(listOf("rebuilt", "rebuilt", "rebuilt"), items().map { it.mediaMetadata.title.toString() })
    }
}

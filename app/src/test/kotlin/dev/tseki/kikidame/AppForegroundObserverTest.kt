package dev.tseki.kikidame

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import dev.tseki.kikidame.download.DownloadNotice
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineScope
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppForegroundObserverTest {
    private val owner = object : LifecycleOwner {
        override val lifecycle: Lifecycle get() = error("unused")
    }

    /** 前面に出ると、ダウンロードの通知が消えて数え直される。前面にあるかも書き換える。 */
    @Test
    fun comingToTheForegroundClearsTheDownloadNotification() = runTest {
        val foreground = AppForeground()
        val noticed = FakeDownloadNoticeRepository().apply { add(1) }
        val notifier = RecordingDownloadNotifier()
        val notice = DownloadNotice(noticed, notifier, foreground)
        notice.post()
        var appStarts = 0
        val observer = AppForegroundObserver(foreground, CoroutineScope(UnconfinedTestDispatcher(testScheduler)), notice) { appStarts++ }

        observer.onStart(owner)

        assertTrue(foreground.isForeground)
        assertNull(notifier.showing)
        assertEquals(emptyList(), noticed.episodes)
        assertEquals(1, appStarts)

        observer.onStop(owner)

        assertFalse(foreground.isForeground)
    }
}

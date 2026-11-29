package dev.tseki.kikidame.download

import dev.tseki.kikidame.AppForeground
import dev.tseki.kikidame.R
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.text.UiText
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** ダウンロードの通知の溜め方と中身。 */
class DownloadNoticeTest {
    private val repository = FakeDownloadNoticeRepository()
    private val notifier = RecordingDownloadNotifier()
    private val foreground = AppForeground()
    private val notice = DownloadNotice(repository, notifier, foreground)

    private fun title(count: Int) = UiText.Plural(R.plurals.download_notification_title, count)

    private fun line(id: Long) = UiText.Res(R.string.download_notification_line, "番組", "回 $id")

    @Test
    fun episodesSinceLeavingTheForegroundAddUpInOneNotification() = runTest {
        repository.add(1)
        notice.post()
        assertEquals(title(1), notifier.showing?.title)

        repository.add(2)
        notice.post()
        assertEquals(DownloadNotificationContent(title(2), listOf(line(1), line(2))), notifier.showing)
    }

    @Test
    fun clearingRemovesTheNotificationAndStartsCountingFromZero() = runTest {
        repository.add(1)
        notice.post()

        notice.clear()
        assertNull(notifier.showing)

        repository.add(2)
        notice.post()
        assertEquals(DownloadNotificationContent(title(1), listOf(line(2))), notifier.showing)
    }

    /** 払っても数え直さず、次に落ちた分では払う前の分も合わせて出し直す。何も落ちていなければ出し直さない。 */
    @Test
    fun aSwipedNotificationComesBackOnlyWithANewEpisode() = runTest {
        repository.add(1)
        notice.post()
        notifier.swipeAway()

        notice.post()
        assertNull(notifier.showing)

        repository.add(2)
        notice.post()
        assertEquals(title(2), notifier.showing?.title)
    }

    @Test
    fun nothingLeftOnTheDeviceRemovesTheNotification() = runTest {
        repository.add(1)
        notice.post()

        repository.episodes.clear()
        notice.post()

        assertNull(notifier.showing)
        assertEquals(1, notifier.shown.size)
    }

    @Test
    fun nothingIsShownWhileInTheForeground() = runTest {
        repository.add(1)
        foreground.isForeground = true
        notice.post()

        assertEquals(emptyList(), notifier.shown)
    }

    /** 許可が無くて出せなかった分は、出したことにしない。 */
    @Test
    fun episodesThatCouldNotBeShownAreStillPending() = runTest {
        notifier.allowed = false
        repository.add(1)
        notice.post()
        assertEquals(listOf(false), repository.episodes.map { it.posted })

        notifier.allowed = true
        notice.post()
        assertEquals(title(1), notifier.showing?.title)
    }

    @Test
    fun upToFiveLinesWithoutTheMoreLine() = runTest {
        (1L..5L).forEach(repository::add)
        notice.post()

        assertEquals(DownloadNotificationContent(title(5), (1L..5L).map(::line)), notifier.showing)
    }

    @Test
    fun sixOrMoreAddsOneLineWithTheRest() = runTest {
        (1L..8L).forEach(repository::add)
        notice.post()

        assertEquals(
            DownloadNotificationContent(title(8), (1L..5L).map(::line) + UiText.Plural(R.plurals.download_notification_more, 3)),
            notifier.showing,
        )
    }
}

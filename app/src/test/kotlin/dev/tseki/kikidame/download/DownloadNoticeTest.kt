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

    // ===== 裏の同期の後の組み直し =====

    /** 回を [ids] の分だけ溜めて、通知に出す。 */
    private suspend fun posted(vararg ids: Long) {
        ids.forEach(repository::add)
        notice.post()
    }

    /** 手元から消える（本物の `listNoticed` は消えた回と固定の回を返さない）。 */
    private fun disappear(vararg ids: Long) {
        repository.episodes.removeAll { it.episodeId.value in ids }
    }

    @Test
    fun rebuildingReplacesWithTheRemainingEpisodesAndKeepsTheTime() = runTest {
        posted(1, 2)
        val postedAt = notifier.current()!!.postedAt

        disappear(1)
        notice.rebuild()

        assertEquals(DownloadNotificationContent(title(1), listOf(line(2))), notifier.showing)
        assertEquals(ShownDownloadNotification(episodeCount = 1, postedAt = postedAt), notifier.current())
    }

    @Test
    fun rebuildingDoesNotBringBackASwipedNotification() = runTest {
        posted(1, 2)
        notifier.swipeAway()

        disappear(1)
        notice.rebuild()

        assertNull(notifier.showing)
        assertEquals(1, notifier.shown.size)
    }

    @Test
    fun rebuildingLeavesTheNotificationAloneWhenNoEpisodeIsGone() = runTest {
        posted(1, 2)

        notice.rebuild()

        assertEquals(1, notifier.shown.size)
    }

    @Test
    fun rebuildingWithoutAnyPostedEpisodeLeftRemovesTheNotification() = runTest {
        posted(1)

        disappear(1)
        notice.rebuild()

        assertNull(notifier.showing)
    }

    /** まだ通知に出していない回は、次の [DownloadNotice.post] で足す。 */
    @Test
    fun rebuildingDoesNotIncludePendingEpisodes() = runTest {
        posted(1, 2)
        repository.add(3)
        disappear(1)

        notice.rebuild()

        assertEquals(DownloadNotificationContent(title(1), listOf(line(2))), notifier.showing)
        assertEquals(listOf(true, false), repository.episodes.map { it.posted })
    }

    /** まだ通知に出していない回が残っていても、通知に出した回が無くなれば消す。 */
    @Test
    fun rebuildingRemovesTheNotificationEvenWithPendingEpisodesLeft() = runTest {
        posted(1)
        repository.add(2)
        disappear(1)

        notice.rebuild()

        assertNull(notifier.showing)
    }

    @Test
    fun rebuildingDoesNothingWhileInTheForeground() = runTest {
        posted(1, 2)
        disappear(1, 2)
        foreground.isForeground = true

        notice.rebuild()

        assertEquals(title(2), notifier.showing?.title)
    }

    /** 組み直しは数える回を変えないので、払った後に新しい回が落ちたら、払う前の分（手元にある回）も合わせて出す。 */
    @Test
    fun afterRebuildingASwipedNotificationTheNextEpisodeComesWithTheEarlierOnes() = runTest {
        posted(1, 2, 3)
        notifier.swipeAway()
        disappear(1)
        notice.rebuild()

        repository.add(4)
        notice.post()

        assertEquals(DownloadNotificationContent(title(3), listOf(line(2), line(3), line(4))), notifier.showing)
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

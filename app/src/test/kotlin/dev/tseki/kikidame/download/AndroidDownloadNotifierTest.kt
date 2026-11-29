package dev.tseki.kikidame.download

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.R
import dev.tseki.kikidame.sync.AndroidSyncFailureNotifier
import dev.tseki.kikidame.text.UiText
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Android の通知に組み立てる所。Hilt の `Application` は要らないので、素の [Application] で動かす。 */
@RunWith(AndroidJUnit4::class)
@Config(application = Application::class, qualifiers = "ja")
class AndroidDownloadNotifierTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val content = DownloadNotificationContent(
        UiText.Plural(R.plurals.download_notification_title, 6),
        listOf(UiText.Res(R.string.download_notification_line, "番組", "回 1"), UiText.Plural(R.plurals.download_notification_more, 1)),
    )

    private fun grant() = shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)

    @Test
    fun showsAQuietInboxNotificationOnItsOwnChannel() {
        grant()
        assertTrue(AndroidDownloadNotifier(context).show(content, 6))
        assertTrue(AndroidSyncFailureNotifier(context).show(UiText.Res(R.string.sync_error_unreachable)))

        val posted = shadowOf(manager).allNotifications
        assertEquals(2, posted.size, "the two notifications do not replace each other")
        val notification = posted.single { it.channelId == "downloads" }
        assertEquals("6 回をダウンロードしました", notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(
            listOf("番組: 回 1", "ほか 1 回"),
            notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)!!.map { it.toString() },
        )
        assertNotNull(notification.contentIntent)
        assertNull(notification.deleteIntent)
        val channel = manager.getNotificationChannel("downloads")
        assertEquals("ダウンロード", channel.name.toString())
        assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
    }

    @Test
    fun cancelRemovesOnlyTheDownloadNotification() {
        grant()
        AndroidSyncFailureNotifier(context).show(UiText.Res(R.string.sync_error_unreachable))
        val notifier = AndroidDownloadNotifier(context)
        notifier.show(content, 6)

        notifier.cancel()

        assertEquals(listOf("sync"), shadowOf(manager).allNotifications.map { it.channelId })
    }

    @Test
    fun currentIsNullWhileTheDownloadNotificationIsNotShown() {
        grant()
        AndroidSyncFailureNotifier(context).show(UiText.Res(R.string.sync_error_unreachable))
        val notifier = AndroidDownloadNotifier(context)
        assertNull(notifier.current(), "another notification is not the download one")

        notifier.show(content, 6)
        notifier.cancel()

        assertNull(notifier.current())
    }

    @Test
    fun currentReadsTheCountAndTimeOfTheShownNotification() {
        grant()
        val notifier = AndroidDownloadNotifier(context)

        notifier.show(content, 6, postedAt = 1_000L)

        assertEquals(ShownDownloadNotification(episodeCount = 6, postedAt = 1_000L), notifier.current())
    }

    @Test
    fun replacingWithTheEarlierTimeKeepsIt() {
        grant()
        val notifier = AndroidDownloadNotifier(context)
        notifier.show(content, 6, postedAt = 1_000L)

        notifier.show(content, 5, postedAt = notifier.current()!!.postedAt)

        val notification = shadowOf(manager).allNotifications.single()
        assertEquals(1_000L, notification.`when`)
        assertEquals(ShownDownloadNotification(episodeCount = 5, postedAt = 1_000L), notifier.current())
    }

    @Test
    fun showsNothingWithoutThePermission() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertFalse(AndroidDownloadNotifier(context).show(content, 6))
        assertEquals(emptyList(), shadowOf(manager).allNotifications)
    }
}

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
        assertTrue(AndroidDownloadNotifier(context).show(content))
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
        notifier.show(content)

        notifier.cancel()

        assertEquals(listOf("sync"), shadowOf(manager).allNotifications.map { it.channelId })
    }

    @Test
    fun showsNothingWithoutThePermission() {
        shadowOf(context).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)

        assertFalse(AndroidDownloadNotifier(context).show(content))
        assertEquals(emptyList(), shadowOf(manager).allNotifications)
    }
}

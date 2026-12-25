package dev.tseki.kikidame.sync

import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SessionRepository
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.testing.RecordingSyncFailureNotifier
import dev.tseki.kikidame.testing.fakeDownloadNotice
import dev.tseki.kikidame.text.UiText
import kotlinx.coroutines.test.runTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpiredSessionCleanupTest {
    /** 通知はログアウトより先に消す（ログアウトすると画面が移り、呼ぶ側のコルーチンが取り消されうる）。 */
    @Test
    fun clearsBothNotificationsBeforeSigningOut() = runTest {
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val noticed = FakeDownloadNoticeRepository().apply { add(1) }
        val downloadNotifier = RecordingDownloadNotifier()
        val downloadNotice = fakeDownloadNotice(noticed, downloadNotifier)
        downloadNotice.post()
        val session = FakeSessionRepository()
        var clearedAtSignOut = false
        val observing = object : SessionRepository by session {
            override suspend fun signOut() {
                clearedAtSignOut = notifier.showing == null && downloadNotifier.showing == null && noticed.episodes.isEmpty()
                session.signOut()
            }
        }

        ExpiredSessionCleanup(notifier, downloadNotice, observing).run()

        assertTrue(clearedAtSignOut)
        assertNull(notifier.showing)
        assertNull(downloadNotifier.showing)
        assertEquals(emptyList(), noticed.episodes)
        assertTrue(session.signedOut)
    }
}

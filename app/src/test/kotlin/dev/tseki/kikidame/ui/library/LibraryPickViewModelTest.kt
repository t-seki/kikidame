package dev.tseki.kikidame.ui.library

import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.sync.ExpiredSessionCleanup
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.testing.RecordingSyncFailureNotifier
import dev.tseki.kikidame.testing.fakeDownloadNotice
import dev.tseki.kikidame.testing.idleLibraryRefresher
import dev.tseki.kikidame.text.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryPickViewModelTest {
    private val dispatcher = UnconfinedTestDispatcher()

    @Before
    fun setMain() = Dispatchers.setMain(dispatcher)

    @After
    fun resetMain() = Dispatchers.resetMain()

    /**
     * Given 同期の失敗の通知とダウンロードの通知が出ている、When ライブラリの一覧の取得で認証が切れる、
     * Then 両方の通知と溜めた分が消え、ログアウトする。
     */
    @Test
    fun unauthorizedClearsBothNotifications() = runTest(dispatcher) {
        val session = FakeSessionRepository().apply { listLibrariesError = SourceException.Unauthorized() }
        val syncFailureNotifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val noticed = FakeDownloadNoticeRepository().apply { add(1) }
        val downloadNotifier = RecordingDownloadNotifier()
        val downloadNotice = fakeDownloadNotice(noticed, downloadNotifier)
        downloadNotice.post()

        val cleanup = ExpiredSessionCleanup(syncFailureNotifier, downloadNotice, session)
        LibraryPickViewModel(session, idleLibraryRefresher(backgroundScope, session), cleanup)

        assertTrue(session.signedOut)
        assertNull(syncFailureNotifier.showing)
        assertNull(downloadNotifier.showing)
        assertEquals(emptyList(), noticed.episodes)
    }
}

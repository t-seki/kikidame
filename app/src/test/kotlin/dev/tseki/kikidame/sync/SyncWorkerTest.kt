package dev.tseki.kikidame.sync

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import dev.tseki.kikidame.AppForeground
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.LibraryRefreshRepository
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.domain.RefreshResult
import dev.tseki.kikidame.domain.ScanProgress
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SyncOutcome
import dev.tseki.kikidame.download.DownloadNotice
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.testing.FakeAppSettingsRepository
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.FakeDownloadRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.testing.RecordingSyncFailureNotifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals
import kotlin.time.Clock

/** 裏の同期の Worker が、同期がどう終わっても、その後にダウンロードの通知を引き直すこと。 */
@RunWith(AndroidJUnit4::class)
class SyncWorkerTest {
    private val noticed = FakeDownloadNoticeRepository()
    private val noticeNotifier = RecordingDownloadNotifier()
    private val downloadNotice = DownloadNotice(noticed, noticeNotifier, AppForeground())
    private val session = FakeSessionRepository()

    /** 全走査で [refreshing] を走らせる。 */
    private class Repository(val refreshing: () -> RefreshResult) : LibraryRefreshRepository {
        override suspend fun refresh(
            excluded: () -> Set<EpisodeId>,
            onProgress: (ScanProgress) -> Unit,
            onEnqueued: (Int) -> Unit,
        ): RefreshResult = refreshing()

        override suspend fun syncProgram(programId: ProgramId, excluded: Set<EpisodeId>): RefreshResult? = error("not used")
    }

    private fun TestScope.worker(repository: Repository, metered: Boolean = false): SyncWorker {
        val failureNotifier = RecordingSyncFailureNotifier()
        val refresher = LibraryRefresher(
            repository, session, FakeDownloadRepository(), FakeAppSettingsRepository(wifiOnly = true),
            object : NetworkStatus {
                override fun isMetered() = metered
            },
            NowPlaying(), {},
            failureNotifier, downloadNotice, ExpiredSessionCleanup(failureNotifier, downloadNotice, session), Clock.System, this as CoroutineScope,
        )
        return TestListenableWorkerBuilder<SyncWorker>(ApplicationProvider.getApplicationContext())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    SyncWorker(appContext, workerParameters, refresher, session, failureNotifier, downloadNotice, Clock.System)
            })
            .build()
    }

    /** 2 回を通知に出し、その後で 1 回が手元から消えた状態にする。引き直しが走れば、通知は 1 回になる。 */
    private suspend fun showTwoAndLoseOne() {
        noticed.add(1)
        noticed.add(2)
        downloadNotice.post()
        noticed.episodes.removeAll { it.episodeId == EpisodeId(1) }
    }

    private fun assertRebuilt() = assertEquals(1, noticeNotifier.current()?.episodeCount)

    @Test
    fun rebuildsTheNoticeAfterTheSyncSucceeds() = runTest {
        noticed.add(1)
        noticed.add(2)
        downloadNotice.post()
        // 同期の中で手元から消える（引き直しが同期より後に走ることも確かめる）
        val repository = Repository {
            noticed.episodes.removeAll { it.episodeId == EpisodeId(1) }
            RefreshResult(1, 1, 0, 0, Clock.System.now())
        }

        assertEquals(ListenableWorker.Result.success(), worker(repository).doWork())

        assertEquals(listOf(SyncOutcome.Succeeded), session.syncAttempts.map { it.outcome })
        assertRebuilt()
    }

    @Test
    fun rebuildsTheNoticeAfterTheSyncFails() = runTest {
        showTwoAndLoseOne()

        worker(Repository { throw SourceException.Unreachable() }).doWork()

        assertEquals(listOf(SyncOutcome.Unreachable), session.syncAttempts.map { it.outcome })
        assertRebuilt()
    }

    @Test
    fun rebuildsTheNoticeAfterTheSyncIsSkippedOffWifi() = runTest {
        showTwoAndLoseOne()

        worker(Repository { error("not reached") }, metered = true).doWork()

        assertEquals(listOf(SyncOutcome.SkippedNotOnWifi), session.syncAttempts.map { it.outcome })
        assertRebuilt()
    }
}

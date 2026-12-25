package dev.tseki.kikidame.sync

import app.cash.turbine.test
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.LibraryRefreshRepository
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.RefreshResult
import dev.tseki.kikidame.domain.ScanProgress
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.withErrorDetail
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.download.DownloadKicker
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.playback.NowPlayingState
import dev.tseki.kikidame.testing.FakeAppSettingsRepository
import dev.tseki.kikidame.testing.FakeDownloadRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.RecordingSyncFailureNotifier
import dev.tseki.kikidame.download.DownloadNotice
import dev.tseki.kikidame.testing.FakeDownloadNoticeRepository
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.testing.fakeDownloadNotice
import dev.tseki.kikidame.domain.SyncAttempt
import dev.tseki.kikidame.domain.SyncOutcome
import dev.tseki.kikidame.testing.deviceFolderReady
import dev.tseki.kikidame.testing.jellyfinReady
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

@OptIn(ExperimentalCoroutinesApi::class)
class LibraryRefresherTest {
    private val now = Instant.parse("2026-09-17T00:00:00Z")

    private class FakeRefreshRepository : LibraryRefreshRepository {
        var result: RefreshResult? = null
        /** 投げる例外。取得元の失敗（[SourceException]）のほか、取り込みの失敗（それ以外の例外）も試せる。 */
        var error: Exception? = null
        var gate: CompletableDeferred<Unit>? = null
        var calls = 0
        var lastExcluded: Set<EpisodeId> = emptySet()
        /** 全走査の途中で流す進み具合。[gate] の前に流す。 */
        var progress: List<ScanProgress> = emptyList()
        /** 全走査の途中で番組ごとに予約した数。[gate] の前に流す。 */
        var enqueuedOnTheWay: List<Int> = emptyList()
        /** 渡された「再生中の回」を読む関数（番組ごとに読み直すことを試す）。 */
        var excludedReader: (() -> Set<EpisodeId>)? = null
        /** [gate] を取り消しに気づかずに待つ（ブロッキングの I/O の代わり）。その後に [error] を投げる。 */
        var ignoresCancellation = false
        override suspend fun refresh(
            excluded: () -> Set<EpisodeId>,
            onProgress: (ScanProgress) -> Unit,
            onEnqueued: (Int) -> Unit,
        ): RefreshResult {
            calls++
            lastExcluded = excluded()
            excludedReader = excluded
            progress.forEach(onProgress)
            enqueuedOnTheWay.forEach(onEnqueued)
            // ブロッキングの I/O のように、取り消しに気づかずに待ち続ける
            if (ignoresCancellation) withContext(NonCancellable) { gate?.await() } else gate?.await()
            error?.let { throw it }
            return result!!
        }

        var syncProgramResult: RefreshResult? = null
        var syncProgramCalls = 0
        override suspend fun syncProgram(programId: ProgramId, excluded: Set<EpisodeId>): RefreshResult? {
            syncProgramCalls++
            lastExcluded = excluded
            error?.let { throw it }
            return syncProgramResult
        }
    }

    private class FakeNetwork(var metered: Boolean = false) : NetworkStatus {
        override fun isMetered() = metered
    }

    private class FakeKicker : DownloadKicker {
        var kicks = 0
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun kick() {
            kicks++
            gate?.await()
        }
    }

    private fun CoroutineScope.refresher(
        repo: FakeRefreshRepository,
        session: FakeSessionRepository = FakeSessionRepository(),
        downloads: FakeDownloadRepository = FakeDownloadRepository(),
        settings: FakeAppSettingsRepository = FakeAppSettingsRepository(),
        network: FakeNetwork = FakeNetwork(),
        nowPlaying: NowPlaying = NowPlaying(),
        kicker: FakeKicker = FakeKicker(),
        notifier: RecordingSyncFailureNotifier = RecordingSyncFailureNotifier(),
        clock: Clock = FixedClock(now),
        downloadNotice: DownloadNotice = fakeDownloadNotice(),
    ) = LibraryRefresher(
        repo, session, downloads, settings, network, nowPlaying, kicker, notifier, downloadNotice,
        ExpiredSessionCleanup(notifier, downloadNotice, session), clock, this,
    )

    private class FixedClock(var at: Instant) : Clock {
        override fun now() = at
    }

    private fun nowPlaying(episodeId: Long, ended: Boolean = false) =
        NowPlayingState(EpisodeId(episodeId), "title", "program", isPlaying = !ended, isEnded = ended)

    /** 手動で変化が無ければ「最新の状態です」。取得した件数は出さない。 */
    @Test
    fun manualRefreshWithoutChangesSaysUpToDate() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(3, 40, 1, 6, now) }
        val refresher = refresher(repo)

        refresher.messages.test {
            assertEquals(3, refresher.refresh()?.programs)
            assertEquals(upToDate, awaitItem())
        }
        assertFalse(refresher.isRefreshing.value)
    }

    @Test
    fun changesAreNewEpisodesEnqueuedAndDeleted() {
        assertFalse(RefreshResult(3, 40, 2, 5, now, onHold = 1).hasChanges, "linked episodes and On Hold are not changes")
        assertTrue(RefreshResult(3, 40, 0, 0, now, newEpisodes = 1).hasChanges)
        assertTrue(RefreshResult(3, 40, 0, 0, now, enqueued = 1).hasChanges)
        assertTrue(RefreshResult(3, 40, 0, 0, now, deleted = 1).hasChanges)
        assertTrue(RefreshResult(3, 40, 0, 0, now, removed = 1).hasChanges)
    }

    @Test
    fun enqueuedDownloadsKickTheWorkerAndPassTheNowPlayingEpisode() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now, enqueued = 2) }
        val kicker = FakeKicker()
        val nowPlaying = NowPlaying().apply { set(nowPlaying(42)) }
        val refresher = refresher(repo, kicker = kicker, nowPlaying = nowPlaying)

        refresher.refresh()

        assertEquals(1, kicker.kicks)
        assertEquals(setOf(EpisodeId(42)), repo.lastExcluded)
    }

    /** 聴き終えて止まっている回は除外しない。「再生済みなら削除」で次の同期に消える。 */
    @Test
    fun endedNowPlayingIsNotExcluded() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val nowPlaying = NowPlaying().apply { set(nowPlaying(42, ended = true)) }
        refresher(repo, nowPlaying = nowPlaying).refresh()
        assertEquals(emptySet(), repo.lastExcluded)
    }

    @Test
    fun nothingEnqueuedDoesNotKick() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val kicker = FakeKicker()
        refresher(repo, kicker = kicker).refresh()
        assertEquals(0, kicker.kicks)
    }

    @Test
    fun meteredNetworkWithWifiOnlySkipsTheServerButStillReconciles() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val refresher = refresher(repo, downloads = FakeDownloadRepository(missing = 1), network = FakeNetwork(metered = true))

        refresher.messages.test {
            assertNull(refresher.refresh())
            assertEquals(UiText.Plural(R.plurals.sync_reconciled, 1), awaitItem())
            assertEquals(UiText.Res(R.string.sync_not_on_wifi), awaitItem())
        }
        assertEquals(0, repo.calls)
    }

    @Test
    fun meteredNetworkIsFineWhenWifiOnlyIsOff() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val refresher = refresher(repo, settings = FakeAppSettingsRepository(wifiOnly = false), network = FakeNetwork(metered = true))
        assertEquals(1, refresher.refresh()?.programs)
    }

    /** 端末のフォルダには「Wi-Fi のみ」をかけない（端末の中から端末の中へのコピー）。 */
    @Test
    fun meteredNetworkIsFineForADeviceFolderEvenWithWifiOnly() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val refresher = refresher(repo, session = FakeSessionRepository(deviceFolderReady()), network = FakeNetwork(metered = true))
        assertEquals(1, refresher.refresh()?.programs)
        assertEquals(1, repo.calls)
    }

    @Test
    fun silentRefreshWithoutChangesEmitsNoMessages() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertEquals(1, refresher.refresh(silent = true)?.programs)
            expectNoEvents()
        }
    }

    /** 判断保留だけでは裏の同期は何も出さない（変化ではない）。 */
    @Test
    fun silentRefreshWithOnlyOnHoldEmitsNoMessages() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now, onHold = 1) }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertEquals(1, refresher.refresh(silent = true)?.onHold)
            expectNoEvents()
        }
    }

    /** 裏の同期でも手元に変化があれば、手動と同じ文言を出す。 */
    @Test
    fun silentRefreshWithChangesReportsThem() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 9, 0, 0, now, enqueued = 2, newEpisodes = 3) }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertEquals(3, refresher.refresh(silent = true)?.newEpisodes)
            assertEquals(
                sentences(UiText.Plural(R.plurals.sync_new_episodes, 3), actions(UiText.Plural(R.plurals.sync_enqueued, 2))),
                awaitItem(),
            )
            expectNoEvents()
        }
        assertFalse(refresher.isRefreshing.value, "still no spinner")
    }

    @Test
    fun notReadyReturnsNullWithoutTouchingAnything() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val session = FakeSessionRepository(SessionState.SignedOut(null, null))
        assertNull(refresher(repo, session = session).refresh())
        assertEquals(0, repo.calls)
        assertFalse(session.signedOut)
    }

    @Test
    fun syncProgramReportsAndKicks() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now, enqueued = 2, deleted = 1) }
        val kicker = FakeKicker()
        val nowPlaying = NowPlaying().apply { set(nowPlaying(7)) }
        val refresher = refresher(repo, kicker = kicker, nowPlaying = nowPlaying)
        refresher.messages.test {
            assertEquals(2, refresher.syncProgram(ProgramId(1))?.enqueued)
            assertEquals(
                sentences(actions(UiText.Plural(R.plurals.sync_enqueued, 2), UiText.Plural(R.plurals.sync_deleted, 1))),
                awaitItem(),
            )
        }
        assertEquals(1, kicker.kicks)
        assertEquals(setOf(EpisodeId(7)), repo.lastExcluded)
        assertEquals(0, repo.calls)
    }

    /** 各回一覧の引っ張って更新（orFullSync）も 1 番組の同期。削除・予約の文言が出て、全走査は走らない。 */
    @Test
    fun syncProgramOrFullSyncUsesTheProgramPath() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 7, 0, 0, now, deleted = 1) }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertEquals(7, refresher.syncProgram(ProgramId(1), orFullSync = true)?.episodes)
            assertEquals(sentences(actions(UiText.Plural(R.plurals.sync_deleted, 1))), awaitItem())
        }
        assertEquals(1, repo.syncProgramCalls)
        assertEquals(0, repo.calls)
    }

    /** 番組がサーバ上で見つからなければ「最新の状態です」ではなくそう出す。 */
    @Test
    fun syncProgramOfAGoneProgramSaysSo() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(0, 0, 0, 0, now, onHold = 1) }
        val refresher = refresher(repo)
        refresher.messages.test {
            refresher.syncProgram(ProgramId(1), orFullSync = true)
            assertEquals(UiText.Res(R.string.sync_program_gone), awaitItem())
        }
    }

    @Test
    fun syncProgramOrFullSyncFallsBackToAFullSyncWithoutServerId() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = null; result = RefreshResult(2, 9, 0, 0, now) }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertEquals(9, refresher.syncProgram(ProgramId(1), orFullSync = true)?.episodes)
            assertEquals(upToDate, awaitItem())
        }
        assertEquals(1, repo.calls)
    }

    @Test
    fun syncProgramWithoutOrFullSyncDoesNothingWithoutServerId() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = null }
        val refresher = refresher(repo)
        assertNull(refresher.syncProgram(ProgramId(1)))
        assertEquals(0, repo.calls)
    }

    @Test
    fun reconcileMessageComesBeforeTheResult() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 2, 0, 0, now) }
        val refresher = refresher(repo, downloads = FakeDownloadRepository(missing = 2))
        refresher.messages.test {
            refresher.refresh()
            assertEquals(UiText.Plural(R.plurals.sync_reconciled, 2), awaitItem())
            assertEquals(upToDate, awaitItem())
        }
    }

    @Test
    fun unauthorizedSignsOut() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session)

        refresher.messages.test {
            assertNull(refresher.refresh())
            assertEquals(UiText.Res(R.string.sync_error_session_expired), awaitItem())
        }
        assertTrue(session.signedOut)
    }

    /** 端末のフォルダのアクセスが切れたら、ログアウトして「フォルダを選び直して」と出す。 */
    @Test
    fun lostDeviceFolderSignsOutAndAsksToPickAgain() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }
        val session = FakeSessionRepository(deviceFolderReady())
        val refresher = refresher(repo, session = session)

        refresher.messages.test {
            assertNull(refresher.refresh())
            assertEquals(UiText.Res(R.string.sync_error_device_folder_lost), awaitItem())
        }
        assertTrue(session.signedOut)
    }

    @Test
    fun unreachableKeepsSessionAndReports() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable() }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session)

        refresher.messages.test {
            assertNull(refresher.refresh())
            assertEquals(UiText.Res(R.string.sync_error_unreachable), awaitItem())
        }
        assertFalse(session.signedOut)
    }

    @Test
    fun concurrentRefreshIsIgnoredWhileOneIsRunning() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now); this.gate = gate }
        val refresher = refresher(repo)

        val first = async { refresher.refresh() }
        runCurrent()
        assertTrue(refresher.isRefreshing.value)
        assertNull(refresher.refresh(), "second call returns immediately")
        gate.complete(Unit)
        assertEquals(1, first.await()?.programs)
        assertEquals(1, repo.calls)
        assertFalse(refresher.isRefreshing.value)
    }

    @Test
    fun silentRefreshDoesNotShowTheSpinner() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now); this.gate = gate }
        val refresher = refresher(repo)

        assertFalse(refresher.isSyncingInBackground.value)
        val silent = async { refresher.refresh(silent = true) }
        runCurrent()
        assertFalse(refresher.isRefreshing.value)
        assertTrue(refresher.isSyncingInBackground.value, "shows the background bar instead")
        assertNull(refresher.refresh(silent = true), "another silent call returns immediately")
        assertTrue(refresher.isSyncingInBackground.value)
        gate.complete(Unit)
        assertEquals(1, silent.await()?.programs)
        assertFalse(refresher.isRefreshing.value)
        assertFalse(refresher.isSyncingInBackground.value)
    }

    /** 手動だけの実行では裏の同期の表示を出さない。 */
    @Test
    fun manualRefreshDoesNotShowTheBackgroundBar() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now); this.gate = gate }
        val refresher = refresher(repo)

        refresher.isSyncingInBackground.test {
            assertFalse(awaitItem())
            val manual = async { refresher.refresh() }
            runCurrent()
            assertTrue(refresher.isRefreshing.value)
            gate.complete(Unit)
            assertEquals(1, manual.await()?.programs)
            expectNoEvents()
        }
    }

    /** 失敗しても裏の同期の表示は消える（文言は出さない）。 */
    @Test
    fun silentRefreshErrorClearsTheBackgroundBar() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable(); this.gate = gate }
        val refresher = refresher(repo)

        val silent = async { refresher.refresh(silent = true) }
        runCurrent()
        assertTrue(refresher.isSyncingInBackground.value)
        gate.complete(Unit)
        assertNull(silent.await())
        assertFalse(refresher.isSyncingInBackground.value)
        assertFalse(refresher.isRefreshing.value)
    }

    @Test
    fun manualRefreshJoinsASilentOne() = joinsASilentRefresh { refresh() }

    @Test
    fun syncProgramOrFullSyncJoinsASilentRefresh() = joinsASilentRefresh { syncProgram(ProgramId(1), orFullSync = true) }

    @Test
    fun syncProgramJoinsASilentRefresh() = joinsASilentRefresh { syncProgram(ProgramId(1)) }

    /**
     * silent な全走査の最中に [manual] を呼ぶと、裏の同期の表示が消えてクルクルに切り替わり、
     * 走っている全走査の結果が 1 回だけ出て返る。変化が無くても手動なので「最新の状態です」が出る。
     */
    private fun joinsASilentRefresh(manual: suspend LibraryRefresher.() -> RefreshResult?) = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            syncProgramResult = RefreshResult(1, 6, 0, 0, now)
            this.gate = gate
        }
        val refresher = refresher(repo)

        refresher.messages.test {
            val silent = async { refresher.refresh(silent = true) }
            runCurrent()
            assertFalse(refresher.isRefreshing.value)
            assertTrue(refresher.isSyncingInBackground.value)

            val joined = async { refresher.manual() }
            runCurrent()
            assertTrue(refresher.isRefreshing.value)
            assertFalse(refresher.isSyncingInBackground.value, "the spinner replaces the background bar")
            assertFalse(joined.isCompleted, "waits for the running sync")

            gate.complete(Unit)
            assertEquals(40, joined.await()?.episodes)
            assertEquals(40, silent.await()?.episodes)
            assertEquals(upToDate, awaitItem())
            expectNoEvents()
        }
        assertFalse(refresher.isRefreshing.value)
        assertFalse(refresher.isSyncingInBackground.value)
        assertEquals(1, repo.calls)
        assertEquals(0, repo.syncProgramCalls)
    }

    /** silent なうちに変化を出した後（Worker を起こしている間）に合流しても、その文言は二度は出ない。 */
    @Test
    fun joiningAfterASilentReportDoesNotRepeatIt() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(3, 40, 0, 0, now, enqueued = 2) }
        val kickGate = CompletableDeferred<Unit>()
        val kicker = FakeKicker().apply { gate = kickGate }
        val refresher = refresher(repo, kicker = kicker)

        refresher.messages.test {
            val silent = async { refresher.refresh(silent = true) }
            runCurrent()
            assertEquals(1, kicker.kicks)
            assertEquals(sentences(actions(UiText.Plural(R.plurals.sync_enqueued, 2))), awaitItem())

            val joined = async { refresher.refresh() }
            runCurrent()
            expectNoEvents()
            assertTrue(refresher.isRefreshing.value)

            kickGate.complete(Unit)
            assertEquals(40, joined.await()?.episodes)
            assertEquals(40, silent.await()?.episodes)
            expectNoEvents()
        }
        assertFalse(refresher.isRefreshing.value)
        assertEquals(1, repo.calls)
    }

    @Test
    fun joiningASilentRefreshReportsItsError() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable(); this.gate = gate }
        val refresher = refresher(repo)

        refresher.messages.test {
            val silent = async { refresher.refresh(silent = true) }
            runCurrent()
            val joined = async { refresher.refresh() }
            runCurrent()
            gate.complete(Unit)
            assertNull(joined.await())
            assertNull(silent.await())
            assertEquals(UiText.Res(R.string.sync_error_unreachable), awaitItem())
            expectNoEvents()
        }
        assertFalse(refresher.isRefreshing.value)
        assertEquals(1, repo.calls)
    }

    @Test
    fun silentRefreshErrorStaysQuietWithoutAJoin() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable() }
        val refresher = refresher(repo)
        refresher.messages.test {
            assertNull(refresher.refresh(silent = true))
            expectNoEvents()
        }
    }

    @Test
    fun silentCallDuringAManualRefreshIsIgnored() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now); this.gate = gate }
        val refresher = refresher(repo)

        refresher.messages.test {
            val manual = async { refresher.refresh() }
            runCurrent()
            assertNull(refresher.refresh(silent = true))
            assertTrue(refresher.isRefreshing.value)
            gate.complete(Unit)
            assertEquals(1, manual.await()?.programs)
            assertEquals(upToDate, awaitItem())
            expectNoEvents()
        }
        assertEquals(1, repo.calls)
        assertFalse(refresher.isRefreshing.value)
    }

    /**
     * 「取得元を変える」とログアウトの前に、走っている同期を取り消して終わるのを待つ。
     * 古い取得元の実行が残って、新しい取得元の同期が「同時に 1 つ」で捨てられない。
     */
    @Test
    fun cancelAndAwaitStopsTheRunningRefreshAndLetsANewOneRun() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 1, 6, now)
            gate = CompletableDeferred()
        }
        val refresher = refresher(repo)

        val first = async { refresher.refresh() }
        runCurrent()
        assertTrue(refresher.isRefreshing.value)
        assertNull(refresher.refresh(), "a second refresh does not run alongside the first")

        refresher.cancelAndAwait()

        assertTrue(first.isCancelled)
        assertFalse(refresher.isRefreshing.value)
        repo.gate = null
        assertEquals(3, refresher.refresh()?.programs, "a refresh right after the change is not dropped")
    }

    /** タグを読んでいる間は件数が流れ、終われば消える。silent な同期でも出す。 */
    @Test
    fun tagProgressFlowsWhileScanningAndClearsAfterwards() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            progress = listOf(ScanProgress(0, 6090), ScanProgress(1234, 6090))
            gate = CompletableDeferred()
        }
        val refresher = refresher(repo)

        val run = async { refresher.refresh(silent = true) }
        runCurrent()
        assertEquals(ScanProgress(1234, 6090), refresher.tagProgress.value)

        repo.gate!!.complete(Unit)
        run.await()
        assertNull(refresher.tagProgress.value)
    }

    /** 失敗や取り消しで終わっても、件数は残らない。 */
    @Test
    fun tagProgressClearsWhenTheScanFailsOrIsCancelled() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            progress = listOf(ScanProgress(5, 10))
            gate = CompletableDeferred()
        }
        val refresher = refresher(repo)

        val first = async { refresher.refresh() }
        runCurrent()
        assertEquals(ScanProgress(5, 10), refresher.tagProgress.value)
        refresher.cancelAndAwait()
        assertTrue(first.isCancelled)
        assertNull(refresher.tagProgress.value)

        repo.gate = null
        repo.error = SourceException.Unreachable(java.io.IOException("abort"))
        assertNull(refresher.refresh())
        assertNull(refresher.tagProgress.value)
    }

    /** タグを読む回が無い同期では、件数を出さない。 */
    @Test
    fun noTagProgressWithoutTagReads() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(3, 40, 0, 0, now) }
        val refresher = refresher(repo)

        refresher.tagProgress.test {
            assertNull(awaitItem())
            refresher.refresh()
            expectNoEvents()
        }
    }

    /** 全走査が途中で失敗しても、番組ごとに予約していれば Worker を起こす。 */
    @Test
    fun aFailedScanStillKicksTheWorkerForDownloadsEnqueuedOnTheWay() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            enqueuedOnTheWay = listOf(2)
            error = SourceException.Unreachable(java.io.IOException("abort"))
        }
        val kicker = FakeKicker()

        assertNull(refresher(repo, kicker = kicker).refresh())

        assertEquals(1, kicker.kicks)
    }

    @Test
    fun aFailedScanWithoutDownloadsOnTheWayDoesNotKick() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable(java.io.IOException("abort")) }
        val kicker = FakeKicker()

        refresher(repo, kicker = kicker).refresh()

        assertEquals(0, kicker.kicks)
    }

    /** 取り消し（取得元を変える前）では起こさない。SourceChanger が Worker を止めた後に手元を消すので、その間に動き出させない。 */
    @Test
    fun aCancelledScanDoesNotKickEvenWithDownloadsOnTheWay() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            enqueuedOnTheWay = listOf(2)
            gate = CompletableDeferred()
        }
        val kicker = FakeKicker()
        val refresher = refresher(repo, kicker = kicker)

        val run = async { refresher.refresh() }
        runCurrent()
        refresher.cancelAndAwait()

        assertTrue(run.isCancelled)
        assertEquals(0, kicker.kicks)
    }

    /**
     * ブロッキングの I/O の最中に取り消されると、取り消しが到達不能に包まれて届くことがある。そのときも起こさない
     * （取得元を変える最中に、手元を消す前の Worker を動かさない）。
     */
    @Test
    fun aCancellationWrappedAsUnreachableDoesNotKick() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            enqueuedOnTheWay = listOf(2)
            gate = CompletableDeferred()
            ignoresCancellation = true
            error = SourceException.Unreachable(java.io.InterruptedIOException("interrupted"))
        }
        val kicker = FakeKicker()
        val refresher = refresher(repo, kicker = kicker)

        val run = async { refresher.refresh() }
        runCurrent()
        val cancelling = async { refresher.cancelAndAwait() }
        runCurrent()
        repo.gate!!.complete(Unit)
        cancelling.await()

        assertTrue(run.isCancelled)
        assertEquals(0, kicker.kicks)
    }

    /** 再生中の回は、走査の開始時の値でなく、読むたびに今の値を返す（長い走査の途中で再生を始めた回を消さない）。 */
    @Test
    fun theExcludedEpisodeIsReadAgainDuringTheScan() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            gate = CompletableDeferred()
        }
        val nowPlaying = NowPlaying()
        val refresher = refresher(repo, nowPlaying = nowPlaying)

        val run = async { refresher.refresh() }
        runCurrent()
        assertEquals(emptySet(), repo.lastExcluded)
        nowPlaying.set(nowPlaying(42))
        assertEquals(setOf(EpisodeId(42)), repo.excludedReader!!())

        repo.gate!!.complete(Unit)
        run.await()
    }

    /** Run を作った直後、取得元に問い合わせる前（手元の整合の最中）に来ても、取り消せる（job は Run を running に入れるのと同時に入る）。 */
    @Test
    fun cancelAndAwaitCancelsARunThatHasNotReachedTheSourceYet() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(3, 40, 1, 6, now) }
        val downloads = FakeDownloadRepository(gate = CompletableDeferred())
        val refresher = refresher(repo, downloads = downloads)

        val first = async { refresher.refresh() }
        runCurrent()
        assertTrue(refresher.isRefreshing.value)
        assertEquals(0, repo.calls, "the run is still before the source")

        refresher.cancelAndAwait()

        assertTrue(first.isCancelled)
        assertEquals(0, repo.calls)
        assertFalse(refresher.isRefreshing.value)
    }

    @Test
    fun cancelAndAwaitWithoutARunningRefreshDoesNothing() = runTest(StandardTestDispatcher()) {
        refresher(FakeRefreshRepository()).cancelAndAwait()
    }

    /** シートを閉じたときの同期は、走っている同期が無ければすぐ走り、引っ張って更新と同じ文言を出す。 */
    @Test
    fun syncAfterRunningRunsAtOnceWhenIdle() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now) }
        val refresher = refresher(repo)

        refresher.messages.test {
            refresher.launchSyncProgramAfterRunning(ProgramId(1))
            runCurrent()
            assertEquals(upToDate, awaitItem())
        }
        assertEquals(1, repo.syncProgramCalls)
        assertEquals(0, repo.calls)
        assertFalse(refresher.isRefreshing.value)
    }

    /** 走らせる直前の判定が false なら走らせない（設定が開いたときと同じなら同期しない）。 */
    @Test
    fun syncAfterRunningSkipsWhenShouldSyncSaysNo() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now) }
        val refresher = refresher(repo)

        refresher.messages.test {
            refresher.launchSyncProgramAfterRunning(ProgramId(1)) { false }
            runCurrent()
            expectNoEvents()
        }
        assertEquals(0, repo.syncProgramCalls)
        assertFalse(refresher.isRefreshing.value)
    }

    /** 走らせる直前の判定（Room を読む）が失敗しても落とさず、取り込み失敗の文言を出して走らせない。 */
    @Test
    fun syncAfterRunningReportsAFailingShouldSync() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now) }
        val refresher = refresher(repo)

        refresher.messages.test {
            refresher.launchSyncProgramAfterRunning(ProgramId(1)) { throw IllegalStateException("db") }
            runCurrent()
            assertEquals(UiText.Res(R.string.sync_error_import_failed).withErrorDetail("IllegalStateException"), awaitItem())
        }
        assertEquals(0, repo.syncProgramCalls)
        assertFalse(refresher.isRefreshing.value)
    }

    /** 手動の同期の最中に閉じても捨てられず、それが終わった後にその番組を同期する。 */
    @Test
    fun syncAfterRunningWaitsForAManualRefresh() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            syncProgramResult = RefreshResult(1, 6, 0, 0, now)
            this.gate = gate
        }
        val refresher = refresher(repo)

        refresher.messages.test {
            val manual = async { refresher.refresh() }
            runCurrent()
            refresher.launchSyncProgramAfterRunning(ProgramId(1))
            runCurrent()
            assertEquals(0, repo.syncProgramCalls, "waits for the running sync")

            gate.complete(Unit)
            assertEquals(40, manual.await()?.episodes)
            assertEquals(upToDate, awaitItem())
            runCurrent()
            assertEquals(upToDate, awaitItem(), "the program sync reports like a pull to refresh")
            expectNoEvents()
        }
        assertEquals(1, repo.calls)
        assertEquals(1, repo.syncProgramCalls)
        assertFalse(refresher.isRefreshing.value)
    }

    /**
     * 裏の同期の最中に閉じても合流せず（裏の同期の表示はそのまま）、それが終わった後にその番組を同期する。
     * 走らせる直前の判定は、待った後に呼ばれる。
     */
    @Test
    fun syncAfterRunningDoesNotJoinASilentRefresh() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            syncProgramResult = RefreshResult(1, 6, 0, 0, now)
            this.gate = gate
        }
        val refresher = refresher(repo)
        var asked = 0

        refresher.messages.test {
            val silent = async { refresher.refresh(silent = true) }
            runCurrent()
            refresher.launchSyncProgramAfterRunning(ProgramId(1)) { asked++; true }
            runCurrent()
            assertTrue(refresher.isSyncingInBackground.value, "does not join")
            assertFalse(refresher.isRefreshing.value)
            assertEquals(0, asked, "asks only when it is about to run")

            gate.complete(Unit)
            assertEquals(40, silent.await()?.episodes)
            runCurrent()
            assertEquals(1, asked)
            assertEquals(upToDate, awaitItem(), "only the program sync reports; the silent one stays quiet")
            expectNoEvents()
        }
        assertEquals(1, repo.calls)
        assertEquals(1, repo.syncProgramCalls)
        assertFalse(refresher.isRefreshing.value)
        assertFalse(refresher.isSyncingInBackground.value)
    }

    /** 待っている間に取り消されたら（取得元を変える・ログアウトの前）、閉じたときの同期は走らせない。 */
    @Test
    fun syncAfterRunningIsDroppedWhenTheRunningSyncIsCancelled() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            syncProgramResult = RefreshResult(1, 6, 0, 0, now)
            gate = CompletableDeferred()
        }
        val refresher = refresher(repo)

        val first = async { refresher.refresh() }
        runCurrent()
        refresher.launchSyncProgramAfterRunning(ProgramId(1))
        runCurrent()

        refresher.cancelAndAwait()
        runCurrent()

        assertTrue(first.isCancelled)
        assertEquals(0, repo.syncProgramCalls)
        assertFalse(refresher.isRefreshing.value)
        repo.gate = null
        assertEquals(3, refresher.refresh()?.programs, "a refresh after the change still runs")
    }

    /** 閉じたときの同期の最中に来た引っ張って更新は何もしない（合流は silent な実行にだけ）。 */
    @Test
    fun aManualCallDuringASyncAfterRunningIsIgnored() = runTest(StandardTestDispatcher()) {
        val downloads = FakeDownloadRepository(gate = CompletableDeferred())
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now) }
        val refresher = refresher(repo, downloads = downloads)

        refresher.launchSyncProgramAfterRunning(ProgramId(1))
        runCurrent()
        assertTrue(refresher.isRefreshing.value)
        assertNull(refresher.syncProgram(ProgramId(1), orFullSync = true))
        refresher.cancelAndAwait()
    }

    /** 引っ張って更新（番組一覧・各回一覧）は applicationScope で走る（呼び出し側のコルーチンに縛られない）。 */
    @Test
    fun launchedRefreshesRunInTheApplicationScope() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            result = RefreshResult(3, 40, 0, 0, now)
            syncProgramResult = RefreshResult(1, 6, 0, 0, now)
        }
        val refresher = refresher(repo)

        refresher.launchRefresh()
        runCurrent()
        refresher.launchSyncProgram(ProgramId(1), orFullSync = true)
        runCurrent()

        assertEquals(1, repo.calls)
        assertEquals(1, repo.syncProgramCalls)
    }

    // ===== 全走査の最後の試みの記録と、同期の失敗の通知を消すこと =====

    /** 手動の全走査の成功を時刻と一緒に記録し、同期の失敗の通知を消す。 */
    @Test
    fun aSuccessfulFullSyncIsRecordedAndClearsTheNotification() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val session = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val refresher = refresher(repo, session = session, notifier = notifier)

        refresher.refresh()

        assertEquals(listOf(SyncAttempt(now, SyncOutcome.Succeeded)), session.syncAttempts)
        assertNull(notifier.showing, "a success clears the notification")
    }

    /** 裏の同期でも同じように記録する。成功なら通知を消す（手動と裏を区別しない）。 */
    @Test
    fun aBackgroundFullSyncIsRecordedToo() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val session = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val refresher = refresher(repo, session = session, notifier = notifier)

        val background = refresher.refreshInBackground()

        assertEquals(1, background.result?.programs)
        assertNull(background.failure)
        assertEquals(listOf(SyncAttempt(now, SyncOutcome.Succeeded)), session.syncAttempts)
        assertNull(notifier.showing)
    }

    /** 失敗の 3 種類を、スナックバーと同じ文言を出せる値と一緒に記録する。裏の同期なら失敗を返す。 */
    @Test
    fun failuresAreRecordedWithTheirReasons() = runTest(StandardTestDispatcher()) {
        val cases = listOf(
            SourceException.Unreachable() to SyncOutcome.Unreachable,
            SourceException.Failed("HTTP 500") to SyncOutcome.FetchFailed("HTTP 500"),
            IllegalStateException("db") to SyncOutcome.ImportFailed("IllegalStateException"),
        )
        for ((error, outcome) in cases) {
            val repo = FakeRefreshRepository().apply { this.error = error }
            val session = FakeSessionRepository()
            val notifier = RecordingSyncFailureNotifier()
            val refresher = refresher(repo, session = session, notifier = notifier)

            refresher.messages.test {
                assertNull(refresher.refresh())
                assertEquals(outcome.reason(), awaitItem(), "the snackbar shows the same reason")
            }
            assertEquals(listOf(SyncAttempt(now, outcome)), session.syncAttempts)

            val background = refresher.refreshInBackground()
            assertEquals(outcome, background.failure)
            assertEquals(2, session.syncAttempts.size)
            assertEquals(0, notifier.cancels, "a failure keeps the notification")
        }
    }

    /** 「Wi-Fi ではない」は見送りとして記録する。取得元には問い合わせない（lastAttemptedAt は今どおり更新されない）。失敗としては返さない。 */
    @Test
    fun skippingOnAMeteredNetworkIsRecordedAsSkipped() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session, network = FakeNetwork(metered = true))

        assertNull(refresher.refreshInBackground().failure)

        assertEquals(listOf(SyncAttempt(now, SyncOutcome.SkippedNotOnWifi)), session.syncAttempts)
        assertEquals(0, repo.calls)
        assertNull((session.state.value as SessionState.Ready).lastAttemptedAt)
    }

    /** 1 番組の同期は、成功も失敗も「Wi-Fi ではない」も記録しない。 */
    @Test
    fun syncingOneProgramIsNotRecorded() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = RefreshResult(1, 6, 0, 0, now) }
        val session = FakeSessionRepository()
        val network = FakeNetwork()
        val notifier = RecordingSyncFailureNotifier()
        val refresher = refresher(repo, session = session, network = network, notifier = notifier)

        refresher.syncProgram(ProgramId(1))
        refresher.syncProgram(ProgramId(1), orFullSync = true)
        repo.error = SourceException.Unreachable()
        refresher.syncProgram(ProgramId(1), orFullSync = true)
        repo.error = null
        network.metered = true
        refresher.syncProgram(ProgramId(1), orFullSync = true)
        network.metered = false
        refresher.launchSyncProgramAfterRunning(ProgramId(1))
        runCurrent()

        assertEquals(emptyList(), session.syncAttempts)
        assertEquals(0, notifier.cancels, "a program sync does not clear the notification")
    }

    /** 各回一覧の引っ張って更新が全走査に切り替えたら、それは全走査なので記録する。 */
    @Test
    fun aProgramSyncThatFallsBackToAFullSyncIsRecorded() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { syncProgramResult = null; result = RefreshResult(2, 9, 0, 0, now) }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session)

        refresher.syncProgram(ProgramId(1), orFullSync = true)

        assertEquals(listOf(SyncAttempt(now, SyncOutcome.Succeeded)), session.syncAttempts)
    }

    /** 401 は失敗として記録せず（ログアウトで記録ごと消える）、同期の失敗の通知を消す。 */
    @Test
    fun unauthorizedIsNotRecordedAndClearsTheNotification() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }
        val session = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val refresher = refresher(repo, session = session, notifier = notifier)

        assertNull(refresher.refreshInBackground().failure)

        assertEquals(emptyList(), session.syncAttempts)
        assertNull(notifier.showing)
        assertTrue(session.signedOut)
    }

    /** 取り消し（ログアウト・取得元を変える前）は記録しない。[LibraryRefresher.cancelAndAwait] は同期の失敗の通知を消す。 */
    @Test
    fun cancellingIsNotRecordedAndCancelAndAwaitClearsTheNotification() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply {
            error = SourceException.Unreachable()
            gate = CompletableDeferred()
            ignoresCancellation = true
        }
        val session = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val refresher = refresher(repo, session = session, notifier = notifier)

        val running = async { refresher.refreshInBackground() }
        runCurrent()
        val cancelling = async { refresher.cancelAndAwait() }
        runCurrent()
        assertEquals(0, notifier.cancels, "the notification is cleared only after the run has finished")
        repo.gate!!.complete(Unit)
        cancelling.await()

        assertTrue(running.isCancelled)
        assertEquals(emptyList(), session.syncAttempts)
        assertNull(notifier.showing)
    }

    /** 401 のログアウトと、ログアウト・取得元を変える前（[LibraryRefresher.cancelAndAwait]）では、ダウンロードの通知と溜めた分を消す。 */
    @Test
    fun unauthorizedAndCancelAndAwaitClearTheDownloadNotification() = runTest(StandardTestDispatcher()) {
        val clearing: List<suspend (LibraryRefresher) -> Unit> = listOf({ it.refresh() }, { it.cancelAndAwait() })
        for (clear in clearing) {
            val noticed = FakeDownloadNoticeRepository().apply { add(1) }
            val downloadNotifier = RecordingDownloadNotifier()
            val downloadNotice = fakeDownloadNotice(noticed, downloadNotifier)
            downloadNotice.post()
            val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }

            clear(refresher(repo, downloadNotice = downloadNotice))

            assertNull(downloadNotifier.showing)
            assertEquals(emptyList(), noticed.episodes)
        }
    }

    /**
     * Given 同期の失敗の通知とダウンロードの通知が出ている、When 同期で認証が切れる、
     * Then 両方の通知と溜めた分が消え、ログアウトする。
     */
    @Test
    fun unauthorizedSyncClearsBothNotificationsAndSignsOut() = runTest(StandardTestDispatcher()) {
        val noticed = FakeDownloadNoticeRepository().apply { add(1) }
        val downloadNotifier = RecordingDownloadNotifier()
        val downloadNotice = fakeDownloadNotice(noticed, downloadNotifier)
        downloadNotice.post()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }
        val session = FakeSessionRepository()

        refresher(repo, session = session, notifier = notifier, downloadNotice = downloadNotice).refresh()

        assertNull(notifier.showing)
        assertNull(downloadNotifier.showing)
        assertEquals(emptyList(), noticed.episodes)
        assertTrue(session.signedOut)
    }

    /** Given 同期の途中で認証が切れる、When 後始末が走る、Then 今と同じ文言が出て、同期が止まったままにならずに終わる。 */
    @Test
    fun unauthorizedShowsTheMessageAndTheRunFinishes() = runTest(StandardTestDispatcher()) {
        val repo = FakeRefreshRepository().apply { error = SourceException.Unauthorized() }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session)

        refresher.messages.test {
            val running = async { refresher.refresh() }
            runCurrent()
            assertTrue(running.isCompleted)
            assertNull(running.await())
            assertEquals(UiText.Res(R.string.sync_error_session_expired), awaitItem())
        }
        assertFalse(refresher.isRefreshing.value)

        // 前の実行が残っていないので、次の同期を始められる
        session.state.value = jellyfinReady()
        repo.error = null
        repo.result = RefreshResult(0, 0, 0, 0, now)
        assertEquals(repo.result, refresher.refresh())
    }

    /** 全走査の成功や失敗では、ダウンロードの通知には触れない（落ちた回はまだ手元にある）。 */
    @Test
    fun aFullSyncKeepsTheDownloadNotification() = runTest(StandardTestDispatcher()) {
        val noticed = FakeDownloadNoticeRepository().apply { add(1) }
        val downloadNotifier = RecordingDownloadNotifier()
        val downloadNotice = fakeDownloadNotice(noticed, downloadNotifier)
        downloadNotice.post()
        val repo = FakeRefreshRepository().apply { result = RefreshResult(1, 1, 0, 0, now) }

        refresher(repo, downloadNotice = downloadNotice).refreshInBackground()

        assertEquals(1, noticed.episodes.size)
        assertEquals(downloadNotifier.shown.single(), downloadNotifier.showing)
    }

    /** 手動が合流した裏の同期は手動として扱い、失敗しても通知のための失敗を返さない（記録はする）。 */
    @Test
    fun aBackgroundSyncJoinedByAManualOneDoesNotReturnTheFailure() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable(); this.gate = gate }
        val session = FakeSessionRepository()
        val refresher = refresher(repo, session = session)

        val background = async { refresher.refreshInBackground() }
        runCurrent()
        val joined = async { refresher.refresh() }
        runCurrent()
        gate.complete(Unit)
        assertNull(joined.await())

        assertNull(background.await().failure)
        assertEquals(listOf(SyncAttempt(now, SyncOutcome.Unreachable)), session.syncAttempts)
    }

    /** ほかの実行が走っていて裏の同期が何もしなかったときは、その実行の失敗を返さない。 */
    @Test
    fun aBackgroundCallIgnoredDuringAManualRefreshReturnsNoFailure() = runTest(StandardTestDispatcher()) {
        val gate = CompletableDeferred<Unit>()
        val repo = FakeRefreshRepository().apply { error = SourceException.Unreachable(); this.gate = gate }
        val refresher = refresher(repo)

        val manual = async { refresher.refresh() }
        runCurrent()
        assertEquals(BackgroundRefresh(null, null), refresher.refreshInBackground())
        gate.complete(Unit)
        manual.await()
    }
}

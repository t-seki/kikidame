package dev.tseki.kikidame.testing

import dev.tseki.kikidame.domain.AppSettingsRepository
import dev.tseki.kikidame.domain.DownloadRepository
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.LibraryRefreshRepository
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.domain.RefreshResult
import dev.tseki.kikidame.domain.ScanProgress
import dev.tseki.kikidame.domain.SessionRepository
import dev.tseki.kikidame.download.DownloadKicker
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.sync.ExpiredSessionCleanup
import dev.tseki.kikidame.sync.LibraryRefresher
import dev.tseki.kikidame.sync.NetworkStatus
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlin.time.Clock

/**
 * 画面の ViewModel に渡すための [LibraryRefresher]。取得元には問い合わせず、ダウンロードも起こさない。
 * 中のリポジトリの 1 番組の同期（`syncProgram`）は null を返す。全走査（`refresh`）は結果を返さず、
 * 呼ぶと（[IdleRefreshRepository.refreshGate] があれば待ってから）例外を投げ、[LibraryRefresher] がそれを拾って取り込み失敗の文言（`sync_error_import_failed`）を出す。
 * [LibraryRefresher.syncProgram] は、既定では null を返して終わるが、`orFullSync = true`（各回一覧の
 * 「引っ張って更新」）ではリポジトリが null を返すと全走査に落ちるので、同じく取り込み失敗の文言になる。
 * 更新・同期そのものは `LibraryRefresherTest` で確かめる。
 * 1 番組の同期が呼ばれたかを見たいときは [IdleRefreshRepository] を渡し、その [IdleRefreshRepository.syncedPrograms] を見る。
 */
fun idleLibraryRefresher(
    scope: CoroutineScope,
    session: SessionRepository = FakeSessionRepository(),
    downloads: DownloadRepository = FakeDownloadRepository(),
    settings: AppSettingsRepository = FakeAppSettingsRepository(),
    nowPlaying: NowPlaying = NowPlaying(),
    repository: IdleRefreshRepository = IdleRefreshRepository(),
): LibraryRefresher {
    val notifier = RecordingSyncFailureNotifier()
    val downloadNotice = fakeDownloadNotice()
    return LibraryRefresher(
        repository, session, downloads, settings, UnmeteredNetwork, nowPlaying, DownloadKicker {}, notifier, downloadNotice,
        ExpiredSessionCleanup(notifier, downloadNotice, session), Clock.System, scope,
    )
}

/** 取得元に問い合わせない [LibraryRefreshRepository]。1 番組の同期は呼ばれた番組を [syncedPrograms] に残して null を返す。 */
class IdleRefreshRepository : LibraryRefreshRepository {
    /** [syncProgram] に渡された番組（呼ばれた順）。 */
    val syncedPrograms = mutableListOf<ProgramId>()

    /** 渡すと全走査がこれを待つ（同期中のままにする）。 */
    var refreshGate: CompletableDeferred<Unit>? = null
    override suspend fun refresh(
        excluded: () -> Set<EpisodeId>,
        onProgress: (ScanProgress) -> Unit,
        onEnqueued: (Int) -> Unit,
    ): RefreshResult {
        refreshGate?.await()
        error("not used")
    }
    override suspend fun syncProgram(programId: ProgramId, excluded: Set<EpisodeId>): RefreshResult? {
        syncedPrograms += programId
        return null
    }
}

private object UnmeteredNetwork : NetworkStatus {
    override fun isMetered() = false
}

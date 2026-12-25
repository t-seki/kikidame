package dev.tseki.kikidame.sync

import dev.tseki.kikidame.domain.SessionRepository
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.download.DownloadNotice
import javax.inject.Inject

/**
 * 認証が切れた（[SourceException.Unauthorized]）ときの後始末。同期の失敗の通知を消し、ダウンロードの通知と溜めた分を消して、ログアウトする。
 * 同期（[LibraryRefresher]）・ダウンロード（`DownloadWorker`）・ライブラリの一覧の取得（`LibraryPickViewModel`）が呼ぶ。
 * 画面に出す文言は呼ぶ側が持ち、ログアウトすると画面が接続画面へ移るので、呼ぶ前に出す。
 *
 * [LibraryRefresher] には依存しない。[LibraryRefresher] の実行の中からも呼ばれるので、[LibraryRefresher.cancelAndAwait] を呼ぶと
 * 自分の実行の終わりを待って止まる。走っている別の同期は止めない。
 */
class ExpiredSessionCleanup @Inject constructor(
    private val syncFailureNotifier: SyncFailureNotifier,
    private val downloadNotice: DownloadNotice,
    private val sessionRepository: SessionRepository,
) {
    suspend fun run() {
        syncFailureNotifier.cancel()
        downloadNotice.clear()
        sessionRepository.signOut()
    }
}

package dev.tseki.kikidame.download

import android.util.Log
import dev.tseki.kikidame.AppForeground
import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.DownloadNoticeRepository
import dev.tseki.kikidame.domain.NoticedEpisode
import dev.tseki.kikidame.text.UiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

/**
 * ダウンロードの通知（アプリが前面に無い間に、同期の予約の回が落ち終えた知らせ）を、いつ出して、いつ消すかを決める。
 * 数える回は DB に持つ（[DownloadNoticeRepository]。数え始めるのは `DownloadQueue.markDone`）ので、Worker が止められて後で再開しても漏れない。
 *
 * 出ている通知は、裏の同期で回が手元から消えることがあるので、同期の後に [rebuild] で直す。
 *
 * [post]・[rebuild]・[clear] は同時に走らせない（出す途中で数え直されると、数え直した後に通知が残るため）。どれも失敗はログに残すだけで
 * 投げない（通知の失敗で、ダウンロードや同期の結果、ログアウトを変えない）。
 */
@Singleton
class DownloadNotice @Inject constructor(
    private val repository: DownloadNoticeRepository,
    private val notifier: DownloadNotifier,
    private val foreground: AppForeground,
) {
    private val mutex = Mutex()

    /**
     * ダウンロードの待ち行列が空になったときに呼ぶ。DB から引き直し、手元にある回が 0 なら通知を消す。まだ通知に出していない回があれば、
     * 溜めた分を全部合わせて出す（出ていれば置き換える）。無ければ何もしない（利用者が払った通知を、何も落ちていないのに出し直さない）。
     * アプリが前面にある間は何もしない（[clear] が数え直す）。出せなかった（通知が許可されていない）回は、出していないままにする。
     */
    suspend fun post() = guarded("post") {
        if (foreground.isForeground) return@guarded
        val episodes = repository.listNoticed()
        if (episodes.isEmpty()) {
            notifier.cancel()
        } else if (episodes.any { !it.posted } && notifier.show(downloadNotificationContent(episodes), episodes.size)) {
            repository.markNoticePosted(episodes.map { it.episodeId })
        }
    }

    /**
     * 裏の同期の後に呼ぶ。出ている通知を、通知に出した回のうち今も手元にある回で組み直す。回が減っていれば、通知の時刻を引き継いで置き換え、
     * 0 なら消す。減っていなければ触らない。通知が出ていなければ何もしない。アプリが前面にある間は何もしない。
     *
     * [post] と違い、まだ通知に出していない回は入れず（次の [post] が足す）、新しくは出さず、数える回の記録も書き換えない
     * （払った通知の後に新しい回が落ちたら、[post] は払う前の分も合わせて出す）。
     */
    suspend fun rebuild() = guarded("rebuild") {
        if (foreground.isForeground) return@guarded
        val current = notifier.current() ?: return@guarded
        val episodes = repository.listNoticed().filter { it.posted }
        if (episodes.isEmpty()) {
            notifier.cancel()
        } else if (episodes.size < current.episodeCount) {
            notifier.show(downloadNotificationContent(episodes), episodes.size, current.postedAt)
        }
    }

    /** 通知を消し、溜めた分を 0 に数え直す。アプリを前面に出したとき・ログアウトと取得元を変える前・401 でログアウトするときに呼ぶ。 */
    suspend fun clear() = guarded("clear") {
        notifier.cancel()
        repository.clearNotice()
    }

    private suspend fun guarded(what: String, block: suspend () -> Unit) {
        try {
            mutex.withLock { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not $what the download notification", e)
        }
    }

    private companion object {
        const val TAG = "DownloadNotice"
    }
}

/** 本文に並べる回の数。これより多い分は「ほか N 回」の 1 行にまとめる。 */
private const val MAX_LINES = 5

/** 通知の中身。[episodes] は公開日の新しい順（[DownloadNoticeRepository.listNoticed] の順）で、空でない。 */
internal fun downloadNotificationContent(episodes: List<NoticedEpisode>): DownloadNotificationContent {
    val lines = episodes.take(MAX_LINES).map<NoticedEpisode, UiText> {
        UiText.Res(R.string.download_notification_line, it.programName, it.title)
    }
    val rest = episodes.size - lines.size
    return DownloadNotificationContent(
        title = UiText.Plural(R.plurals.download_notification_title, episodes.size),
        lines = if (rest > 0) lines + UiText.Plural(R.plurals.download_notification_more, rest) else lines,
    )
}

package dev.tseki.kikidame.testing

import dev.tseki.kikidame.download.DownloadNotificationContent
import dev.tseki.kikidame.download.DownloadNotifier
import dev.tseki.kikidame.download.ShownDownloadNotification

/**
 * ダウンロードの通知を出さずに、出した中身を残す [DownloadNotifier]。[showing] は今出ている中身（消すか [swipeAway] で null）。
 * 時刻を指定せずに出した通知の時刻は、出すたびに違う値にする（引き継いだ時刻と出し直した時刻を見分けるため）。
 * [allowed] が false なら、通知が許可されていない端末と同じく何も出さずに false を返す。
 */
class RecordingDownloadNotifier(var allowed: Boolean = true) : DownloadNotifier {
    val shown = mutableListOf<DownloadNotificationContent>()
    var showing: DownloadNotificationContent? = null
        private set

    private var state: ShownDownloadNotification? = null
    private var clock = 0L

    override fun show(content: DownloadNotificationContent, episodeCount: Int, postedAt: Long?): Boolean {
        if (!allowed) return false
        shown += content
        showing = content
        state = ShownDownloadNotification(episodeCount, postedAt ?: ++clock)
        return true
    }

    override fun current(): ShownDownloadNotification? = state

    override fun cancel() {
        showing = null
        state = null
    }

    /** 利用者が通知を払う。アプリには何も伝わらない。 */
    fun swipeAway() = cancel()
}

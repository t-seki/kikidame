package dev.tseki.kikidame.testing

import dev.tseki.kikidame.download.DownloadNotificationContent
import dev.tseki.kikidame.download.DownloadNotifier

/**
 * ダウンロードの通知を出さずに、出した中身を残す [DownloadNotifier]。[showing] は今出ている中身（消すか [swipeAway] で null）。
 * [allowed] が false なら、通知が許可されていない端末と同じく何も出さずに false を返す。
 */
class RecordingDownloadNotifier(var allowed: Boolean = true) : DownloadNotifier {
    val shown = mutableListOf<DownloadNotificationContent>()
    var showing: DownloadNotificationContent? = null
        private set

    override fun show(content: DownloadNotificationContent): Boolean {
        if (!allowed) return false
        shown += content
        showing = content
        return true
    }

    override fun cancel() {
        showing = null
    }

    /** 利用者が通知を払う。アプリには何も伝わらない。 */
    fun swipeAway() {
        showing = null
    }
}

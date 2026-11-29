package dev.tseki.kikidame

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.tseki.kikidame.download.DownloadNotice
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * `ProcessLifecycleOwner` に付けて、アプリが前面に出る・離れるのを受ける。前面にあるかを [foreground] に書き、前面に出たら
 * ダウンロードの通知を消して数え直し、[onForeground] を呼ぶ。
 */
class AppForegroundObserver(
    private val foreground: AppForeground,
    private val scope: CoroutineScope,
    private val downloadNotice: DownloadNotice,
    private val onForeground: suspend () -> Unit,
) : DefaultLifecycleObserver {
    override fun onStart(owner: LifecycleOwner) {
        // 数え直しより先に、ここで同期に書く（この後に落ち終えた回は数えない）
        foreground.isForeground = true
        scope.launch { downloadNotice.clear() }
        scope.launch { onForeground() }
    }

    override fun onStop(owner: LifecycleOwner) {
        foreground.isForeground = false
    }
}

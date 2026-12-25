package dev.tseki.kikidame.ui.settings

import android.util.Log
import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.sync.LibraryRefresher
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.withErrorDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 手元の回をまとめて削除する操作（取得元に見つからない番組の削除と、内訳で選んだ回の削除）に共通の守り。
 *
 * - 確認を出し、確定ではその時点の対象 [T] だけを消す
 * - 同期の間（操作による同期も裏の同期も）は確認を出さない。確認の後に同期が始まっていたら、消さずに [syncingMessage] を出す
 * - 聴いている回（[NowPlaying.excludedFromSync]）は、確定の時点のものを削除に渡して残させる
 *
 * 対象の求め方、削除の呼び出し、結果の文言は、操作ごとに渡す。
 */
internal class BulkDeletion<T : Any>(
    private val scope: CoroutineScope,
    private val refresher: LibraryRefresher,
    private val nowPlaying: NowPlaying,
    private val message: MutableStateFlow<UiText?>,
    private val syncingMessage: UiText,
    private val logTag: String,
    private val logMessage: String,
) {
    /** 画面が削除の操作を無効にするのに使う。 */
    val isSyncing: StateFlow<Boolean> = combine(refresher.isRefreshing, refresher.isSyncingInBackground, ::anySync)
        .stateIn(scope, SharingStarted.WhileSubscribed(5_000), false)

    /** 判定に使う今の値。[isSyncing] は購読が無い間は更新されないので、読まない。 */
    private val isSyncingNow: Boolean
        get() = anySync(refresher.isRefreshing.value, refresher.isSyncingInBackground.value)

    private fun anySync(refreshing: Boolean, inBackground: Boolean) = refreshing || inBackground

    /** 確認のダイアログに出している対象。null なら出していない。 */
    private val _confirm = MutableStateFlow<T?>(null)
    val confirm: StateFlow<T?> = _confirm

    /** 消している間だけ true。結果の文言を入れてから false に戻す。 */
    private val _isDeleting = MutableStateFlow(false)
    val isDeleting: StateFlow<Boolean> = _isDeleting

    /** [target] が対象を返せば確認を出す（null なら消すものが無い）。 */
    fun request(target: () -> T?) {
        if (isSyncingNow) return
        target()?.let { _confirm.value = it }
    }

    /** 対象の取得が中断する [request]。失敗したら失敗の文言を出す。 */
    fun requestAsync(target: suspend () -> T?) {
        if (isSyncingNow) return
        scope.launch {
            reportingFailure { target()?.let { _confirm.value = it } }
        }
    }

    fun cancel() {
        _confirm.value = null
    }

    /** 確認の後。[delete] は確認に出した対象を消し（[except] の回は残す）、知らせる文言を返す（知らせないなら null）。 */
    fun confirm(delete: suspend (target: T, except: EpisodeId?) -> UiText?) {
        val target = _confirm.value ?: return
        _confirm.value = null
        if (isSyncingNow) {
            message.value = syncingMessage
            return
        }
        _isDeleting.value = true
        scope.launch {
            try {
                reportingFailure { delete(target, nowPlaying.excludedFromSync)?.let { message.value = it } }
            } finally {
                _isDeleting.value = false
            }
        }
    }

    private suspend fun reportingFailure(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(logTag, logMessage, e)
            message.value = UiText.Res(R.string.episode_list_msg_action_failed).withErrorDetail(e::class.simpleName)
        }
    }
}

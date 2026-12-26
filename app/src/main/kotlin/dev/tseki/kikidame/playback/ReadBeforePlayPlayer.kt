package dev.tseki.kikidame.playback

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingSimpleBasePlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.PlaybackRules
import dev.tseki.kikidame.domain.PlaybackSharingRules
import dev.tseki.kikidame.domain.PlaybackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.seconds

/**
 * 再生の共有（ADR 0010 の決定 5）の「▶ の直前の読み込み」。セッションに渡すプレイヤーで、鳴らし始める（playWhenReady を立てる）前に
 * [refresh] で取得元の値を 1 回だけ読み、取得元の値を採ると決まったら、その位置（[PlaybackRules.resumePosition]）へ移ってから鳴らす。
 * 一時停止からの再開も同じ。画面・通知・Android Auto・ヘッドセットのボタンのどれから押しても、ここを通る。
 *
 * 待つのは [refresh] の打ち切り（[PlaybackSharingRules.READ_BEFORE_PLAY_TIMEOUT]）まで。失敗・打ち切りは手元の値で鳴らす。共有しない取得元では
 * [refresh] がすぐ null を返す。待っている間に一時停止が来たら、読み込みを捨てて鳴らさない。
 * 待っている間に出力先が外れた（ヘッドセットや Bluetooth が切れた。ACTION_AUDIO_BECOMING_NOISY）ときも、受ける側（PlaybackService）が
 * [cancelPendingPlay] を呼んで待っていた ▶ を取り消す。待っている間は中の ExoPlayer の「出力先が外れたら止める」（setHandleAudioBecomingNoisy）が
 * まだ効かず、そのままだと読み込みの後にスピーカーで鳴り始めるため。
 *
 * 待っている間に、同じ回の中で位置が動かされたら（このプレイヤーに届いたシーク）、採ると決まっても取得元の位置へは移らず、動かした位置から
 * 鳴らす（ADR 0020）。読み終わりは待つ。中の [player] に直に届くシーク（[ResumeOnTransition] が手元の保存位置へ移るもの）は数えない。
 *
 * あわせて、届いた `setMediaItems` の `mediaId` の並びが今のキューと完全に同じなら、キューを差し替えずに開始の回・位置への seek に替える。
 * 比べることと当てることを、このプレイヤーで続けて行う: 呼び出し側（コントローラ）で比べて index の seek を送ると、届くまでに
 * [QueueFollower] が項目を足し引きして index がずれ、別の回に着きうる。並びが違えば差し替えるので、どちらでも着くのは
 * 届いた項目の `startIndex` の回。seek にするのは、遷移の理由が [Player.MEDIA_ITEM_TRANSITION_REASON_SEEK] になり、
 * [ResumeOnTransition]（保存位置と取得元の値の読み込み）が働くため。
 *
 * [scope] は [player] のアプリケーションスレッドで動くこと（Player はスレッド拘束）。
 */
// ForwardingSimpleBasePlayer は unstable API。クラス単位で opt-in する
@OptIn(UnstableApi::class)
class ReadBeforePlayPlayer(
    private val player: Player,
    private val scope: CoroutineScope,
    private val refresh: suspend (EpisodeId) -> PlaybackState?,
) : ForwardingSimpleBasePlayer(player) {
    /** 読んでいる途中の鳴らし始め。一時停止などの次の指示で捨てる。 */
    private var reading: ListenableFuture<*>? = null

    /** ▶ を押した後に（別の回へ移ったなら、最後に移った後に）、同じ回の中で位置が動かされた。 */
    private var moved = false

    /**
     * 待っている ▶ があれば取り消して鳴らさない（画面・通知・セッションの状態は一時停止に戻る）。待っていなければ何もしない
     * （鳴っている最中の出力先の変化は、中の ExoPlayer に任せる）。[player] のアプリケーションスレッドで呼ぶこと。
     */
    fun cancelPendingPlay() {
        val pending = reading ?: return
        reading = null
        pending.cancel(true)
    }

    override fun handleSetMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long): ListenableFuture<*> {
        if (startIndex == C.INDEX_UNSET || !isQueued(mediaItems)) return super.handleSetMediaItems(mediaItems, startIndex, startPositionMs)
        player.seekTo(startIndex, startPositionMs)
        return Futures.immediateVoidFuture()
    }

    /** [mediaItems] の `mediaId` の並びが、中のプレイヤーの今のキューと完全に同じ。 */
    private fun isQueued(mediaItems: List<MediaItem>): Boolean =
        mediaItems.size == player.mediaItemCount && mediaItems.indices.all { mediaItems[it].mediaId == player.getMediaItemAt(it).mediaId }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        // 行き先の無いシーク（最後の回での「次へ」など。INDEX_UNSET）は位置を動かさない
        if (mediaItemIndex != C.INDEX_UNSET) moved = mediaItemIndex == player.currentMediaItemIndex
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        reading?.cancel(true)
        reading = null
        moved = false
        val episodeId = EpisodeMediaItems.episodeId(player.currentMediaItem)
        if (!playWhenReady || player.playWhenReady || episodeId == null) return super.handleSetPlayWhenReady(playWhenReady)
        val future = scope.future {
            val taken = try {
                // refresh は自分で打ち切るが、念のため上限を持つ（DB や接続の情報の読み込みも含めて待ちすぎない）
                withTimeoutOrNull(PlaybackSharingRules.READ_BEFORE_PLAY_TIMEOUT + 1.seconds) { refresh(episodeId) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                null
            }
            if (taken != null && !moved && EpisodeMediaItems.episodeId(player.currentMediaItem) == episodeId) {
                val runtime = EpisodeMediaItems.runtimeOf(player.currentMediaItem)
                val resume = if (runtime != null) PlaybackRules.resumePosition(taken.position, runtime) else taken.position
                player.seekTo(resume.inWholeMilliseconds)
            }
            player.playWhenReady = true
        }
        reading = future
        return future
    }
}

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
import dev.tseki.kikidame.domain.PlaybackStateRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * 回を再生し始める位置（手元の保存位置か、取得元の値か）を決める。セッションに渡すプレイヤーで、あわせて中の [player] の
 * 遷移を自分で聞く。作るだけで両方が働くので、呼ぶ側は、ほかの部品には中の [player] を、セッションにはこのプレイヤーを渡す。
 *
 * ## ▶ の直前の読み込み（再生の共有、ADR 0010 の決定 5）
 *
 * 鳴らし始める（playWhenReady を立てる）前に [refresh] で取得元の値を 1 回だけ読み、取得元の値を採ると決まったら、
 * その位置（[PlaybackRules.resumePosition]）へ移ってから鳴らす。一時停止からの再開も同じ。画面・通知・Android Auto・
 * ヘッドセットのボタンのどれから押しても、ここを通る。
 *
 * 待つのは [refresh] の打ち切り（[PlaybackSharingRules.READ_BEFORE_PLAY_TIMEOUT]）まで。失敗・打ち切りは手元の値で鳴らす。共有しない取得元では
 * [refresh] がすぐ null を返す。待っている間に一時停止が来たら、読み込みを捨てて鳴らさない。
 * 待っている間に出力先が外れた（ヘッドセットや Bluetooth が切れた。ACTION_AUDIO_BECOMING_NOISY）ときも、受ける側（PlaybackService）が
 * [cancelPendingPlay] を呼んで待っていた ▶ を取り消す。待っている間は中の ExoPlayer の「出力先が外れたら止める」（setHandleAudioBecomingNoisy）が
 * まだ効かず、そのままだと読み込みの後にスピーカーで鳴り始めるため。
 *
 * ## 別の回に入ったとき
 *
 * 前後の回への移動・自動遷移で新しい回に入ったら、手元の保存位置へ移る。Media3 のプレイリストは先頭の回にしか開始位置を持てないので、
 * 遷移時に補う。プレイリスト差し替え時（[Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED]）は呼び出し側が開始位置を渡しているので、
 * 保存位置へはシークしない。
 *
 * 再生の共有（ADR 0010 の決定 5、ADR 0018、ADR 0019）: 遷移の時点で鳴らしている（このプレイヤーの [Player.getPlayWhenReady] が立っている。
 * 再生し終えて止まっている間と、▶ の読み込みを待っている間も含む）ときだけ、別の回に入ったら手元の保存位置へ移った後に
 * [refresh] で取得元の値を 1 回だけ読み、取得元の値を採ると決まったらその位置へ移り直す（鳴り始めは止めず、読めた後に移る）。
 * 鳴らしていなければ（一時停止中・初めて積むとき）、どの理由の遷移でも、続く ▶ で読むので、遷移では読まない。
 * 聴いている回の項目を差し替えただけ（画像を載せるなど）の遷移では読まない。
 *
 * 中の [player] の playWhenReady は、▶ の読み込みを待っている間はまだ偽だが、このプレイヤーは立てて見せる。待っている間に入った回を
 * 「鳴らしていない」とみなすと、待ちが明けたときに一度も読まれずに鳴るため、このプレイヤーの値で見る。
 *
 * ## 動かされた位置は上書きしない（ADR 0020）
 *
 * ▶ の読み込みを待っている間に、同じ回の中で位置が動かされたら（このプレイヤーに届いたシーク）、採ると決まっても取得元の位置へは移らず、
 * 動かした位置から鳴らす。読み終わりは待つ。中の [player] に直に届くシーク（遷移の側が手元の保存位置へ移るもの）は数えない。
 *
 * 遷移で入った回では、手元の保存位置への移動も、取得元の位置への移動も、読み終える前に、入った回で誰かが位置を動かしていたら
 * （中の [player] のシーク。▶ の読み込みが採った取得元の位置へ移った、人がシークバーを動かした、など）行わない。遷移の側が
 * 手元の保存位置へ移った分は数えない。別の回へ移って戻ったら、入り直した時点から数え直す。一時停止中に回へ入ってすぐ ▶ すると、
 * 遷移の側の DB の読み出しと ▶ の読み込みが別々に走り、取得元の読み込みが先に終わると、採った位置を手元の位置で上書きしてしまうため。
 *
 * ## 同じ並びの `setMediaItems`
 *
 * 届いた `setMediaItems` の `mediaId` の並びが今のキューと完全に同じなら、キューを差し替えずに開始の回・位置への seek に替える。
 * 比べることと当てることを、このプレイヤーで続けて行う: 呼び出し側（コントローラ）で比べて index の seek を送ると、届くまでに
 * [QueueFollower] が項目を足し引きして index がずれ、別の回に着きうる。並びが違えば差し替えるので、どちらでも着くのは
 * 届いた項目の `startIndex` の回。seek にするのは、遷移の理由が [Player.MEDIA_ITEM_TRANSITION_REASON_SEEK] になり、
 * 保存位置と取得元の値の読み込みが働くため。
 *
 * [scope] は [player] のアプリケーションスレッドで動くこと（Player はスレッド拘束）。
 */
// ForwardingSimpleBasePlayer は unstable API。クラス単位で opt-in する
@OptIn(UnstableApi::class)
class PlaybackStartPosition(
    private val player: Player,
    private val repository: PlaybackStateRepository,
    private val scope: CoroutineScope,
    private val refresh: suspend (EpisodeId) -> PlaybackState?,
) : ForwardingSimpleBasePlayer(player) {
    /** 読んでいる途中の鳴らし始め。一時停止などの次の指示で捨てる。 */
    private var reading: ListenableFuture<*>? = null

    /** ▶ を押した後に（別の回へ移ったなら、最後に移った後に）、このプレイヤーへのシークで同じ回の中の位置が動かされた。 */
    private var movedSincePlay = false

    /** 最後の遷移で入った回。差し替えの遷移が、別の回に入ったのか、同じ回の項目を差し替えただけかを見分ける。 */
    private var entered: EpisodeId? = null

    /**
     * 最後の遷移で今の回に入った後に、中の [player] がシークされた。遷移の側が自分で移った分（[seeking]）は除く。
     * ▶ の読み込みが採った位置へ移った分は数える。
     */
    private var movedSinceEntered = false

    /** 遷移の側がシークしている最中。discontinuity は [Player.seekTo] の中で届くので、その間のものは [movedSinceEntered] に数えない。 */
    private var seeking = false

    /** 手元の保存位置の扱いが済んでいない回。遷移ごとに作り直すので、前の遷移の読み出しが後の遷移の分を下ろすことはない。 */
    private var pending: Pending? = null

    private class Pending(val episodeId: EpisodeId)

    private val transitions = object : Player.Listener {
        override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
            if (reason != Player.DISCONTINUITY_REASON_SEEK || seeking) return
            movedSinceEntered = true
            // 別の回へのシークでは下ろさない。通り過ぎる回の位置を PositionPersister がまだ尋ねる（リスナーの順に依らないように）
            if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) pending = null
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) = enter(mediaItem, reason)
    }

    init {
        player.addListener(transitions)
    }

    /**
     * 入った回で手元の保存位置の扱いが決まるまで（読み出して、移るか移らないかが済むまで）は真。その間のプレイヤーの位置は回の先頭で、
     * 聴いた位置ではないので、[PositionPersister] は保存しない。保存すると行が未送信になり、取得元で進んだ位置より手元が新しいと
     * みなされる（[PlaybackSharingRules.decide]）。同じ回の中でほかから位置が動かされたら、その位置は聴く人が選んだものなので、すぐに偽になる。
     */
    fun isResumePending(episodeId: EpisodeId): Boolean = pending?.episodeId == episodeId

    /** 中の [player] の遷移を聞くのをやめる。 */
    fun detach() = player.removeListener(transitions)

    /**
     * 待っている ▶ があれば取り消して鳴らさない（画面・通知・セッションの状態は一時停止に戻る）。待っていなければ何もしない
     * （鳴っている最中の出力先の変化は、中の ExoPlayer に任せる）。[player] のアプリケーションスレッドで呼ぶこと。
     */
    fun cancelPendingPlay() {
        val future = reading ?: return
        reading = null
        future.cancel(true)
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
        if (mediaItemIndex != C.INDEX_UNSET) movedSincePlay = mediaItemIndex == player.currentMediaItemIndex
        return super.handleSeek(mediaItemIndex, positionMs, seekCommand)
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        reading?.cancel(true)
        reading = null
        movedSincePlay = false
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
            if (taken != null && !movedSincePlay && EpisodeMediaItems.episodeId(player.currentMediaItem) == episodeId) {
                val runtime = EpisodeMediaItems.runtimeOf(player.currentMediaItem)
                val resume = if (runtime != null) PlaybackRules.resumePosition(taken.position, runtime) else taken.position
                // moveTo は使わない。このシークは movedSinceEntered に数えさせ、後から終わる手元の読み出しに上書きさせない
                player.seekTo(resume.inWholeMilliseconds)
            }
            player.playWhenReady = true
        }
        reading = future
        return future
    }

    /** 中の [player] の遷移。手元の保存位置へ移り、鳴らしていれば取得元の値も読んで移り直す。 */
    private fun enter(mediaItem: MediaItem?, reason: Int) {
        val episodeId = EpisodeMediaItems.episodeId(mediaItem)
        val previous = entered
        entered = episodeId
        val replaced = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        // 差し替えでも、聴いている回の項目を差し替えただけ（画像を載せる EpisodeImageAttacher など）なら、別の回に入っていない
        if (replaced && episodeId == previous) return
        // 遷移のシーク（次へ・前へ・同じ並びの回を開く）の discontinuity は、この遷移より先に届いているので、ここで下ろす
        movedSinceEntered = false
        pending = null
        if (episodeId == null) return
        // まだ鳴らさないなら、続く ▶ の読み込みに任せる（遷移と ▶ で 2 回読まない。ADR 0019）。中の player ではなく自分の値を見る
        val read = playWhenReady
        if (replaced && !read) return
        val runtime = EpisodeMediaItems.runtimeOf(mediaItem) ?: return
        // 保存の側（PositionPersister）がこの遷移の後の isPlaying の変化を受ける前に立てる
        val entering = if (replaced) null else Pending(episodeId)
        pending = entering
        scope.launch {
            if (entering != null) {
                try {
                    val saved = repository.get(episodeId)
                    // 読んでいる間に位置が動いていたら（▶ の読み込みが取得元の位置へ移った、人がシークした）、それを手元の位置で上書きしない
                    if (saved != null && !movedSinceEntered) moveTo(episodeId, saved.position, runtime, evenToStart = false)
                } finally {
                    if (pending === entering) pending = null
                }
            }
            if (!read) return@launch
            val taken = runCatching { refresh(episodeId) }.getOrNull() ?: return@launch
            // 読んでいる間に位置が動いていたら、取得元の位置でも上書きしない（ADR 0020。採った値は手元に入ったまま）
            if (movedSinceEntered) return@launch
            // 取得元の値を採ったら、先頭（ほかで聴き終えた・先頭に戻した）でも移る（手元の位置へ移った後なので）
            moveTo(episodeId, taken.position, runtime, evenToStart = true)
        }
    }

    /**
     * [episodeId] の [position] の規則（[PlaybackRules.resumePosition]）の再開位置へ移る。遷移後に別の回へ移っていたら何もしない。
     * [evenToStart] が false なら先頭（0）へは移らない（遷移した直後は先頭にいる）。
     */
    private fun moveTo(episodeId: EpisodeId, position: Duration, runtime: Duration, evenToStart: Boolean) {
        if (EpisodeMediaItems.episodeId(player.currentMediaItem) != episodeId) return
        val resume = PlaybackRules.resumePosition(position, runtime)
        if (!evenToStart && resume.inWholeMilliseconds <= 0) return
        seeking = true
        try {
            player.seekTo(resume.inWholeMilliseconds)
        } finally {
            seeking = false
        }
    }
}

package dev.tseki.kikidame.playback
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.PlaybackRules
import dev.tseki.kikidame.domain.PlaybackState
import dev.tseki.kikidame.domain.PlaybackStateRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
/**
 * 前後の回への移動・自動遷移で新しい回に入ったとき、保存位置（[PlaybackRules.resumePosition]）へシークする。
 * Media3 のプレイリストは先頭の回にしか開始位置を持てないので、遷移時に補う。
 * プレイリスト差し替え時（[Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED]）は
 * 呼び出し側が開始位置を渡しているので、保存位置へはシークしない。
 *
 * 再生の共有（ADR 0010 の決定 5、ADR 0018、ADR 0019）: 遷移の時点で鳴らしている（[session] の [Player.getPlayWhenReady] が立っている。
 * 再生し終えて止まっている間と、▶ の読み込みを待っている間も含む）ときだけ、別の回に入ったら手元の保存位置へ移った後に
 * [refresh] で取得元の値を 1 回だけ読み、取得元の値を採ると決まったらその位置へ移り直す（鳴り始めは止めず、読めた後に移る）。
 * 鳴らしていなければ（一時停止中・初めて積むとき）、どの理由の遷移でも、続く ▶ で [ReadBeforePlayPlayer] が読むので、ここでは読まない。
 * 聴いている回の項目を差し替えただけ（画像を載せるなど）の遷移では読まない。
 * 共有しない取得元では [refresh] がすぐ null を返す。
 *
 * 手元の保存位置への移動も、取得元の位置への移動も、読み終える前に、入った回で誰かが位置を動かしていたら（中の [player] のシーク。
 * ▶ の読み込みが採った取得元の位置へ移った、人がシークバーを動かした、など）行わない（ADR 0020）。ここで手元の保存位置へ移った分は数えない。
 * 別の回へ移って戻ったら、入り直した時点から数え直す。一時停止中に回へ入ってすぐ ▶ すると、遷移の側の DB の読み出しと
 * ▶ の読み込み（[ReadBeforePlayPlayer]）が別々に走り、取得元の読み込みが先に終わると、採った位置を手元の位置で上書きしてしまうため。
 * ▶ の側が中の [player] へ seekTo して [Player.DISCONTINUITY_REASON_SEEK] が出ることに頼る（▶ の側を変えるときはここも見る）。
 *
 * 入った回で手元の保存位置の扱いが決まるまで（読み出して、移るか移らないかが済むまで）は、[isResumePending] が真になる。
 * その間のプレイヤーの位置は回の先頭で、聴いた位置ではないので、[PositionPersister] は保存しない。保存すると行が未送信になり、
 * 取得元で進んだ位置より手元が新しいとみなされる（[PlaybackSharingRules.decide]）。同じ回の中でほかから位置が動かされたら、
 * その位置は聴く人が選んだものなので、すぐに偽になる。
 *
 * [session] はセッションに渡した包み（[ReadBeforePlayPlayer]）。▶ の読み込みを待っている間、中の [player] の playWhenReady はまだ偽だが、
 * 包みは立てて見せる。待っている間に入った回を「鳴らしていない」とみなすと、待ちが明けたときに一度も読まれずに鳴るため、包みの値で見る。
 */
class ResumeOnTransition(
    private val player: Player,
    private val repository: PlaybackStateRepository,
    private val scope: CoroutineScope,
    private val session: Player = player,
    private val refresh: suspend (EpisodeId) -> PlaybackState? = { null },
) : Player.Listener {
    /** 最後の遷移で入った回。差し替えの遷移が、別の回に入ったのか、同じ回の項目を差し替えただけかを見分ける。 */
    private var entered: EpisodeId? = null

    /** 最後の遷移で今の回に入った後に、このクラスのほかの誰かが中の [player] をシークした（[Player.DISCONTINUITY_REASON_SEEK]）。 */
    private var moved = false

    /** このクラスがシークしている最中。discontinuity は [Player.seekTo] の中で届くので、その間のものは [moved] に数えない。 */
    private var seeking = false

    /** 手元の保存位置の扱いが済んでいない回。遷移ごとに作り直すので、前の遷移の読み出しが後の遷移の分を下ろすことはない。 */
    private var pending: Pending? = null

    private class Pending(val episodeId: EpisodeId)

    fun isResumePending(episodeId: EpisodeId): Boolean = pending?.episodeId == episodeId

    fun attach() = player.addListener(this)
    fun detach() = player.removeListener(this)
    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (reason != Player.DISCONTINUITY_REASON_SEEK || seeking) return
        moved = true
        // 別の回へのシークでは下ろさない。通り過ぎる回の位置を PositionPersister がまだ尋ねる（リスナーの順に依らないように）
        if (oldPosition.mediaItemIndex == newPosition.mediaItemIndex) pending = null
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        val episodeId = EpisodeMediaItems.episodeId(mediaItem)
        val previous = entered
        entered = episodeId
        val replaced = reason == Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED
        // 差し替えでも、聴いている回の項目を差し替えただけ（画像を載せる EpisodeImageAttacher など）なら、別の回に入っていない
        if (replaced && episodeId == previous) return
        // 遷移のシーク（次へ・前へ・同じ並びの回を開く）の discontinuity は、この遷移より先に届いているので、ここで下ろす
        moved = false
        pending = null
        if (episodeId == null) return
        // まだ鳴らさないなら、続く ▶ の読み込み（ReadBeforePlayPlayer）に任せる（遷移と ▶ で 2 回読まない。ADR 0019）
        val read = session.playWhenReady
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
                    if (saved != null && !moved) seekTo(episodeId, saved.position, runtime, evenToStart = false)
                } finally {
                    if (pending === entering) pending = null
                }
            }
            if (!read) return@launch
            val taken = runCatching { refresh(episodeId) }.getOrNull() ?: return@launch
            // 読んでいる間に位置が動いていたら、取得元の位置でも上書きしない（ADR 0020。採った値は手元に入ったまま）
            if (moved) return@launch
            // 取得元の値を採ったら、先頭（ほかで聴き終えた・先頭に戻した）でも移る（手元の位置へ移った後なので）
            seekTo(episodeId, taken.position, runtime, evenToStart = true)
        }
    }

    /**
     * [episodeId] の [position] の規則（[PlaybackRules.resumePosition]）の再開位置へ移る。遷移後に別の回へ移っていたら何もしない。
     * [evenToStart] が false なら先頭（0）へは移らない（遷移した直後は先頭にいる）。
     */
    private fun seekTo(episodeId: EpisodeId, position: kotlin.time.Duration, runtime: kotlin.time.Duration, evenToStart: Boolean) {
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

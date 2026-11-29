package dev.tseki.kikidame.playback

import androidx.media3.common.Player
import dev.tseki.kikidame.domain.Episode
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.EpisodeOrder
import dev.tseki.kikidame.domain.EpisodeWithState
import dev.tseki.kikidame.domain.LibraryRepository
import dev.tseki.kikidame.domain.Program
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch

/**
 * 再生中のキューを、聴いている回の番組の手元にある回の増減に追従させる。手元の回の絞り方と並べ方は [ProgramQueue] と同じ
 * （[LibraryRepository.observePlayableEpisodes]）。[PlaybackService] がプレイヤーに付けるので、どの入口で積んだキューにも効く。
 *
 * 増えた回は [EpisodeOrder] の順で入るべき位置に足し、手元から消えた回は外す。並べ直しはせず、残る項目は差し替えない。
 * 聴いている回は手元から消えても外さず、聴いている回でなくなった時点で突き合わせ直す。再生の指示は出さない。
 * 手元の回の集合が変わらない更新（差し替え、題・尺、再生済み・固定）ではキューを触らない。キューが空の間は何も購読しない。
 *
 * [scope] は [player] のアプリケーションスレッドで動くこと（Player はスレッド拘束）。
 */
class QueueFollower(
    private val player: Player,
    private val library: LibraryRepository,
    private val scope: CoroutineScope,
) : Player.Listener {
    /** 追っている番組。[known] はこの番組の回と分かっているもの（手元から消えた回も、並び順の比較に使うので残す）。 */
    private class Following(first: Episode, val program: Program?) {
        val known = mutableMapOf(first.id to first)
        var local: List<EpisodeWithState>? = null
    }

    private var job: Job? = null
    private var following: Following? = null

    /** [job] がこの回の番組を引いて始まった。同じ回のままイベントが重なっても引き直さない。 */
    private var startedFor: EpisodeId? = null

    fun attach() = player.addListener(this)

    fun detach() {
        player.removeListener(this)
        stop()
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (!events.containsAny(Player.EVENT_TIMELINE_CHANGED, Player.EVENT_MEDIA_ITEM_TRANSITION)) return
        val id = EpisodeMediaItems.episodeId(player.currentMediaItem) ?: return stop()
        val state = following
        when {
            state != null && id in state.known -> reconcile(state)
            state != null || id != startedFor -> start(id)
        }
    }

    private fun stop() {
        job?.cancel()
        job = null
        following = null
        startedFor = null
    }

    /** [id] の番組を引いて、その手元の回の購読に切り替える。 */
    private fun start(id: EpisodeId) {
        stop()
        startedFor = id
        job = scope.launch {
            val target = library.getEpisode(id)?.episode ?: return@launch
            val state = Following(target, library.getProgram(target.programId))
            following = state
            library.observePlayableEpisodes(target.programId)
                .distinctUntilChangedBy { local -> local.map { it.episode.id }.toSet() }
                .collect { local ->
                    local.forEach { state.known[it.episode.id] = it.episode }
                    state.local = local
                    reconcile(state)
                }
        }
    }

    private fun reconcile(state: Following) {
        val local = state.local ?: return
        // 聴いている回がこの番組でなければ触らない（別の番組を積んだ直後や、キューを空にした直後に、前の番組の値が届きうる）
        if (EpisodeMediaItems.episodeId(player.currentMediaItem) !in state.known) return
        val localIds = local.mapTo(HashSet()) { it.episode.id }
        for (index in player.mediaItemCount - 1 downTo 0) {
            if (index != player.currentMediaItemIndex && queueIds()[index] !in localIds) player.removeMediaItem(index)
        }
        for (episode in local) {
            val queued = queueIds()
            if (episode.episode.id in queued) continue
            val later = queued.indexOfFirst { id -> state.known[id]?.let { EpisodeOrder.compare(it, episode.episode) > 0 } == true }
            player.addMediaItem(if (later < 0) player.mediaItemCount else later, EpisodeMediaItems.toMediaItem(episode, state.program))
        }
    }

    private fun queueIds(): List<EpisodeId?> = (0 until player.mediaItemCount).map { EpisodeMediaItems.episodeId(player.getMediaItemAt(it)) }
}

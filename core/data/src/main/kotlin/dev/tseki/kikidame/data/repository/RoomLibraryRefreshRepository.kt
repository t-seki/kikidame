package dev.tseki.kikidame.data.repository

import android.util.Log
import androidx.room.withTransaction
import dev.tseki.kikidame.data.db.EpisodeEntity
import dev.tseki.kikidame.data.db.KikidameDatabase
import dev.tseki.kikidame.data.db.ProgramEntity
import dev.tseki.kikidame.data.db.toDomain
import dev.tseki.kikidame.data.session.SessionStore
import dev.tseki.kikidame.data.source.ProgramSyncTimings
import dev.tseki.kikidame.data.source.ScanListener
import dev.tseki.kikidame.data.source.SourceGateway
import dev.tseki.kikidame.data.source.timed
import dev.tseki.kikidame.domain.DownloadRepository
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.LibraryMatching
import dev.tseki.kikidame.domain.LibraryRefreshRepository
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.domain.RefreshResult
import dev.tseki.kikidame.domain.Replacement
import dev.tseki.kikidame.domain.ReplacementCheck
import dev.tseki.kikidame.domain.ScanProgress
import dev.tseki.kikidame.domain.SourceEpisode
import dev.tseki.kikidame.domain.SourceEpisodes
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SourceProgram
import dev.tseki.kikidame.domain.SourceSnapshot
import dev.tseki.kikidame.domain.SnapshotScope
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.domain.SyncInputs
import dev.tseki.kikidame.domain.SyncPlanner
import dev.tseki.kikidame.domain.SyncProgramInput
import dev.tseki.kikidame.domain.Ticks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 取得元の一覧を [SourceGateway] から取得し、突合（[LibraryMatching]）して Room に 1 トランザクションで適用する。
 * 取得元由来の各回は取得元の値で上書きし（取得元が返さないサイズだけ手元の値を残す。出演者は空でも上書き。
 * 共有フォルダのファイルのサイズ・更新日時（`sourceFileSize` / `sourceModifiedAt`）とファイルの版（`sourceVersion`、ADR 0011）も取得元の値で書く）、`LocalFile` は触らない。`PlaybackState` は再生の共有（[PlaybackSharing]）のときだけ書く。
 *
 * 全走査（[refresh]）は同期そのもので、保持ルールによる削除・取得元から消えた各回の除去・ダウンロードの予約まで行う（ADR 0003）。
 * 1 番組の同期（[syncProgram]）は、その番組だけを取り込んで同期する。
 * 共有フォルダの全走査では、取得元がタグを読み終えた番組から先に 1 番組ずつ取り込んで同期し（[syncProgram] と同じ範囲）、
 * 全部を読み終えたら全体を取り込み直して消失を判断する。
 * どの道も、取り込みから番組の画像までの手順は [importAndSync] の 1 本を通る（順序とその理由もそこに書く）。
 *
 * 差し替え（ADR 0011）: 同期（[synchronize]）の中で、手元にある回のファイルが取得元で書き換わったかを見分け、差し替えを予約する。
 *
 * 番組の画像（ADR 0009）は、取り直すのは版（[dev.tseki.kikidame.domain.SourceImage.version]）が変わったときだけ。
 * 全走査の最後に、どの番組の行からも指されていない画像のファイルを消す（[ProgramImageSync.prune]）。
 */
@Singleton
class RoomLibraryRefreshRepository @Inject constructor(
    private val db: KikidameDatabase,
    private val store: SessionStore,
    private val source: SourceGateway,
    private val downloads: DownloadRepository,
    private val clock: Clock,
    private val images: ProgramImageSync,
    private val sharing: PlaybackSharing,
) : LibraryRefreshRepository {
    override suspend fun refresh(
        excluded: () -> Set<EpisodeId>,
        onProgress: (ScanProgress) -> Unit,
        onEnqueued: (Int) -> Unit,
    ): RefreshResult {
        requireReady()
        // 失敗しても記録する。到達できない間、起動時同期が前面に出るたびに積まれないように
        store.saveLastAttemptedAt(clock.now())
        val scanned = ProgramByProgram(excluded, onProgress, onEnqueued)
        val snapshot = source.fetchAll(scanned)
        // 番組ごとに取り込み済みの回は、ここでは変化にならない（予約・削除も済んでいる）。消失の判断と結び直しはここで全体を相手に行う。
        // 番組ごとに取り込んだ番組の画像は版がそろっているので取り直さず、タグを読まなかった番組（新しい回が無い）の画像はここで取る
        val result = importAndSync(snapshot, excluded)
        images.prune()
        store.saveLastFetchedAt(result.fetchedAt)
        return result.copy(
            enqueued = result.enqueued + scanned.enqueued,
            deleted = result.deleted + scanned.deleted,
            removed = result.removed + scanned.removed,
            newEpisodes = result.newEpisodes + scanned.newEpisodes,
        )
    }

    /**
     * 全走査の途中で、読み終えた番組を 1 つずつ取り込む（[importAndSync]）。範囲は [syncProgram] と同じ（[SnapshotScope.Program]）。消失の判断はしない。
     * 数えた変化は、全走査の結果に足す。[excluded]（再生中の回）は番組ごとに読み直す（長い走査の途中で再生を始めた回を消さない）。
     * 予約した数は、その場で [onEnqueued] にも流す。
     */
    private inner class ProgramByProgram(
        private val excluded: () -> Set<EpisodeId>,
        private val onProgress: (ScanProgress) -> Unit,
        private val onEnqueued: (Int) -> Unit,
    ) : ScanListener {
        var newEpisodes = 0
        var enqueued = 0
        var deleted = 0
        var removed = 0

        override fun onTagProgress(read: Int, total: Int) = onProgress(ScanProgress(read, total))

        override suspend fun onProgramScanned(program: SourceProgram, episodes: List<SourceEpisode>) {
            val snapshot = SourceSnapshot(programs = listOf(program), episodes = episodes, scope = SnapshotScope.Program(program.sourceId))
            val result = importAndSync(snapshot, excluded, onlyIfImported = program.sourceId, onEnqueued = onEnqueued)
            newEpisodes += result.newEpisodes
            enqueued += result.enqueued
            deleted += result.deleted
            removed += result.removed
        }
    }

    /**
     * 区間ごとの時間と各回の本数（[ProgramSyncTimings]）を、同期 1 回につき logcat に 1 行だけ出す（数字だけ。リリース版でも出す）。
     * 取得元は、文脈に載せた計測へ取得の各段を書く。
     */
    override suspend fun syncProgram(programId: ProgramId, excluded: Set<EpisodeId>): RefreshResult? {
        requireReady()
        val timings = ProgramSyncTimings()
        val result = withContext(timings) {
            timed({ timings.totalMs = it }) { syncProgramTimed(programId, excluded, timings) }
        }
        if (result != null) Log.i(TAG, timings.summary())
        return result
    }

    private suspend fun syncProgramTimed(programId: ProgramId, excluded: Set<EpisodeId>, timings: ProgramSyncTimings): RefreshResult? =
        when (val fetched = fetchProgramSnapshot(programId, timings) ?: return null) {
            // 消失。何も落とさず何も消さない。番組一覧が無いので結び直しは全体同期に任せる
            ProgramFetch.Gone -> goneProgramResult()
            is ProgramFetch.Found -> importAndSync(fetched.snapshot, { excluded }, timings = timings)
        }

    /**
     * 取り込みから番組の画像までの手順。全体の同期・番組ごとの取り込み・1 番組の同期の 3 つの道が、どれもこれを通る。
     * 順序は次のとおりで、入れ替えない（誤った削除を防ぐ）。
     *
     * 1. 取り込み（[apply]。突合を含む）。削除と予約より前（ADR 0001・0003）
     * 2. 再生の共有の突き合わせ（[PlaybackSharing.reconcile]）。削除と予約より前。取り込んだ再生済みも保持ルールに効かせる（ADR 0010 の決定 6）。
     *    共有しない取得元では何もしない（番組ごとの取り込みを通る共有フォルダも同じ）。結び直した各回の再生の状態は、1 で未送信にしてある
     * 3. 削除と予約（[synchronize]）
     * 4. 番組の画像（[ProgramImageSync.update]）。削除と予約の後（ADR 0009）
     *
     * [excluded]（聴いている回）は、2 と 3 の直前にその都度呼ぶ。2 では手元のままにし、3 では消さない。
     * [onlyIfImported] を渡すと、取り込んだ後にその番組の行が手元に無ければ、そこで終える。
     * [onEnqueued] には、予約した数が 1 以上のとき、3 の直後（画像より前）に流す。
     * 返すのは取り込みの結果に、3 の件数を足したもの。
     */
    private suspend fun importAndSync(
        snapshot: SourceSnapshot,
        excluded: () -> Set<EpisodeId>,
        onlyIfImported: SourceItemId? = null,
        onEnqueued: (Int) -> Unit = {},
        timings: ProgramSyncTimings = ProgramSyncTimings(),
    ): RefreshResult {
        val result = timed({ timings.applyMs = it }) { apply(snapshot) }
        if (onlyIfImported != null && db.programDao().findBySourceItemId(onlyIfImported.value) == null) return result
        timed({ timings.reconcileMs = it }) { sharing.reconcile(snapshot.episodes, excluded()) }
        val outcome = timed({ timings.synchronizeMs = it }) { synchronize(snapshot, excluded()) }
        if (outcome.enqueued > 0) onEnqueued(outcome.enqueued)
        timed({ timings.imagesMs = it }) { images.update(snapshot.programs) }
        return result.copy(enqueued = outcome.enqueued, deleted = outcome.deleted, removed = outcome.removed, onHold = outcome.onHold)
    }

    /** 1 番組の取得の結果。[Found] の snapshot は [SnapshotScope.Program]。 */
    private sealed interface ProgramFetch {
        data object Gone : ProgramFetch
        data class Found(val snapshot: SourceSnapshot) : ProgramFetch
    }

    /**
     * [syncProgram] の前段。番組を取得元から取り、消失を立てる／戻す。
     * 番組が手元に無いか、取得元 ID を持たなければ null。
     */
    private suspend fun fetchProgramSnapshot(programId: ProgramId, timings: ProgramSyncTimings): ProgramFetch? {
        val local = db.programDao().findById(programId.value) ?: return null
        val sourceId = local.sourceItemId?.let(::SourceItemId) ?: return null
        // `ParentId` での各回取得は番組が無くても空を返すので、先に番組そのものを確かめて消失を立てる／戻す
        // 既知の各回は新しい順（取り込み日時、同じなら公開日の降順）で渡す。取得元は先頭の数本で親を引く（ADR 0016）
        val known = db.episodeDao().listByProgram(local.id)
            .map { it.episode }
            .sortedWith(compareByDescending<EpisodeEntity> { it.addedAt }.thenByDescending { it.publishedAt })
            .mapNotNull { it.sourceItemId?.let(::SourceItemId) }
            .toSet()
        timings.knownEpisodes = known.size
        val snapshot = timed({ timings.fetchMs = it }) { source.fetchProgramSnapshot(sourceId, known) }
        timings.episodes = snapshot?.episodes?.size ?: 0
        markGone(local, gone = snapshot == null)
        if (snapshot == null) return ProgramFetch.Gone
        return ProgramFetch.Found(snapshot)
    }

    private fun goneProgramResult() =
        RefreshResult(programs = 0, episodes = 0, linkedPrograms = 0, linkedEpisodes = 0, fetchedAt = clock.now(), onHold = 1)

    /** 消失なら日時を立て（立っていれば残す。[now] を省くとその場の時刻）、消失でなければ消す。 */
    private suspend fun markGone(row: ProgramEntity, gone: Boolean, now: Instant? = null) {
        if (gone) {
            if (row.goneSince == null) db.programDao().setGoneSince(row.id, now ?: clock.now())
        } else {
            if (row.goneSince != null) db.programDao().setGoneSince(row.id, null)
        }
    }

    private suspend fun requireReady(): SessionState.Ready =
        store.current() as? SessionState.Ready ?: throw SourceException.Unauthorized()

    internal suspend fun apply(snapshot: SourceSnapshot): RefreshResult = db.withTransaction {
        val programDao = db.programDao()
        val episodeDao = db.episodeDao()
        val match = LibraryMatching.match(
            localPrograms = programDao.listKeys().map { it.toDomain() },
            localEpisodes = episodeDao.listKeys().map { it.toDomain() },
            source = snapshot,
        )

        for ((programId, sourceId) in match.programLinks) {
            programDao.setSourceItemId(programId.value, sourceId.value)
        }
        for (sp in match.newPrograms) {
            programDao.insert(ProgramEntity(sourceItemId = sp.sourceId.value, name = sp.name, publisherName = sp.publisherName))
        }
        // 番組名・配信元は取得元が正
        val programIdBySourceId = HashMap<SourceItemId, Long>()
        for (sp in snapshot.programs) {
            val row = programDao.findBySourceItemId(sp.sourceId.value) ?: continue
            programIdBySourceId[sp.sourceId] = row.id
            if (row.name != sp.name || row.publisherName != sp.publisherName) {
                programDao.updateNames(row.id, sp.name, sp.publisherName)
            }
        }

        for ((episodeId, sourceId) in match.episodeLinks) {
            episodeDao.setSourceItemId(episodeId.value, sourceId.value)
            // 取得元 ID が変わった回の再生の状態は未送信にし、次の突き合わせで新しい ID に書く（ADR 0010 の決定 7）
            db.playbackStateDao().markRelinked(episodeId.value)
        }
        // 結び直した回は上で取得元 ID を得ているので、ここで挿入されるのは手元に無かった回だけ（これを同期の結果の「新しい回」に数える）
        var newEpisodes = 0
        for (se in snapshot.episodes) {
            val programId = programIdBySourceId[se.programSourceId] ?: continue
            val existing = episodeDao.findBySourceItemId(se.sourceId.value)
            if (existing == null) {
                episodeDao.insert(se.toEntity(programId, existingSize = null))
                newEpisodes++
            } else {
                val updated = se.toEntity(programId, existingSize = existing.sizeBytes).copy(id = existing.id)
                if (updated != existing) episodeDao.update(updated)
            }
        }

        RefreshResult(
            programs = snapshot.programs.size,
            episodes = snapshot.episodes.size,
            linkedPrograms = match.programLinks.size,
            linkedEpisodes = match.episodeLinks.size,
            fetchedAt = clock.now(),
            newEpisodes = newEpisodes,
        )
    }

    private data class SyncOutcome(val enqueued: Int, val deleted: Int, val removed: Int, val onHold: Int)

    /**
     * 取り込み後の Room の状態と全走査の結果から [SyncPlanner] を回し、結論を実行する。
     * 実行順は 除去 → 削除 → 差し替えの予約 → 予約（容量を先に空ける）。[excluded]（再生中の回）は今回は消さず、差し替えも予約しない。
     * 対象の番組は [SourceSnapshot.scope] で決まる（[SnapshotScope.Program] ならその番組だけ。[SyncInputs]）。
     * 差し替えの予約（[reserveReplacements]）は、予約した数（[SyncOutcome.enqueued]）に含める。
     */
    private suspend fun synchronize(snapshot: SourceSnapshot, excluded: Set<EpisodeId>): SyncOutcome {
        val inputs = inputs(snapshot)
        val plan = SyncPlanner.plan(inputs)
        recordGone(inputs)
        var removed = 0
        for (id in plan.remove) {
            if (id in excluded) continue
            downloads.removeEpisode(id)
            removed++
        }
        var deleted = 0
        for (id in plan.delete) {
            if (id in excluded) continue
            downloads.deleteLocal(id)
            deleted++
        }
        val replaced = reserveReplacements(snapshot, excluded)
        val enqueued = downloads.enqueueForSync(plan.download) + replaced
        return SyncOutcome(enqueued = enqueued, deleted = deleted, removed = removed, onHold = plan.onHoldCount)
    }

    /**
     * **差し替え**（ADR 0011）を見分けて予約する。手元にある回（DONE、まだ差し替えを予約していない）のうち [snapshot] に載っている回について、
     * 落としたときの版と一覧の版・大きさを [Replacement] で比べる。[excluded]（聴いている回）は外す（聴いている回でなくなった後の同期で見る）。
     *
     * - 手元の大きさは、ディスク上のファイルの長さ（共有フォルダでは `episodes.sizeBytes` が走査のたびに一覧の値で上書きされるため）。ファイルが無い回は見ない
     * - 取得元への大きさの問い合わせ（[SourceGateway.fetchFileSize]）は、要る回にだけ 1 回ずつ行う。失敗した回は今回は何もしない。
     *   届かない・認証が通らないときは、残りの回も問い合わせない（同期は止めない。画像の取得（[ProgramImageSync.update]）と同じ）
     * - 中身が同じと分かった回は、差し替えずに一覧の版を落としたときの版として書く
     *
     * 予約した数を返す。
     */
    private suspend fun reserveReplacements(snapshot: SourceSnapshot, excluded: Set<EpisodeId>): Int {
        val listed = snapshot.episodes.associateBy { it.sourceId.value }
        val toReplace = ArrayList<EpisodeId>()
        var canAsk = true
        for (row in db.localFileDao().listReplaceCandidates()) {
            currentCoroutineContext().ensureActive()
            val id = EpisodeId(row.episodeId)
            if (id in excluded) continue
            val se = listed[row.sourceItemId] ?: continue
            val localSize = withContext(Dispatchers.IO) { File(row.path).takeIf { it.isFile }?.length() } ?: continue
            var check = Replacement.check(row.sourceVersion, se.version, se.sourceFileSize, localSize)
            if (check == ReplacementCheck.AskSourceSize) {
                val size = if (canAsk) {
                    try {
                        source.fetchFileSize(se.sourceId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: SourceException.Unreachable) {
                        Log.w(TAG, "file size fetch failed; skipping the remaining checks: ${se.sourceId.value}", e)
                        canAsk = false
                        null
                    } catch (e: SourceException.Unauthorized) {
                        Log.w(TAG, "file size fetch failed; skipping the remaining checks: ${se.sourceId.value}", e)
                        canAsk = false
                        null
                    } catch (e: Exception) {
                        Log.w(TAG, "file size fetch failed: ${se.sourceId.value}", e)
                        null
                    }
                } else {
                    null
                }
                check = Replacement.afterSourceSize(size, localSize)
            }
            when (check) {
                ReplacementCheck.Replace -> toReplace += id
                ReplacementCheck.RecordVersion -> se.version?.let { db.localFileDao().setSourceVersion(row.episodeId, it) }
                ReplacementCheck.Keep, ReplacementCheck.AskSourceSize -> Unit
            }
        }
        return if (toReplace.isEmpty()) 0 else downloads.enqueueReplacements(toReplace)
    }

    /**
     * 消失した番組に日時を立て、見つかった（結び直しを含む）番組は消す。到達不能は判断保留だが消失ではないので触らない。
     * 1 番組の同期では対象がその番組だけ。
     */
    private suspend fun recordGone(inputs: List<SyncProgramInput>) {
        val now = clock.now()
        for (input in inputs) {
            val row = db.programDao().findById(input.programId.value) ?: continue
            when (input.source) {
                SourceEpisodes.Gone -> markGone(row, gone = true, now)
                is SourceEpisodes.Known -> markGone(row, gone = false)
                SourceEpisodes.Unavailable -> Unit
            }
        }
    }

    /** Room から番組と各回を読み、[SyncInputs] で入力を組み立てる。 */
    private suspend fun inputs(snapshot: SourceSnapshot): List<SyncProgramInput> {
        val localByProgram = db.episodeDao().listSyncRows().groupBy({ ProgramId(it.programId) }, { it.toDomain() })
        val programs = db.programDao().listAll().map { it.toDomain() }
        return SyncInputs.of(programs, localByProgram, snapshot)
    }

    private companion object {
        const val TAG = "LibraryRefresh"
    }

    /** 取得元が返さない値（サイズ）は手元の値を残す。 */
    private fun SourceEpisode.toEntity(programId: Long, existingSize: Long?) = EpisodeEntity(
        sourceItemId = sourceId.value,
        programId = programId,
        title = title,
        publishedAt = publishedAt,
        addedAt = addedAt,
        runtimeTicks = Ticks.fromDuration(runtime),
        sizeBytes = sizeBytes ?: existingSize ?: 0L,
        container = container,
        performers = performers,
        sourceFileSize = sourceFileSize,
        sourceModifiedAt = sourceModifiedAt,
        sourceVersion = version,
    )
}

package dev.tseki.kikidame.data.repository

import android.util.Log
import dev.tseki.kikidame.data.db.KikidameDatabase
import dev.tseki.kikidame.data.db.ProgramEntity
import dev.tseki.kikidame.data.files.ProgramImageFiles
import dev.tseki.kikidame.data.source.SourceGateway
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceProgram
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 番組の画像（ADR 0009）を取得元にそろえる。画像のファイル（[ProgramImageFiles]）の読み書きと、番組の行の画像の版・パスの更新は、ここだけで行う
 * （「この番組を手元から削除」と「取得元を変える」での消去を除く）。取り込み（[RoomLibraryRefreshRepository]）が呼ぶのは [update] と [prune] の 2 つ。
 */
@Singleton
class ProgramImageSync @Inject constructor(
    private val db: KikidameDatabase,
    private val source: SourceGateway,
    private val images: ProgramImageFiles,
) {
    /** 画像のファイルの書き込み・消去と、行の版・パスの更新を 1 つずつ行う（全走査と 1 番組の同期が重なっても、書いたばかりのファイルを掃除で消さない）。 */
    private val imageLock = Mutex()

    /**
     * 番組の画像を取得元にそろえる（ADR 0009 の決定 2）。[programs] のうち手元に行がある番組だけ。
     *
     * - 取得元に画像が無ければ、手元のファイルを消して行の版・パスを null にする
     * - 版が行と同じでファイルもあれば、何もしない。版が行と同じでパスが null（その版は画像なしと分かっている）でも何もしない
     * - それ以外は [SourceGateway.fetchProgramImage] で取り、新しい名前のファイルに書いてから行を書き換え、前のファイルを消す
     * - 取りに行って null（一覧の後に消えた・大きすぎる）なら画像なしとして扱い、手元のファイルを消して、
     *   行には版だけを書く（パスは null）。同じ版の間は同期のたびに取り直さない。版が変われば取り直す
     * - 取得・書き込みに失敗したら、その番組は前の画像（ファイルと行）のまま残して先へ進む。同期は止めない
     * - ただし取得元に届かない（[SourceException.Unreachable]）・認証が通らない（[SourceException.Unauthorized]）ときは、
     *   残りの番組も同じく失敗するので、この回の画像の取得を打ち切る（例外は投げない。残りの番組も前の画像のまま）
     */
    suspend fun update(programs: List<SourceProgram>) = imageLock.withLock {
        for (sp in programs) {
            currentCoroutineContext().ensureActive()
            val row = db.programDao().findBySourceItemId(sp.sourceId.value) ?: continue
            val image = sp.image
            if (image == null) {
                clearImage(row)
                continue
            }
            val current = row.imagePath
            if (image.version == row.imageVersion && (current == null || withContext(Dispatchers.IO) { images.exists(current) })) continue
            val bytes = try {
                source.fetchProgramImage(sp.sourceId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SourceException.Unreachable) {
                Log.w(TAG, "program image fetch failed; skipping the remaining images: ${sp.sourceId.value}", e)
                break
            } catch (e: SourceException.Unauthorized) {
                Log.w(TAG, "program image fetch failed; skipping the remaining images: ${sp.sourceId.value}", e)
                break
            } catch (e: Exception) {
                Log.w(TAG, "program image fetch failed: ${sp.sourceId.value}", e)
                continue
            }
            if (bytes == null) {
                // 一覧の後に消えた・大きすぎる。画像なしとして版だけを書き、同じ版では取り直さない
                clearImage(row, version = image.version)
                continue
            }
            val file = try {
                withContext(Dispatchers.IO) { images.write(row.id, image.version, bytes) }
            } catch (e: IOException) {
                Log.w(TAG, "program image write failed: ${sp.sourceId.value}", e)
                continue
            }
            db.programDao().setImage(row.id, image.version, file.absolutePath)
            if (current != null && current != file.absolutePath) withContext(Dispatchers.IO) { images.delete(current) }
        }
    }

    /** imageLock の中で呼ぶ。行の画像を外し（版は [version]、パスは null）、ファイルを消す。 */
    private suspend fun clearImage(row: ProgramEntity, version: String? = null) {
        if (row.imagePath == null && row.imageVersion == version) return
        db.programDao().setImage(row.id, version, null)
        row.imagePath?.let { path -> withContext(Dispatchers.IO) { images.delete(path) } }
    }

    /** どの番組の行からも指されていない画像のファイル（孤児。「この番組を手元から削除」で消せずに残った・前の版を消せずに残った）を消す。 */
    suspend fun prune() = imageLock.withLock {
        val keep = db.programDao().listImagePaths().toSet()
        withContext(Dispatchers.IO) { images.deleteAllExcept(keep) }
    }

    private companion object {
        /** 取り込み（[RoomLibraryRefreshRepository]）のログと同じタグで出す。 */
        const val TAG = "LibraryRefresh"
    }
}

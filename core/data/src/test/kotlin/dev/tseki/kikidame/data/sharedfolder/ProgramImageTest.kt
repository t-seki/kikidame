package dev.tseki.kikidame.data.sharedfolder

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.data.repository.RefreshTestBase
import dev.tseki.kikidame.data.repository.RoomLocalDataReset
import dev.tseki.kikidame.data.source.SourceGateway
import dev.tseki.kikidame.domain.Program
import dev.tseki.kikidame.domain.SmbConnection
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceImage
import dev.tseki.kikidame.domain.SourceItemId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * 番組の画像（ADR 0009）: 共有フォルダは番組のフォルダの `folder.jpg` だけを読み、同期が手元のファイルにそろえる。
 * 取得元はメモリ上の木（[MemoryFolderTree]）の [SharedFolderSource] で、画像の中身を取った回数と失敗を [CountingSource] で見る。
 */
@RunWith(AndroidJUnit4::class)
class ProgramImageTest : RefreshTestBase() {
    private val folder = MemoryFolderTree()
    private val shared by lazy { SharedFolderSource(folder.tree, SharedFolderSourceTest.FakeTagReader(), RoomScannedFiles(db.episodeDao())) }
    private val source by lazy { CountingSource(shared) }
    private val repo by lazy { refreshRepository(source) }

    /** 画像の中身を取った番組を数える。[imageFailure] を置くと画像の中身の取得だけがそれを投げる。 */
    class CountingSource(private val inner: SourceGateway) : SourceGateway by inner {
        val imageFetches = ArrayList<String>()
        var imageFailure: Exception? = null
        /** 番組を限って失敗させる。 */
        val imageFailures = HashMap<String, Exception>()

        override suspend fun fetchProgramImage(programId: SourceItemId): ByteArray? {
            imageFetches += programId.value
            (imageFailures[programId.value] ?: imageFailure)?.let { throw it }
            return inner.fetchProgramImage(programId)
        }
    }

    private suspend fun program(name: String): Program = library.observePrograms().first().single { it.program.name == name }.program

    private suspend fun signIn() = store.saveSmb(SmbConnection("nas.local", "recordings", "", "alice", "pw"))

    private val jpeg = byteArrayOf(1, 2, 3)
    private val newer = byteArrayOf(4, 5, 6, 7)

    @Test
    fun onlyFolderJpgInTheProgramFolderIsTheProgramImage() = runTest {
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg, Instant.parse("2026-09-18T01:02:03.456Z"))
        folder.put("TBSラジオ/B/2026-09-18.m4a")
        folder.put("TBSラジオ/B/Folder.JPG", jpeg)
        folder.put("TBSラジオ/C/folder.png", jpeg)
        folder.put("TBSラジオ/folder.jpg", jpeg)
        folder.put("TBSラジオ/D/extra/folder.jpg", jpeg)
        folder.put("folder.jpg", jpeg)

        val snapshot = shared.fetchAll()

        assertEquals(
            mapOf(
                "TBSラジオ/A" to SourceImage("3:${Instant.parse("2026-09-18T01:02:03.456Z").toEpochMilliseconds()}"),
                "TBSラジオ/B" to null,
                "TBSラジオ/C" to null,
                "TBSラジオ/D" to null,
            ),
            snapshot.programs.associate { it.sourceId.value to it.image },
        )
        // 画像は各回にならない
        assertEquals(listOf("TBSラジオ/A/2026-09-18.m4a", "TBSラジオ/B/2026-09-18.m4a"), snapshot.episodes.map { it.sourceId.value })
        assertEquals(snapshot.programs[0].image, shared.fetchProgramSnapshot(SourceItemId("TBSラジオ/A"), emptySet())!!.programs.single().image)
        assertNull(shared.fetchProgramSnapshot(SourceItemId("TBSラジオ/B"), emptySet())!!.programs.single().image)
        assertContentEquals(jpeg, shared.fetchProgramImage(SourceItemId("TBSラジオ/A")))
        assertNull(shared.fetchProgramImage(SourceItemId("TBSラジオ/B")))
        assertNull(shared.fetchProgramImage(SourceItemId("TBSラジオ")), "not a program id")
    }

    /** Given 画像の版が前の同期と同じでファイルもある、When 同期する、Then 画像を取り直さない。 */
    @Test
    fun syncKeepsTheImageAndFetchesItOnlyWhenItChanges() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)

        repo.refresh()
        val first = assertNotNull(program("A").image)
        assertContentEquals(jpeg, File(first.path).readBytes())
        assertTrue(first.path.startsWith(images.root.absolutePath))
        assertEquals(listOf("TBSラジオ/A"), source.imageFetches)

        // 版が同じなら取り直さない
        repo.refresh()
        assertEquals(first, program("A").image)
        assertEquals(1, source.imageFetches.size)

        // 変わったら（ラジオ録音ツールが保存のたびに画像を上書きする場合を想定する）別の名前のファイルに取り直し、前のファイルを消す
        folder.put("TBSラジオ/A/folder.jpg", newer, MemoryFolderTree.EPOCH + 1.hours)
        repo.refresh()
        val second = assertNotNull(program("A").image)
        assertNotEquals(first.path, second.path)
        assertContentEquals(newer, File(second.path).readBytes())
        assertFalse(File(first.path).exists())
        assertEquals(2, source.imageFetches.size)

        // 無くなったら画像なし。ファイルも消す
        folder.remove("TBSラジオ/A/folder.jpg")
        repo.refresh()
        assertNull(program("A").image)
        assertFalse(File(second.path).exists())
        assertTrue(images.root.listFiles().isNullOrEmpty())
    }

    /**
     * 上限（10 MiB）を超える `folder.jpg` は画像なしとして扱う。手元のファイルは消し、版は書いて同じファイルを取り直さない。
     * ファイルが変われば取り直す。
     */
    @Test
    fun tooLargeImageIsTreatedAsNoImageAndNotFetchedAgainUntilItChanges() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        repo.refresh()
        val small = assertNotNull(program("A").image)

        val largeAt = MemoryFolderTree.EPOCH + 1.hours
        val large = ByteArray((SharedFolderSource.MAX_PROGRAM_IMAGE_BYTES + 1).toInt())
        folder.put("TBSラジオ/A/folder.jpg", large, largeAt)
        assertNull(shared.fetchProgramImage(SourceItemId("TBSラジオ/A")))
        source.imageFetches.clear()
        repo.refresh()

        assertNull(program("A").image)
        assertFalse(File(small.path).exists())
        val row = assertNotNull(db.programDao().findById(program("A").id.value))
        assertEquals("${large.size}:${largeAt.toEpochMilliseconds()}", row.imageVersion)
        assertNull(row.imagePath)
        assertEquals(listOf("TBSラジオ/A"), source.imageFetches)

        // 同じ版の間は取り直さない
        repo.refresh()
        assertEquals(1, source.imageFetches.size)

        // ファイルが変われば取り直す
        folder.put("TBSラジオ/A/folder.jpg", newer, MemoryFolderTree.EPOCH + 2.hours)
        repo.refresh()
        assertEquals(2, source.imageFetches.size)
        assertContentEquals(newer, File(assertNotNull(program("A").image).path).readBytes())
    }

    /** 新しい回の無い番組（全走査の途中で取り込まれない）でも、最後の取り込みで画像を取る。 */
    @Test
    fun programWithoutNewEpisodesGetsItsImageAtTheEndOfTheScan() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        repo.refresh()
        assertNull(program("A").image)

        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        repo.refresh()

        assertContentEquals(jpeg, File(assertNotNull(program("A").image).path).readBytes())
    }

    @Test
    fun failureKeepsThePreviousImageAndDoesNotStopTheSync() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        repo.refresh()
        val before = assertNotNull(program("A").image)

        folder.put("TBSラジオ/A/folder.jpg", newer, MemoryFolderTree.EPOCH + 1.hours)
        folder.put("TBSラジオ/A/2026-09-25.m4a")
        source.imageFailure = SourceException.Unreachable(IOException("unreachable"))
        val result = repo.refresh()

        assertEquals(1, result.newEpisodes)
        assertEquals(before, program("A").image)
        assertContentEquals(jpeg, File(before.path).readBytes())

        // 次の同期で取り直す（版を書いていないので）
        source.imageFailure = null
        repo.refresh()
        assertContentEquals(newer, File(assertNotNull(program("A").image).path).readBytes())
    }

    @Test
    fun syncProgramUpdatesTheImage() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        repo.refresh()
        folder.put("TBSラジオ/A/folder.jpg", jpeg)

        repo.syncProgram(program("A").id)

        assertContentEquals(jpeg, File(assertNotNull(program("A").image).path).readBytes())
    }

    /** Given ある番組の画像の取得が失敗する（届かない・認証のほかの失敗）、When 同期する、Then その番組は前の画像のまま、ほかの番組の画像はそろい、同期は成功する。 */
    @Test
    fun otherFetchFailureOnOneProgramLeavesTheOthersUpToDate() = runTest {
        signIn()
        for (p in listOf("A", "B", "C")) {
            folder.put("TBSラジオ/$p/2026-09-18.m4a")
            folder.put("TBSラジオ/$p/folder.jpg", jpeg)
        }
        repo.refresh()
        val before = assertNotNull(program("B").image)

        for (p in listOf("A", "B", "C")) folder.put("TBSラジオ/$p/folder.jpg", newer, MemoryFolderTree.EPOCH + 1.hours)
        source.imageFailures["TBSラジオ/B"] = SourceException.Failed("broken", null)
        repo.refresh()

        assertEquals(before, program("B").image)
        assertContentEquals(jpeg, File(before.path).readBytes())
        for (p in listOf("A", "C")) assertContentEquals(newer, File(assertNotNull(program(p).image).path).readBytes())
    }

    /** Given 画像の取得で取得元に届かない、When 同期する、Then 残りの番組の画像は取りに行かず前の画像のまま、同期は成功する（認証が通らないときも同じ）。 */
    @Test
    fun unreachableOrUnauthorizedStopsTheRemainingImageFetches() = runTest {
        signIn()
        for (p in listOf("A", "B", "C")) {
            folder.put("TBSラジオ/$p/2026-09-18.m4a")
            folder.put("TBSラジオ/$p/folder.jpg", jpeg)
        }
        repo.refresh()
        val before = listOf("A", "B", "C").map { assertNotNull(program(it).image) }
        for (p in listOf("A", "B", "C")) folder.put("TBSラジオ/$p/folder.jpg", newer, MemoryFolderTree.EPOCH + 1.hours)

        for (failure in listOf(SourceException.Unreachable(IOException("unreachable")), SourceException.Unauthorized())) {
            source.imageFetches.clear()
            source.imageFailure = failure
            repo.refresh()
            assertEquals(listOf("TBSラジオ/A"), source.imageFetches, "stops after ${failure::class.simpleName}")
            assertEquals(before, listOf("A", "B", "C").map { program(it).image })
            for (image in before) assertContentEquals(jpeg, File(image.path).readBytes())
        }
    }

    /** 「この番組を削除」は、その番組の画像のファイルもすぐ消す（ADR 0009 の決定 2）。 */
    @Test
    fun removeProgramDeletesItsImage() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        folder.put("TBSラジオ/B/2026-09-18.m4a")
        folder.put("TBSラジオ/B/folder.jpg", newer)
        repo.refresh()
        val a = assertNotNull(program("A").image)
        val b = assertNotNull(program("B").image)
        folder.remove("TBSラジオ/B/2026-09-18.m4a")
        folder.remove("TBSラジオ/B/folder.jpg")
        downloads.removeProgram(program("B").id)

        assertFalse(File(b.path).exists())
        assertTrue(File(a.path).exists())
    }

    /**
     * Given どの番組からも指されていない画像のファイルがある、When 全体の同期が終わる、Then そのファイルが消える
     * （消している最中に止まった残りなど）。
     */
    @Test
    fun orphanImagesArePrunedByTheScan() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        repo.refresh()
        val a = assertNotNull(program("A").image)
        val orphan = File(images.root, "999-0123456789abcdef.img").apply { writeBytes(jpeg) }

        repo.refresh()

        assertTrue(File(a.path).exists())
        assertFalse(orphan.exists())
    }

    /** 取得元を変えてやり直す（ADR 0007 の決定 2）と、画像のファイルも消える。 */
    @Test
    fun resetAllDeletesImages() = runTest {
        signIn()
        folder.put("TBSラジオ/A/2026-09-18.m4a")
        folder.put("TBSラジオ/A/folder.jpg", jpeg)
        repo.refresh()
        val image = assertNotNull(program("A").image)

        RoomLocalDataReset(db, store, directory, images).resetAll()

        assertFalse(File(image.path).exists())
        assertTrue(images.root.listFiles().isNullOrEmpty())
    }
}

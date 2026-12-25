package dev.tseki.kikidame.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.data.db.ProgramEntity
import dev.tseki.kikidame.data.files.ProgramImageFiles
import dev.tseki.kikidame.data.source.DownloadStream
import dev.tseki.kikidame.data.source.ScanListener
import dev.tseki.kikidame.data.source.SourceGateway
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceImage
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SourceProgram
import dev.tseki.kikidame.domain.SourceSnapshot
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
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

/**
 * [ProgramImageSync] を直接呼ぶ。いつ呼ぶか（全体の同期・1 番組の同期との配線）は
 * [dev.tseki.kikidame.data.sharedfolder.ProgramImageTest] で見る。
 */
@RunWith(AndroidJUnit4::class)
class ProgramImageSyncTest : RoomTestBase() {
    @get:Rule
    val tmp = TemporaryFolder()

    private val source = ImageSource()
    private val images by lazy { ProgramImageFiles(File(tmp.root, "program_images")) }
    private val sync by lazy { ProgramImageSync(db, source, images) }

    /** 画像の中身の取得だけを持つ取得元。[contents] に無い番組は null、[failures] にある番組はそれを投げる。 */
    private class ImageSource : SourceGateway {
        val contents = HashMap<String, ByteArray>()
        val failures = HashMap<String, Exception>()
        val fetched = ArrayList<String>()

        override suspend fun fetchProgramImage(programId: SourceItemId): ByteArray? {
            fetched += programId.value
            failures[programId.value]?.let { throw it }
            return contents[programId.value]
        }

        override suspend fun fetchAll(listener: ScanListener): SourceSnapshot = error("unused")
        override suspend fun fetchProgramSnapshot(programId: SourceItemId, knownEpisodeIds: Set<SourceItemId>): SourceSnapshot? = error("unused")
        override suspend fun openDownload(episodeId: SourceItemId, rangeStart: Long): DownloadStream = error("unused")
        override suspend fun fetchFileSize(episodeId: SourceItemId): Long? = error("unused")
    }

    private val old = byteArrayOf(1, 2, 3)
    private val new = byteArrayOf(4, 5, 6, 7)

    private fun program(id: String, version: String?) = SourceProgram(SourceItemId(id), id, "TBSラジオ", version?.let(::SourceImage))

    private suspend fun insertRows(vararg ids: String) {
        for (id in ids) db.programDao().insert(ProgramEntity(sourceItemId = id, name = id, publisherName = "TBSラジオ"))
    }

    private suspend fun row(id: String) = assertNotNull(db.programDao().findBySourceItemId(id))

    private suspend fun imageBytes(id: String) = File(assertNotNull(row(id).imagePath)).readBytes()

    /** [ids] の行に、版 v1 の画像 [old] を持たせる。 */
    private suspend fun seedImages(vararg ids: String) {
        insertRows(*ids)
        for (id in ids) source.contents[id] = old
        sync.update(ids.map { program(it, "v1") })
        source.fetched.clear()
    }

    @Test
    fun theSameVersionWithItsFileIsNotFetchedAgain() = runTest {
        seedImages("A")
        val before = row("A")

        sync.update(listOf(program("A", "v1")))

        assertEquals(emptyList(), source.fetched)
        assertEquals(before, row("A"))
    }

    @Test
    fun aMissingFileOrANewVersionIsFetchedAndThePreviousFileIsDeleted() = runTest {
        seedImages("A")
        val first = assertNotNull(row("A").imagePath)
        File(first).delete()

        sync.update(listOf(program("A", "v1")))
        assertEquals(listOf("A"), source.fetched)
        assertContentEquals(old, imageBytes("A"))

        source.contents["A"] = new
        sync.update(listOf(program("A", "v2")))
        assertNotEquals(first, row("A").imagePath)
        assertContentEquals(new, imageBytes("A"))
        assertFalse(File(first).exists())
    }

    @Test
    fun noImageInTheSourceRemovesTheLocalImage() = runTest {
        seedImages("A")
        val path = assertNotNull(row("A").imagePath)

        sync.update(listOf(program("A", null)))

        assertNull(row("A").imagePath)
        assertNull(row("A").imageVersion)
        assertFalse(File(path).exists())
        assertEquals(emptyList(), source.fetched)
    }

    @Test
    fun aVersionWhoseContentIsNullIsRecordedAndNotFetchedAgain() = runTest {
        seedImages("A")
        val path = assertNotNull(row("A").imagePath)
        source.contents.remove("A")

        sync.update(listOf(program("A", "v2")))
        sync.update(listOf(program("A", "v2")))

        assertEquals("v2", row("A").imageVersion)
        assertNull(row("A").imagePath)
        assertFalse(File(path).exists())
        assertEquals(listOf("A"), source.fetched)
    }

    @Test
    fun aFailureKeepsThatProgramsPreviousImageAndContinuesWithTheOthers() = runTest {
        seedImages("A", "B", "C")
        for (id in listOf("A", "B", "C")) source.contents[id] = new
        source.failures["B"] = SourceException.Failed("HTTP 500")

        sync.update(listOf(program("A", "v2"), program("B", "v2"), program("C", "v2")))

        assertEquals(listOf("A", "B", "C"), source.fetched)
        assertContentEquals(new, imageBytes("A"))
        assertEquals("v1", row("B").imageVersion)
        assertContentEquals(old, imageBytes("B"))
        assertContentEquals(new, imageBytes("C"))
    }

    @Test
    fun unreachableOrUnauthorizedStopsTheRemainingFetchesWithoutThrowing() = runTest {
        seedImages("A", "B", "C")
        for (id in listOf("A", "B", "C")) source.contents[id] = new

        for (failure in listOf(SourceException.Unreachable(IOException("unreachable")), SourceException.Unauthorized())) {
            source.fetched.clear()
            source.failures["A"] = failure

            sync.update(listOf(program("A", "v2"), program("B", "v2"), program("C", "v2")))

            assertEquals(listOf("A"), source.fetched, "stops after ${failure::class.simpleName}")
            for (id in listOf("A", "B", "C")) {
                assertEquals("v1", row(id).imageVersion)
                assertContentEquals(old, imageBytes(id))
            }
        }
    }

    @Test
    fun aProgramWithoutALocalRowIsSkipped() = runTest {
        sync.update(listOf(program("A", "v1")))

        assertEquals(emptyList(), source.fetched)
    }

    @Test
    fun pruneDeletesOnlyTheFilesNoProgramPointsTo() = runTest {
        seedImages("A")
        val orphan = File(images.root, "999-0123456789abcdef.img").apply { writeBytes(new) }

        sync.prune()

        assertTrue(File(assertNotNull(row("A").imagePath)).exists())
        assertFalse(orphan.exists())
    }
}

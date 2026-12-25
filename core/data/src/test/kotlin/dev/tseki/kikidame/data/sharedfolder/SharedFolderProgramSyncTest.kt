package dev.tseki.kikidame.data.sharedfolder

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.data.repository.RefreshTestBase
import dev.tseki.kikidame.domain.EpisodeWithState
import dev.tseki.kikidame.domain.Program
import dev.tseki.kikidame.domain.RetentionRule
import dev.tseki.kikidame.domain.SmbConnection
import dev.tseki.kikidame.domain.SourceException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * 共有フォルダの 1 番組の同期（`syncProgram`）。番組のフォルダの一覧の前後で中身が変わる・読めないときに、
 * 手元の回を誤って削除しないこと。
 */
@RunWith(AndroidJUnit4::class)
class SharedFolderProgramSyncTest : RefreshTestBase() {
    private val folder = MemoryFolderTree()

    /** 一覧したパス。 */
    private val listed = ArrayList<String>()

    /** 一覧の結果を返す直前に呼ぶ（結果はもう取ってある）。 */
    private var afterList: (String) -> Unit = {}
    private var listFailure = false
    private var readFailure = false

    private val tree = object : FolderTree by folder.tree {
        override fun list(path: String): List<FolderEntry>? {
            listed += path
            if (listFailure) throw IOException("list failed")
            return folder.tree.list(path).also { afterList(path) }
        }

        override fun read(path: String, position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (readFailure) throw IOException("read failed")
            return folder.tree.read(path, position, buffer, offset, size)
        }
    }

    private val source by lazy { SharedFolderSource(tree, SharedFolderSourceTest.FakeTagReader(), RoomScannedFiles(db.episodeDao())) }
    private val repo by lazy { refreshRepository(source) }

    private suspend fun program(): Program = library.observePrograms().first().single().program

    private suspend fun episodes(): List<EpisodeWithState> = library.observeEpisodes(program().id).first()

    /** 回 a と b を持つ番組を取り込み、両方を落とし終えて再生位置を残す。同期は ON で、規則では何も落ちない。 */
    private suspend fun importTwoDownloadedEpisodes(): List<File> {
        store.saveSmb(SmbConnection("nas.local", "recordings", "", "alice", "pw"))
        folder.put("P/番組/a.m4a")
        folder.put("P/番組/b.m4a")
        repo.refresh()
        library.updateSync(program().id, syncEnabled = true, RetentionRule())
        val files = episodes().map {
            val id = it.episode.id
            playback.update(id) { state -> state.copy(position = 10.minutes) }
            markDoneAt(id.value, File(directory.root, "${id.value}.m4a"), pinned = false)
        }
        listed.clear()
        return files
    }

    private suspend fun assertNothingDeleted(files: List<File>) {
        assertEquals(2, episodes().size)
        assertTrue(files.all { it.exists() })
        assertEquals(listOf(10.minutes, 10.minutes), episodes().map { it.playback?.position })
        assertTrue(episodes().all { it.localFile?.path != null })
    }

    @Test
    fun givenTheFolderVanishesRightAfterTheFirstListingWhenSyncingTheProgramThenNothingIsDeleted() = runTest {
        val files = importTwoDownloadedEpisodes()
        afterList = { path ->
            if (path == "P/番組") {
                folder.remove("P/番組/a.m4a")
                folder.remove("P/番組/b.m4a")
            }
        }

        val result = assertNotNull(repo.syncProgram(program().id))

        assertEquals(0, result.removed)
        assertEquals(0, result.deleted)
        assertNothingDeleted(files)
    }

    @Test
    fun givenNoProgramFolderWhenSyncingTheProgramThenItIsGoneAndNothingIsDeleted() = runTest {
        val files = importTwoDownloadedEpisodes()
        folder.remove("P/番組/a.m4a")
        folder.remove("P/番組/b.m4a")

        repo.syncProgram(program().id)

        assertEquals(now, program().goneSince)
        assertNothingDeleted(files)
    }

    @Test
    fun givenAProgramFolderWithoutAudioWhenSyncingTheProgramThenItIsNotGoneAndItsEpisodesAreRemoved() = runTest {
        val files = importTwoDownloadedEpisodes()
        folder.remove("P/番組/a.m4a")
        folder.remove("P/番組/b.m4a")
        folder.emptyDir("P/番組")

        val result = assertNotNull(repo.syncProgram(program().id))

        assertNull(program().goneSince)
        assertEquals(2, result.removed)
        assertEquals(emptyList(), episodes())
        assertTrue(files.none { it.exists() })
    }

    @Test
    fun givenAFailingListingWhenSyncingTheProgramThenItFailsAndNothingChanges() = runTest {
        val files = importTwoDownloadedEpisodes()
        listFailure = true

        assertFailsWith<SourceException.Unreachable> { repo.syncProgram(program().id) }

        assertNull(program().goneSince)
        assertNothingDeleted(files)
    }

    @Test
    fun givenAFailingTagReadWhenSyncingTheProgramThenItFailsAndNothingChanges() = runTest {
        val files = importTwoDownloadedEpisodes()
        // b は取得元から消え、c はタグを読む必要がある（変わっていない回はタグを読まない）
        folder.remove("P/番組/b.m4a")
        folder.put("P/番組/c.m4a")
        readFailure = true

        assertFailsWith<SourceException.Unreachable> { repo.syncProgram(program().id) }

        assertNull(program().goneSince)
        assertNothingDeleted(files)
    }

    @Test
    fun syncingAProgramListsItsFolderOnce() = runTest {
        importTwoDownloadedEpisodes()

        repo.syncProgram(program().id)

        assertEquals(listOf("P/番組"), listed)
    }
}

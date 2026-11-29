package dev.tseki.kikidame.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.SourceEpisode
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SourceProgram
import dev.tseki.kikidame.domain.SourceSnapshot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** ダウンロードの通知に数える回（溜めた分）。 */
@RunWith(AndroidJUnit4::class)
class RoomDownloadNoticeTest : JellyfinRefreshTestBase() {
    private val snapshot = SourceSnapshot(
        programs = listOf(SourceProgram(SourceItemId("album-1"), "ふらっと", "TBSラジオ")),
        episodes = listOf(
            episode("a1", "09-14", "2026-09-13T15:00:00Z"),
            episode("a2", "09-16 b", "2026-09-15T15:00:00Z"),
            episode("a3", "09-16 a", "2026-09-15T15:00:00Z"),
        ),
    )

    private fun episode(id: String, title: String, publishedAt: String) =
        SourceEpisode(SourceItemId(id), SourceItemId("album-1"), title, Instant.parse(publishedAt), null, 30.minutes, null, "m4a")

    @Before
    fun seedServerRows() = runTest {
        repo.apply(snapshot)
        directory.root!!.deleteRecursively()
    }

    private suspend fun id(title: String): EpisodeId {
        val program = library.observePrograms().first().single().program.id
        return library.observeEpisodes(program).first().first { it.episode.title == title }.episode.id
    }

    /** 同期の予約をして落とし終える。 */
    private suspend fun finish(title: String, countForNotice: Boolean = true): EpisodeId {
        val id = id(title)
        downloads.enqueueForSync(listOf(id))
        val path = db.localFileDao().findByEpisode(id.value)!!.path!!
        File(path).apply { parentFile!!.mkdirs(); writeText("x") }
        downloads.markDone(id, path, 1) { countForNotice }
        return id
    }

    private suspend fun noticed() = downloads.listNoticed().map { it.title }

    @Test
    fun syncDownloadsAreNoticedNewestFirst() = runTest {
        finish("09-14")
        finish("09-16 b")
        finish("09-16 a")

        val list = downloads.listNoticed()
        assertEquals(listOf("09-16 a", "09-16 b", "09-14"), list.map { it.title })
        assertEquals(listOf("ふらっと"), list.map { it.programName }.distinct())
        assertTrue(list.none { it.posted })
    }

    @Test
    fun manualDownloadsAreNotNoticed() = runTest {
        val manual = id("09-14")
        downloads.enqueue(manual)
        downloads.markDone(manual, db.localFileDao().findByEpisode(manual.value)!!.path!!, 1) { true }
        // 同期の予約を、落とし終える前に手動に格上げした回も固定
        val upgraded = id("09-16 a")
        downloads.enqueueForSync(listOf(upgraded))
        downloads.enqueue(upgraded)
        downloads.markDone(upgraded, db.localFileDao().findByEpisode(upgraded.value)!!.path!!, 1) { true }

        assertEquals(emptyList(), noticed())
    }

    @Test
    fun downloadsThatShouldNotCountAreNotNoticed() = runTest {
        finish("09-14", countForNotice = false)
        assertEquals(emptyList(), noticed())
    }

    @Test
    fun aReplacementNeitherAddsNorDropsAnEpisode() = runTest {
        val old = finish("09-14", countForNotice = false)
        val new = finish("09-16 a")
        for (id in listOf(old, new)) {
            downloads.enqueueReplacements(listOf(id))
            downloads.markReplaceRunning(id)
            downloads.markReplaced(id, 2)
        }

        assertEquals(listOf("09-16 a"), noticed())
    }

    @Test
    fun episodesGoneFromTheDeviceAreNotCounted() = runTest {
        val deleted = finish("09-14")
        val removed = finish("09-16 b")
        finish("09-16 a")
        downloads.deleteLocal(deleted)
        downloads.removeEpisode(removed)

        assertEquals(listOf("09-16 a"), noticed())
    }

    @Test
    fun anEpisodePinnedAfterwardsIsNotCounted() = runTest {
        downloads.pin(finish("09-14"))
        assertEquals(emptyList(), noticed())
    }

    @Test
    fun postedEpisodesStayCountedUntilCleared() = runTest {
        val first = finish("09-14")
        downloads.markNoticePosted(listOf(first))
        finish("09-16 a")

        assertEquals(listOf("09-16 a" to false, "09-14" to true), downloads.listNoticed().map { it.title to it.posted })

        downloads.clearNotice()
        assertEquals(emptyList(), noticed())
    }
}

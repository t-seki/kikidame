package dev.tseki.kikidame.download

import android.content.Context
import kotlin.time.Clock
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import org.junit.After
import kotlinx.coroutines.CancellationException
import dev.tseki.kikidame.data.repository.RoomDownloadRepository
import dev.tseki.kikidame.data.files.EpisodesDirectory
import dev.tseki.kikidame.data.db.ProgramEntity
import dev.tseki.kikidame.data.db.KikidameDatabase
import dev.tseki.kikidame.data.db.EpisodeEntity
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.ListenableWorker
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.testing.TestListenableWorkerBuilder
import dev.tseki.kikidame.data.download.EpisodeDownloader
import dev.tseki.kikidame.data.source.DownloadStream
import dev.tseki.kikidame.data.source.ScanListener
import dev.tseki.kikidame.data.source.SourceGateway
import dev.tseki.kikidame.domain.DownloadQueue
import dev.tseki.kikidame.domain.DownloadState
import dev.tseki.kikidame.domain.Episode
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.EpisodeWithState
import dev.tseki.kikidame.domain.LocalFile
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.domain.SourceEpisode
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.SourceProgram
import dev.tseki.kikidame.domain.SourceSnapshot
import dev.tseki.kikidame.domain.SessionRepository
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.sync.ExpiredSessionCleanup
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.RecordingSyncFailureNotifier
import dev.tseki.kikidame.testing.RecordingDownloadNotifier
import dev.tseki.kikidame.testing.fakeDownloadNotice
import dev.tseki.kikidame.AppForeground
import dev.tseki.kikidame.R
import dev.tseki.kikidame.text.UiText
import kotlin.test.assertNull
import kotlinx.coroutines.test.runTest
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

@RunWith(AndroidJUnit4::class)
class DownloadWorkerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** PENDING の一覧をメモリで持つキュー。 */
    private class MemoryQueue(items: List<EpisodeWithState>) : DownloadQueue {
        val states = items.associate { it.episode.id to it }.toMutableMap()
        val state = items.associate { it.episode.id to DownloadState.PENDING }.toMutableMap()
        val done = ArrayList<EpisodeId>()

        override suspend fun nextPending(): EpisodeWithState? =
            state.entries.firstOrNull { it.value == DownloadState.PENDING }?.let { states.getValue(it.key) }

        override suspend fun requeueFailed(maxAttempts: Int) = Unit
        override suspend fun resetRunning() = Unit
        override suspend fun resetToPending(episodeId: EpisodeId) { state[episodeId] = DownloadState.PENDING }
        override suspend fun markRunning(episodeId: EpisodeId) { state[episodeId] = DownloadState.RUNNING }
        override suspend fun markDone(episodeId: EpisodeId, path: String, sizeBytes: Long, countForNotice: () -> Boolean) { state[episodeId] = DownloadState.DONE; done += episodeId }
        override suspend fun markFailed(episodeId: EpisodeId) { state[episodeId] = DownloadState.FAILED }
        override suspend fun isStillWanted(episodeId: EpisodeId): Boolean = state[episodeId] != DownloadState.DONE
        override suspend fun markReplaceRunning(episodeId: EpisodeId) = Unit
        override suspend fun markReplaced(episodeId: EpisodeId, sizeBytes: Long) = Unit
        override suspend fun abandonReplace(episodeId: EpisodeId) = Unit
        override suspend fun isReplaceStillWanted(episodeId: EpisodeId): Boolean = false
        override suspend fun resetRunningReplacements() = Unit
    }

    private class Source(val files: Map<SourceItemId, ByteArray>, val unauthorized: Boolean = false) : SourceGateway {
        override suspend fun fetchAll(listener: ScanListener): SourceSnapshot = error("unused")
        override suspend fun fetchProgramEpisodes(programId: SourceItemId): List<SourceEpisode> = error("unused")
        override suspend fun fetchProgram(programId: SourceItemId): SourceProgram? = error("unused")
        override suspend fun openDownload(episodeId: SourceItemId, rangeStart: Long): DownloadStream {
            if (unauthorized) throw SourceException.Unauthorized()
            val bytes = files[episodeId] ?: throw SourceException.Failed("HTTP 404")
            return DownloadStream(null, bytes.size.toLong(), bytes.inputStream())
        }
        override suspend fun fetchFileSize(episodeId: SourceItemId): Long? = error("unused")
    }

    private fun item(id: Long, server: String?) = EpisodeWithState(
        episode = Episode(EpisodeId(id), server?.let(::SourceItemId), ProgramId(1), "t$id", Instant.parse("2026-09-15T15:00:00Z"), null, 30.minutes, 0, "m4a"),
        localFile = LocalFile(EpisodeId(id), DownloadState.PENDING, File(tmp.root, "s/p/t$id.m4a").absolutePath, pinned = true),
        playback = null,
    )

    private fun build(
        queue: DownloadQueue,
        source: SourceGateway,
        sessions: SessionRepository,
        notifier: RecordingSyncFailureNotifier = RecordingSyncFailureNotifier(),
        downloadNotice: DownloadNotice = fakeDownloadNotice(),
        foreground: AppForeground = AppForeground(),
        nowPlaying: NowPlaying = NowPlaying(),
    ): DownloadWorker =
        TestListenableWorkerBuilder<DownloadWorker>(ApplicationProvider.getApplicationContext())
            .setWorkerFactory(object : WorkerFactory() {
                override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker =
                    DownloadWorker(
                        appContext, workerParameters, queue, EpisodeDownloader(source, queue), sessions,
                        ExpiredSessionCleanup(notifier, downloadNotice, sessions), nowPlaying, downloadNotice, foreground,
                    )
            })
            .build()

    @Test
    fun drainsTheQueueAndContinuesPastFailures() = runTest {
        val queue = MemoryQueue(listOf(item(1, "a1"), item(2, "missing"), item(3, "a3")))
        val source = Source(mapOf(SourceItemId("a1") to ByteArray(10) { 1 }, SourceItemId("a3") to ByteArray(20) { 3 }))

        val result = build(queue, source, FakeSessionRepository()).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertEquals(listOf(EpisodeId(1), EpisodeId(3)), queue.done)
        assertEquals(DownloadState.FAILED, queue.state[EpisodeId(2)])
        assertTrue(File(tmp.root, "s/p/t1.m4a").isFile && File(tmp.root, "s/p/t3.m4a").isFile)
    }

    @Test
    fun signedOutSessionDoesNothing() = runTest {
        val queue = MemoryQueue(listOf(item(1, "a1")))
        build(queue, Source(emptyMap()), FakeSessionRepository(SessionState.SignedOut(null, null))).doWork()
        assertEquals(DownloadState.PENDING, queue.state[EpisodeId(1)])
    }

    @Test
    fun unauthorizedSignsOutAndStops() = runTest {
        val queue = MemoryQueue(listOf(item(1, "a1"), item(2, "a2")))
        val sessions = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }
        val result = build(queue, Source(emptyMap(), unauthorized = true), sessions, notifier).doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        assertTrue(sessions.signedOut)
        assertNull(notifier.showing, "signing out clears the sync failure notification")
        assertEquals(DownloadState.PENDING, queue.state[EpisodeId(1)], "row goes back to PENDING for next time")
        assertEquals(DownloadState.PENDING, queue.state[EpisodeId(2)])
    }

    // ===== ダウンロードの通知 =====
    // 数える回の判定は data 層（markDone）にあるので、キューは本物の RoomDownloadRepository を in-memory の DB に載せる

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = Room.inMemoryDatabaseBuilder(context, KikidameDatabase::class.java).allowMainThreadQueries().build()
    private val room = RoomDownloadRepository(db, EpisodesDirectory(context), Clock.System)
    private val noticeNotifier = RecordingDownloadNotifier()
    private val appForeground = AppForeground()

    @After
    fun closeDatabase() = db.close()

    /** 取得元 ID が `e<n>`、タイトルが `回 <n>` の各回を入れる。 */
    private suspend fun insertEpisodes(vararg numbers: Int): List<EpisodeId> {
        val programId = db.programDao().insert(ProgramEntity(sourceItemId = "p", name = "番組", publisherName = "局"))
        return numbers.map { n ->
            EpisodeId(
                db.episodeDao().insert(
                    EpisodeEntity(
                        sourceItemId = "e$n", programId = programId, title = "回 $n",
                        publishedAt = Instant.fromEpochSeconds(1_790_000_000L + n * 86_400), addedAt = null,
                        runtimeTicks = 0, sizeBytes = 0, container = "m4a",
                    ),
                ),
            )
        }
    }

    private fun source(vararg numbers: Int) = Source(numbers.associate { SourceItemId("e$it") to ByteArray(10) { 1 } })

    private suspend fun drain(
        source: SourceGateway,
        nowPlaying: NowPlaying = NowPlaying(),
        sessions: FakeSessionRepository = FakeSessionRepository(),
        notifier: RecordingSyncFailureNotifier = RecordingSyncFailureNotifier(),
    ) = build(
        room, source, sessions, notifier,
        downloadNotice = DownloadNotice(room, noticeNotifier, appForeground),
        foreground = appForeground,
        nowPlaying = nowPlaying,
    ).doWork()

    private fun noticeTitle(count: Int) = UiText.Plural(R.plurals.download_notification_title, count)

    private fun noticeLine(n: Int) = UiText.Res(R.string.download_notification_line, "番組", "回 $n")

    @Test
    fun syncDownloadsNotifyWhenTheQueueDrains() = runTest {
        room.enqueueForSync(insertEpisodes(1, 2))

        drain(source(1, 2))

        assertEquals(
            listOf(DownloadNotificationContent(noticeTitle(2), listOf(noticeLine(2), noticeLine(1)))),
            noticeNotifier.shown,
            "one notification after the queue is empty, newest first",
        )
    }

    @Test
    fun aReplacementAloneDoesNotNotify() = runTest {
        val ids = insertEpisodes(1)
        room.enqueueForSync(ids)
        appForeground.isForeground = true
        drain(source(1))
        appForeground.isForeground = false
        assertEquals(1, room.enqueueReplacements(ids))

        drain(source(1))

        assertNull(db.localFileDao().findByEpisode(ids.single().value)!!.replaceState, "the replacement finished")
        assertEquals(emptyList(), noticeNotifier.shown)
    }

    @Test
    fun failedAndPinnedDownloadsDoNotNotify() = runTest {
        val (failing, pinned) = insertEpisodes(1, 2)
        room.enqueueForSync(listOf(failing))
        room.enqueue(pinned)

        drain(source(2))

        assertEquals(DownloadState.FAILED, db.localFileDao().findByEpisode(failing.value)!!.state)
        assertEquals(DownloadState.DONE, db.localFileDao().findByEpisode(pinned.value)!!.state)
        assertEquals(emptyList(), noticeNotifier.shown)
    }

    /** 前面にある間に落ち終えた回だけなら、後で裏に回って待ち行列が空になっても出さない。 */
    @Test
    fun downloadsOnlyInTheForegroundDoNotNotify() = runTest {
        val ids = insertEpisodes(1)
        room.enqueueForSync(ids)
        appForeground.isForeground = true
        drain(source(1))
        assertEquals(DownloadState.DONE, db.localFileDao().findByEpisode(ids.single().value)!!.state)
        appForeground.isForeground = false

        drain(source())

        assertEquals(emptyList(), noticeNotifier.shown)
    }

    /** 前面にあるかは、各回が落ち終えた時点で見る。前面にある間に落ちた回は、後で裏に回っても数えない。 */
    @Test
    fun downloadsFinishedInTheForegroundAreNotCounted() = runTest {
        room.enqueueForSync(insertEpisodes(1, 2))
        val files = source(1, 2)
        // 2 本目（順に 1、2）を開く時点で裏に回る
        val leaving = object : SourceGateway by files {
            override suspend fun openDownload(episodeId: SourceItemId, rangeStart: Long): DownloadStream {
                appForeground.isForeground = episodeId == SourceItemId("e1")
                return files.openDownload(episodeId, rangeStart)
            }
        }
        // 予約の順は insertEpisodes の順
        drain(leaving)

        assertEquals(listOf(DownloadNotificationContent(noticeTitle(1), listOf(noticeLine(2)))), noticeNotifier.shown)
    }

    /** Worker が止められて後で再開しても、止まる前に落ちた分を漏らさない。 */
    @Test
    fun aStoppedWorkerKeepsWhatItHadDownloaded() = runTest {
        room.enqueueForSync(insertEpisodes(1, 2))
        val files = source(1, 2)
        val stopping = object : SourceGateway by files {
            override suspend fun openDownload(episodeId: SourceItemId, rangeStart: Long): DownloadStream {
                if (episodeId == SourceItemId("e2")) throw CancellationException("constraints")
                return files.openDownload(episodeId, rangeStart)
            }
        }
        assertFailsWith<CancellationException> { drain(stopping) }
        assertEquals(emptyList(), noticeNotifier.shown, "the queue is not empty yet")

        drain(files)

        assertEquals(noticeTitle(2), noticeNotifier.shown.single().title)
    }

    /**
     * Given 同期の失敗の通知とダウンロードの通知が出ている、When ダウンロードで認証が切れる、
     * Then 両方の通知と溜めた分が消え、ログアウトする。
     */
    @Test
    fun unauthorizedClearsBothNotificationsAndSignsOut() = runTest {
        val (first, second) = insertEpisodes(1, 2)
        room.enqueueForSync(listOf(first))
        drain(source(1))
        assertNotNull(noticeNotifier.showing)
        assertEquals(1, room.listNoticed().size)
        room.enqueueForSync(listOf(second))
        val sessions = FakeSessionRepository()
        val notifier = RecordingSyncFailureNotifier().apply { show(UiText.Res(R.string.sync_error_unreachable)) }

        drain(Source(emptyMap(), unauthorized = true), sessions = sessions, notifier = notifier)

        assertNull(notifier.showing)
        assertNull(noticeNotifier.showing)
        assertEquals(emptyList(), room.listNoticed())
        assertTrue(sessions.signedOut)
    }
}

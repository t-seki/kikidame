package dev.tseki.kikidame.ui.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.testing.WorkManagerTestInitHelper
import dev.tseki.kikidame.R
import dev.tseki.kikidame.data.db.KikidameDatabase
import dev.tseki.kikidame.data.device.DeviceDocuments
import dev.tseki.kikidame.data.jellyfin.JellyfinGateway
import dev.tseki.kikidame.data.repository.PlaybackShareStatusStore
import dev.tseki.kikidame.data.repository.PlaybackSharing
import dev.tseki.kikidame.data.session.CredentialCipher
import dev.tseki.kikidame.data.session.SessionStore
import dev.tseki.kikidame.domain.DeletedLocalEpisodes
import dev.tseki.kikidame.domain.DownloadRepository
import dev.tseki.kikidame.domain.EpisodeId
import dev.tseki.kikidame.domain.LocalDataReset
import dev.tseki.kikidame.domain.LocalEpisode
import dev.tseki.kikidame.domain.LocalStorageRepository
import dev.tseki.kikidame.domain.ProgramId
import dev.tseki.kikidame.domain.ProgramStorage
import dev.tseki.kikidame.domain.RemovedUnmatchedPrograms
import dev.tseki.kikidame.domain.UnmatchedPreview
import dev.tseki.kikidame.domain.UnmatchedPrograms
import dev.tseki.kikidame.download.DownloadScheduler
import dev.tseki.kikidame.playback.NowPlaying
import dev.tseki.kikidame.playback.NowPlayingState
import dev.tseki.kikidame.playback.PlayerConnection
import dev.tseki.kikidame.sync.LibraryRefresher
import dev.tseki.kikidame.sync.SyncScheduler
import dev.tseki.kikidame.testing.FakeAppSettingsRepository
import dev.tseki.kikidame.testing.FakeDownloadRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.IdleRefreshRepository
import dev.tseki.kikidame.testing.InMemoryLibraryRepository
import dev.tseki.kikidame.testing.idleLibraryRefresher
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.withErrorDetail
import dev.tseki.kikidame.ui.source.SourceChanger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * 手元の回をまとめて削除する 2 つの操作（取得元に見つからない番組の削除、内訳で選んだ回の削除）の守り。
 * 番組 n の回は [EpisodeId] n の 1 つだけにしている。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class BulkDeletionTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val dispatcher = UnconfinedTestDispatcher()
    private val nowPlaying = NowPlaying()
    private val refreshRepository = IdleRefreshRepository().apply { refreshGate = CompletableDeferred() }
    private val unmatched = UnmatchedFake()
    private val storage = StorageFake()
    private val db = Room.inMemoryDatabaseBuilder(context, KikidameDatabase::class.java).allowMainThreadQueries().build()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        db.close()
    }

    @Test
    fun `Given 確認のダイアログを出した後に同期が始まった（手動）、When 確定する、Then 番組は消えず「同期中」の文言が出る`() =
        unmatchedRefusedWhileSyncing(silent = false)

    @Test
    fun `Given 確認のダイアログを出した後に同期が始まった（裏）、When 確定する、Then 番組は消えず「同期中」の文言が出る`() =
        unmatchedRefusedWhileSyncing(silent = true)

    private fun unmatchedRefusedWhileSyncing(silent: Boolean) = runTest(dispatcher) {
        unmatched.programs = listOf(1, 2)
        val refresher = refresher()
        val vm = settingsViewModel(refresher)
        vm.requestRemoveUnmatched()
        assertNotNull(vm.removePreview.value)

        backgroundScope.launch { refresher.refresh(silent) }
        vm.confirmRemoveUnmatched()

        assertEquals(listOf(1L, 2L), unmatched.programs)
        assertNull(vm.removePreview.value)
        assertEquals(UiText.Res(R.string.settings_remove_unmatched_disabled), vm.message.value)
    }

    @Test
    fun `Given 確認のダイアログを出した後に同期が始まった（手動）、When 確定する、Then 回は消えず「同期中」の文言が出る`() =
        selectionRefusedWhileSyncing(silent = false)

    @Test
    fun `Given 確認のダイアログを出した後に同期が始まった（裏）、When 確定する、Then 回は消えず「同期中」の文言が出る`() =
        selectionRefusedWhileSyncing(silent = true)

    private fun selectionRefusedWhileSyncing(silent: Boolean) = runTest(dispatcher) {
        storage.put(1, 2)
        val refresher = refresher()
        val vm = storageViewModel(refresher)
        vm.toggle(EpisodeId(1))
        vm.requestDelete()
        assertNotNull(vm.confirm.value)

        backgroundScope.launch { refresher.refresh(silent) }
        vm.confirmDelete()

        assertEquals(listOf(1L, 2L), storage.ids)
        assertNull(vm.confirm.value)
        assertEquals(UiText.Res(R.string.storage_delete_disabled), vm.message.value)
    }

    @Test
    fun `同期中は削除の操作をしても確認を出さない`() = runTest(dispatcher) {
        unmatched.programs = listOf(1)
        storage.put(1)
        val refresher = refresher()
        val settings = settingsViewModel(refresher)
        val selection = storageViewModel(refresher)
        selection.toggle(EpisodeId(1))
        backgroundScope.launch { refresher.refresh() }

        settings.requestRemoveUnmatched()
        selection.requestDelete()

        assertNull(settings.removePreview.value)
        assertNull(selection.confirm.value)
    }

    @Test
    fun `Given 確認のダイアログを出した後に対象の回を聴き始めた、When 確定する、Then その回の番組は残り、ほかは消え、残したことを知らせる`() =
        runTest(dispatcher) {
            unmatched.programs = listOf(1, 2, 3)
            val vm = settingsViewModel()
            vm.requestRemoveUnmatched()

            play(2)
            vm.confirmRemoveUnmatched()

            assertEquals(listOf(2L), unmatched.programs)
            assertEquals(UiText.Plural(R.plurals.settings_remove_unmatched_kept, 1), vm.message.value)
        }

    @Test
    fun `Given 確認のダイアログを出した後に対象の回を聴き始めた、When 確定する、Then その回は残り、ほかは消え、残したことを知らせる`() =
        runTest(dispatcher) {
            storage.put(1, 2, 3)
            val vm = storageViewModel()
            listOf(1L, 2L, 3L).forEach { vm.toggle(EpisodeId(it)) }
            vm.requestDelete()

            play(2)
            vm.confirmDelete()

            assertEquals(listOf(2L), storage.ids)
            assertEquals(deletedMessage(deleted = 2, kept = 1), vm.message.value)
        }

    @Test
    fun `Given 取得元に見つからない番組が聴いている回の番組だけ、When 削除の行を押す、Then 確認は出ず、残したことを知らせる`() =
        runTest(dispatcher) {
            unmatched.programs = listOf(1)
            play(1)
            val vm = settingsViewModel()

            vm.requestRemoveUnmatched()

            assertNull(vm.removePreview.value)
            assertEquals(UiText.Plural(R.plurals.settings_remove_unmatched_kept, 1), vm.message.value)
        }

    @Test
    fun `Given 聴き終えた回がプレイヤーに載っている、When その回を選んで削除する、Then その回は消える`() = runTest(dispatcher) {
        storage.put(1, 2)
        play(1, isEnded = true)
        val vm = storageViewModel()

        vm.toggle(EpisodeId(1))
        vm.requestDelete()
        vm.confirmDelete()

        assertEquals(listOf(2L), storage.ids)
    }

    @Test
    fun `聴き終えた回の番組は取得元に見つからない番組の削除で消える`() = runTest(dispatcher) {
        unmatched.programs = listOf(1)
        play(1, isEnded = true)
        val vm = settingsViewModel()

        vm.requestRemoveUnmatched()
        vm.confirmRemoveUnmatched()

        assertEquals(emptyList(), unmatched.programs)
    }

    @Test
    fun `一時停止している聴いている回は選べない`() = runTest(dispatcher) {
        storage.put(1)
        val vm = storageViewModel()
        play(1)

        vm.toggle(EpisodeId(1))

        assertEquals(emptySet(), vm.selected.value)
        assertEquals(EpisodeId(1), vm.listening.value)
    }

    @Test
    fun `Given 確認のダイアログを出している間に取得元に見つからない番組が増えた、When 確定する、Then 増えた番組は消えない`() =
        runTest(dispatcher) {
            unmatched.programs = listOf(1)
            val vm = settingsViewModel()
            vm.requestRemoveUnmatched()

            unmatched.programs = listOf(1, 2)
            vm.confirmRemoveUnmatched()

            assertEquals(listOf(2L), unmatched.programs)
        }

    @Test
    fun `確認のダイアログを出している間に選んだ回は消えない`() = runTest(dispatcher) {
        storage.put(1, 2)
        val vm = storageViewModel()
        vm.toggle(EpisodeId(1))
        vm.requestDelete()

        vm.toggle(EpisodeId(2))
        vm.confirmDelete()

        assertEquals(listOf(2L), storage.ids)
    }

    @Test
    fun `削除に失敗したら失敗の文言を出す`() = runTest(dispatcher) {
        unmatched.programs = listOf(1)
        storage.put(1)
        val settings = settingsViewModel()
        val selection = storageViewModel()
        settings.requestRemoveUnmatched()
        selection.toggle(EpisodeId(1))
        selection.requestDelete()
        unmatched.failure = IllegalStateException()
        storage.failure = IllegalStateException()

        settings.confirmRemoveUnmatched()
        selection.confirmDelete()

        val expected = UiText.Res(R.string.episode_list_msg_action_failed).withErrorDetail("IllegalStateException")
        assertEquals(expected, settings.message.value)
        assertEquals(expected, selection.message.value)
        assertEquals(false, selection.isDeleting.value)
        assertEquals(setOf(EpisodeId(1)), selection.selected.value)
    }

    private fun play(id: Long, isEnded: Boolean = false) =
        nowPlaying.set(NowPlayingState(EpisodeId(id), "回 $id", programName = null, isPlaying = false, isEnded = isEnded))

    private fun TestScope.refresher() = idleLibraryRefresher(backgroundScope, nowPlaying = nowPlaying, repository = refreshRepository)

    /** 画面と同じように、`WhileSubscribed` の値を購読しておく。 */
    private fun TestScope.settingsViewModel(refresher: LibraryRefresher = refresher()): SettingsViewModel {
        val session = FakeSessionRepository()
        val settings = FakeAppSettingsRepository()
        val scheduler = DownloadScheduler(context, unmatched, settings, session)
        val syncScheduler = SyncScheduler(context, settings, session, Clock.System)
        val store = SessionStore(EmptyDataStore, unused<CredentialCipher>())
        val vm = SettingsViewModel(
            sessionRepository = session,
            settings = settings,
            scheduler = scheduler,
            syncScheduler = syncScheduler,
            sourceChanger = SourceChanger(PlayerConnection(context), scheduler, syncScheduler, refresher, unused<LocalDataReset>(), unused<DeviceDocuments>()),
            refresher = refresher,
            downloads = unmatched,
            nowPlaying = nowPlaying,
            library = InMemoryLibraryRepository(),
            playbackSharing = PlaybackSharing(db, unused<JellyfinGateway>(), store, Clock.System, PlaybackShareStatusStore(context, store)),
        )
        backgroundScope.launch { vm.isSyncing.collect {} }
        return vm
    }

    private fun TestScope.storageViewModel(refresher: LibraryRefresher = refresher()): StorageViewModel {
        val vm = StorageViewModel(storage, InMemoryLibraryRepository(), nowPlaying, refresher)
        backgroundScope.launch { vm.selection.collect {} }
        backgroundScope.launch { vm.listening.collect {} }
        backgroundScope.launch { vm.isSyncing.collect {} }
        return vm
    }

    private inline fun <reified T : Any> unused(): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, _ -> error("not used: ${method.name}") } as T
}

/** [SessionStore] を組み立てるためだけの空の [DataStore]。 */
private object EmptyDataStore : DataStore<Preferences> {
    override val data: Flow<Preferences> = emptyFlow()
    override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = error("not used")
}

/** 取得元に見つからない番組の id を持つ [DownloadRepository]。 */
private class UnmatchedFake : DownloadRepository by FakeDownloadRepository() {
    var programs: List<Long> = emptyList()
    var failure: Exception? = null

    override suspend fun unmatchedPrograms(except: EpisodeId?): UnmatchedPreview {
        val ids = programs.filter { it != except?.value }
        return UnmatchedPreview(UnmatchedPrograms(ids.size, ids.size, 0), ids.map(::ProgramId))
    }

    override suspend fun removeUnmatchedPrograms(programIds: List<ProgramId>, except: EpisodeId?): RemovedUnmatchedPrograms {
        failure?.let { throw it }
        val targets = programIds.map { it.value }.filter { it in programs }
        val removed = targets.filter { it != except?.value }
        programs = programs - removed.toSet()
        return RemovedUnmatchedPrograms(removed.size, targets.size - removed.size)
    }
}

/** 手元の回をメモリに持つ [LocalStorageRepository]。 */
private class StorageFake : LocalStorageRepository {
    private val episodes = MutableStateFlow<List<LocalEpisode>>(emptyList())
    var failure: Exception? = null
    val ids: List<Long> get() = episodes.value.map { it.episodeId.value }

    fun put(vararg ids: Long) {
        episodes.value = ids.map {
            LocalEpisode(
                episodeId = EpisodeId(it), programId = ProgramId(it), programName = "番組 $it", title = "回 $it",
                publishedAt = Instant.parse("2026-09-01T00:00:00Z"), sizeBytes = 1, pinned = false, played = false,
                hasSourceItemId = false, programSyncEnabled = false,
            )
        }
    }

    override fun observePrograms(): Flow<List<ProgramStorage>> = episodes.map { emptyList() }
    override fun observeEpisodes(): Flow<List<LocalEpisode>> = episodes
    override fun observeEpisodes(programId: ProgramId): Flow<List<LocalEpisode>> =
        episodes.map { list -> list.filter { it.programId == programId } }

    override suspend fun deleteLocalEpisodes(episodeIds: List<EpisodeId>, except: EpisodeId?): DeletedLocalEpisodes {
        failure?.let { throw it }
        val targets = episodeIds.filter { id -> episodes.value.any { it.episodeId == id } }
        val removed = targets.filter { it != except }.toSet()
        episodes.value = episodes.value.filter { it.episodeId !in removed }
        return DeletedLocalEpisodes(removed.size, targets.size - removed.size)
    }
}

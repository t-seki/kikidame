package dev.tseki.kikidame.ui.connect

import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.sync.SyncScheduler
import dev.tseki.kikidame.testing.DEVICE_TREE
import dev.tseki.kikidame.testing.FakeAppSettingsRepository
import dev.tseki.kikidame.testing.FakeSessionRepository
import dev.tseki.kikidame.testing.idleLibraryRefresher
import dev.tseki.kikidame.text.UiText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlin.test.assertEquals
import kotlin.time.Clock

/** 接続の 3 つの画面で、接続の設定の保存に失敗したときの文言。例外の名前があれば括弧で後ろに付き、無ければ付かない。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class ConnectSaveFailedTest {
    private val dispatcher = UnconfinedTestDispatcher()
    private val session = FakeSessionRepository(SessionState.SignedOut(null, null))

    private val saveFailed = UiText.Res(R.string.connect_error_save_failed)
    private val saveFailedWithName =
        UiText.Joined(listOf(saveFailed, UiText.Res(R.string.common_error_detail, "IllegalStateException")))

    /** 無名クラスの例外は `simpleName` が null になる。 */
    private val nameless = object : Exception() {}

    @Before
    fun setMain() = Dispatchers.setMain(dispatcher)

    @After
    fun resetMain() = Dispatchers.resetMain()

    private fun submitJellyfin(error: Exception): UiText? {
        session.signInError = error
        val vm = ConnectViewModel(session, { false })
        vm.onServerUrlChange("https://jellyfin.example.net")
        vm.onUserNameChange("alice")
        vm.submit()
        return vm.uiState.value.error
    }

    private fun TestScope.submitSmb(error: Exception): UiText? {
        session.connectSharedFolderError = error
        val vm = SmbConnectViewModel(session, { false }, idleLibraryRefresher(backgroundScope, session))
        vm.onHostChange("nas.example.net")
        vm.onShareChange("radio")
        vm.onGuestChange(true)
        vm.submit()
        return vm.uiState.value.error
    }

    private fun TestScope.pickDeviceFolder(error: Exception): UiText? {
        session.connectDeviceFolderError = error
        val scheduler = SyncScheduler(ApplicationProvider.getApplicationContext(), FakeAppSettingsRepository(), session, Clock.System)
        val vm = DeviceFolderViewModel(session, idleLibraryRefresher(backgroundScope, session), scheduler)
        vm.onPicked(DEVICE_TREE)
        return vm.uiState.value.error
    }

    @Test
    fun `Given Jellyfin の接続画面 When 保存が失敗する Then 例外の名前が後ろに付く`() = runTest(dispatcher) {
        assertEquals(saveFailedWithName, submitJellyfin(IllegalStateException()))
    }

    @Test
    fun `Given Jellyfin の接続画面 When 名前の無い例外で保存が失敗する Then 括弧は付かない`() = runTest(dispatcher) {
        assertEquals(saveFailed, submitJellyfin(nameless))
    }

    @Test
    fun `Given 共有フォルダの接続画面 When 保存が失敗する Then 例外の名前が後ろに付く`() = runTest(dispatcher) {
        assertEquals(saveFailedWithName, submitSmb(IllegalStateException()))
    }

    @Test
    fun `Given 共有フォルダの接続画面 When 名前の無い例外で保存が失敗する Then 括弧は付かない`() = runTest(dispatcher) {
        assertEquals(saveFailed, submitSmb(nameless))
    }

    @Test
    fun `Given 端末のフォルダの画面 When 保存が失敗する Then 例外の名前が後ろに付く`() = runTest(dispatcher) {
        assertEquals(saveFailedWithName, pickDeviceFolder(IllegalStateException()))
    }

    @Test
    fun `Given 端末のフォルダの画面 When 名前の無い例外で保存が失敗する Then 括弧は付かない`() = runTest(dispatcher) {
        assertEquals(saveFailed, pickDeviceFolder(nameless))
    }
}

package dev.tseki.kikidame.ui.connect

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.domain.SessionRepository
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.domain.SmbConnection
import dev.tseki.kikidame.sync.LibraryRefresher
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.withErrorDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SmbConnectUiState(
    val host: String = "",
    val share: String = "",
    val path: String = "",
    val guest: Boolean = false,
    val userName: String = "",
    val password: String = "",
    val isSubmitting: Boolean = false,
    val error: UiText? = null,
) {
    val canSubmit: Boolean
        get() = !isSubmitting && host.isNotBlank() && share.isNotBlank() && (guest || userName.isNotBlank())
}

/** SMB の共有に接続する画面。共有の直下が読めたら保存し、初回の全走査を始める。 */
@HiltViewModel
class SmbConnectViewModel @Inject constructor(
    private val sessionRepository: SessionRepository,
    private val localNetworkPermission: LocalNetworkPermissionCheck,
    private val refresher: LibraryRefresher,
) : ViewModel() {
    private companion object {
        const val TAG = "SmbConnect"
    }

    private val _uiState = MutableStateFlow(SmbConnectUiState())
    val uiState: StateFlow<SmbConnectUiState> = _uiState

    init {
        viewModelScope.launch {
            // ログアウトした後の入力補助（パスワードは残さない）
            val last = (sessionRepository.state.first() as? SessionState.SignedOut)?.lastSmb ?: return@launch
            _uiState.update {
                it.copy(host = last.host, share = last.share, path = last.path, userName = last.userName, guest = last.guest)
            }
        }
    }

    fun onHostChange(value: String) = _uiState.update { it.copy(host = value, error = null) }
    fun onShareChange(value: String) = _uiState.update { it.copy(share = value, error = null) }
    fun onPathChange(value: String) = _uiState.update { it.copy(path = value, error = null) }
    fun onGuestChange(value: Boolean) = _uiState.update { it.copy(guest = value, error = null) }
    fun onUserNameChange(value: String) = _uiState.update { it.copy(userName = value, error = null) }
    fun onPasswordChange(value: String) = _uiState.update { it.copy(password = value, error = null) }

    fun submit() {
        val s = _uiState.value
        if (!s.canSubmit) return
        _uiState.update { it.copy(isSubmitting = true, error = null) }
        viewModelScope.launch {
            try {
                sessionRepository.connectSharedFolder(
                    SmbConnection(
                        host = s.host,
                        share = s.share,
                        path = s.path,
                        userName = if (s.guest) "" else s.userName,
                        password = if (s.guest) "" else s.password,
                        guest = s.guest,
                    ),
                )
                _uiState.update { it.copy(isSubmitting = false, password = "") }
                // 画面が消えても最後まで走らせる（結果の文言は一覧側に出る）
                refresher.launchRefresh()
            } catch (e: SourceException) {
                Log.w(TAG, "connect to the shared folder failed", e)
                _uiState.update { it.copy(isSubmitting = false, error = e.connectErrorText(e.toSmbUserMessage(), localNetworkPermission)) }
            } catch (e: IllegalArgumentException) {
                _uiState.update { it.copy(isSubmitting = false, error = UiText.Res(R.string.smb_connect_error_invalid)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // DataStore / Keystore の失敗。落とさずに画面へ
                _uiState.update { it.copy(isSubmitting = false, error = UiText.Res(R.string.connect_error_save_failed).withErrorDetail(e::class.simpleName)) }
            }
        }
    }
}

/** SMB の接続画面の文言（Jellyfin の [toUserMessage] は URL やサーバの文言なので別にする）。 */
internal fun SourceException.toSmbUserMessage(): UiText = when (this) {
    is SourceException.Unauthorized -> UiText.Res(R.string.smb_error_unauthorized)
    is SourceException.Unreachable -> UiText.Res(R.string.smb_error_unreachable)
    is SourceException.Failed -> UiText.Res(R.string.smb_error_failed).withErrorDetail(message)
}

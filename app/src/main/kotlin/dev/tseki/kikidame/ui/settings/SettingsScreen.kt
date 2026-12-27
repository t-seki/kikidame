package dev.tseki.kikidame.ui.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.material3.FilterChip
import dev.tseki.kikidame.domain.ThemeMode
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import dev.tseki.kikidame.BuildConfig
import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.ConnectedSource
import dev.tseki.kikidame.domain.DeviceFolder
import dev.tseki.kikidame.domain.LocalStorageUsage
import dev.tseki.kikidame.domain.SelectedLibrary
import dev.tseki.kikidame.domain.Session
import dev.tseki.kikidame.domain.SmbConnection
import dev.tseki.kikidame.domain.SourceItemId
import dev.tseki.kikidame.domain.UnmatchedPreview
import dev.tseki.kikidame.domain.UnmatchedPrograms
import dev.tseki.kikidame.ui.theme.KikidameTheme
import androidx.compose.ui.tooling.preview.Preview
import kotlin.time.Instant
import dev.tseki.kikidame.domain.PlaybackShareStatus
import dev.tseki.kikidame.domain.SessionState
import dev.tseki.kikidame.domain.SyncAttempt
import dev.tseki.kikidame.domain.SyncOutcome
import dev.tseki.kikidame.sync.reason
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.ui.SectionTitle
import dev.tseki.kikidame.ui.ValueRow
import dev.tseki.kikidame.ui.connect.displayPath
import dev.tseki.kikidame.ui.resolve
import dev.tseki.kikidame.ui.source.ChangeSourceConfirmDialog
import dev.tseki.kikidame.ui.toDateTimeText
import dev.tseki.kikidame.ui.toText

/**
 * 設定の「最終同期」の補足の行。全走査の最後の試みが最終同期（[SessionState.Ready.lastFetchedAt]）より新しく、
 * しかも成功でないときだけ出す。
 */
internal sealed interface LastSyncNote {
    val at: Instant

    /** 失敗。[reason] は同期の結果のスナックバーと同じ文言。 */
    data class Failed(override val at: Instant, val reason: UiText) : LastSyncNote

    /** 「Wi-Fi のみ」で従量制だったので見送った。 */
    data class Skipped(override val at: Instant) : LastSyncNote
}

/** [LastSyncNote] を決める。最後の試みが無い・成功・最終同期より新しくないときは null（補足の行を出さない）。 */
internal fun SessionState.Ready.lastSyncNote(): LastSyncNote? {
    val attempt = lastSyncAttempt ?: return null
    val fetchedAt = lastFetchedAt
    if (fetchedAt != null && attempt.at <= fetchedAt) return null
    return when (val outcome = attempt.outcome) {
        SyncOutcome.Succeeded -> null
        SyncOutcome.SkippedNotOnWifi -> LastSyncNote.Skipped(attempt.at)
        is SyncOutcome.Failure -> LastSyncNote.Failed(attempt.at, outcome.reason())
    }
}

/** 取得元に見つからない番組を消す行の中身。 */
internal data class RemoveUnmatchedRow(val title: UiText, val supporting: UiText, val enabled: Boolean)

/** 番組の数は名前に入れず補足に出す（名前を 1 行に収める）。同期の間は押せず、補足は数の代わりに理由を出す。 */
internal fun removeUnmatchedRow(programCount: Int, isSyncing: Boolean) = RemoveUnmatchedRow(
    title = UiText.Res(R.string.settings_remove_unmatched),
    supporting = if (isSyncing) {
        UiText.Res(R.string.settings_remove_unmatched_disabled)
    } else {
        UiText.Plural(R.plurals.settings_remove_unmatched_count, programCount)
    },
    enabled = !isSyncing,
)

/**
 * 電池の最適化の一覧の画面を開く Intent。権限は要らない（Play の方針で直接の除外は求められないため。ADR 0014）。
 * 一覧からこのアプリを探して外すのは利用者。
 */
internal fun batteryOptimizationSettingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

/** このアプリが電池の最適化の対象のとき true（対象外なら行ごと出さない）。 */
internal fun isBatteryOptimized(context: Context): Boolean =
    !context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

/**
 * 「最終同期」の行。値は最後に成功した時刻（[SessionState.Ready.lastFetchedAt]）。[LastSyncNote] があれば補足の行を 1 行足す
 * （失敗は `error` の色で「<時刻> に失敗しました。<理由>」、見送りは通常の色で「<時刻> は Wi-Fi に接続していないため、同期しませんでした。」）。
 */
@Composable
private fun LastSyncRow(ready: SessionState.Ready?) {
    val note = ready?.lastSyncNote()
    ListItem(
        overlineContent = { Text(stringResource(R.string.settings_last_sync)) },
        headlineContent = { Text(ready?.lastFetchedAt?.toDateTimeText() ?: "-") },
        supportingContent = when (note) {
            null -> null
            is LastSyncNote.Failed -> {
                {
                    Text(
                        stringResource(R.string.settings_last_sync_failed, note.at.toDateTimeText(), note.reason.resolve()),
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            is LastSyncNote.Skipped -> {
                { Text(stringResource(R.string.settings_last_sync_skipped, note.at.toDateTimeText())) }
            }
        },
    )
}

/**
 * 「再生の共有」の行（ADR 0010 の決定 8）。値は最後に共有できた時刻（無ければ「未共有」）。
 * 最後に送れなかったのがそれより新しければ、`error` の色で「<時刻> に送れませんでした。<理由>送れなかった分は、次の同期で送ります。」を足す。
 * 理由は同期の失敗と同じ文言（[reason]）。通知は出さない。
 */
@Composable
private fun PlaybackSharingRow(status: PlaybackShareStatus) {
    val failure = status.currentFailure
    ListItem(
        overlineContent = { Text(stringResource(R.string.settings_playback_sharing)) },
        headlineContent = {
            Text(
                status.lastSucceededAt?.let { stringResource(R.string.settings_playback_sharing_ok, it.toDateTimeText()) }
                    ?: stringResource(R.string.settings_playback_sharing_none),
            )
        },
        supportingContent = failure?.let { (at, reason) ->
            {
                Text(
                    stringResource(R.string.settings_playback_sharing_failed, at.toDateTimeText(), reason.reason().resolve()),
                    color = MaterialTheme.colorScheme.error,
                )
            }
        },
    )
}

@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onChangeLibrary: () -> Unit,
    onOpenLicenses: () -> Unit,
    onOpenStorage: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val session by viewModel.session.collectAsStateWithLifecycle()
    val wifiOnly by viewModel.wifiOnly.collectAsStateWithLifecycle()
    val localStorage by viewModel.localStorage.collectAsStateWithLifecycle()
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val unmatched by viewModel.unmatched.collectAsStateWithLifecycle()
    val isSyncing by viewModel.isSyncing.collectAsStateWithLifecycle()
    val playbackShare by viewModel.playbackShare.collectAsStateWithLifecycle()
    val removePreview by viewModel.removePreview.collectAsStateWithLifecycle()
    val message by viewModel.message.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val context = LocalContext.current
    // 電池の最適化の判定は、画面に戻るたびにやり直す（一覧の画面から戻ったとき、行を消すため）
    var batteryOptimized by remember { mutableStateOf(isBatteryOptimized(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { batteryOptimized = isBatteryOptimized(context) }
    LaunchedEffect(message) {
        message?.let {
            snackbarHostState.showSnackbar(it.resolve(context))
            viewModel.consumeMessage()
        }
    }

    SettingsContent(
        session = session,
        wifiOnly = wifiOnly,
        localStorage = localStorage,
        themeMode = themeMode,
        unmatched = unmatched,
        isSyncing = isSyncing,
        removePreview = removePreview,
        batteryOptimized = batteryOptimized,
        snackbarHostState = snackbarHostState,
        playbackShare = playbackShare,
        onBack = onBack,
        onChangeLibrary = onChangeLibrary,
        onOpenLicenses = onOpenLicenses,
        onOpenStorage = onOpenStorage,
        onRemoveUnmatched = viewModel::requestRemoveUnmatched,
        onConfirmRemoveUnmatched = viewModel::confirmRemoveUnmatched,
        onCancelRemoveUnmatched = viewModel::cancelRemoveUnmatched,
        onSetWifiOnly = viewModel::setWifiOnly,
        onSetThemeMode = viewModel::setThemeMode,
        onSignOut = viewModel::signOut,
        onResetAndConnectElsewhere = viewModel::resetAndConnectElsewhere,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun SettingsContent(
    session: SessionState?,
    wifiOnly: Boolean,
    localStorage: LocalStorageUsage?,
    themeMode: ThemeMode?,
    unmatched: UnmatchedPrograms,
    isSyncing: Boolean,
    removePreview: UnmatchedPreview?,
    batteryOptimized: Boolean,
    snackbarHostState: SnackbarHostState,
    onBack: () -> Unit,
    onChangeLibrary: () -> Unit,
    onOpenLicenses: () -> Unit,
    onOpenStorage: () -> Unit,
    onRemoveUnmatched: () -> Unit,
    onConfirmRemoveUnmatched: () -> Unit,
    onCancelRemoveUnmatched: () -> Unit,
    onSetWifiOnly: (Boolean) -> Unit,
    onSetThemeMode: (ThemeMode) -> Unit,
    onSignOut: () -> Unit,
    onResetAndConnectElsewhere: () -> Unit,
    playbackShare: PlaybackShareStatus? = null,
) {
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.settings_title)) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back)) }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())) {
            val s = session
            val connected = (s as? SessionState.Ready)?.source
            val jellyfin = connected as? ConnectedSource.Jellyfin
            val jellyfinSession = jellyfin?.session ?: (s as? SessionState.NeedsLibrary)?.session
            val smb = (connected as? ConnectedSource.Smb)?.connection
            val deviceFolder = (connected as? ConnectedSource.Device)?.folder
            val isConnected = jellyfinSession != null || smb != null || deviceFolder != null
            // 値を見せる行はラベル上・値下（回の詳細と同じ向き）。操作の行は操作名が上で説明が下
            // 今の取得元（種類と場所）を出す。取得元は同時に 1 つ
            SectionTitle(stringResource(R.string.settings_section_source))
            ValueRow(
                stringResource(R.string.settings_source),
                when {
                    smb != null -> stringResource(R.string.settings_source_smb)
                    deviceFolder != null -> stringResource(R.string.settings_source_device)
                    jellyfinSession != null -> stringResource(R.string.settings_source_jellyfin)
                    else -> stringResource(R.string.settings_not_connected)
                },
            )
            if (smb != null) {
                ValueRow(stringResource(R.string.settings_smb_host), smb.host)
                ValueRow(stringResource(R.string.settings_smb_share), smb.share)
                ValueRow(stringResource(R.string.settings_smb_path), smb.path.ifEmpty { stringResource(R.string.settings_smb_path_root) })
                ValueRow(stringResource(R.string.settings_user), if (smb.guest) stringResource(R.string.settings_smb_guest) else smb.userName)
            } else if (deviceFolder != null) {
                // 端末のフォルダは端末の中のパス（ツリーの URI は利用者に読めない形なので出さない）
                ValueRow(stringResource(R.string.settings_device_folder), deviceFolder.displayPath().resolve())
            } else if (jellyfinSession != null) {
                ValueRow("URL", jellyfinSession.serverUrl)
                ValueRow(stringResource(R.string.settings_user), jellyfinSession.userName)
                ValueRow(
                    stringResource(R.string.settings_library),
                    jellyfin?.library?.name ?: stringResource(R.string.settings_library_none),
                    modifier = Modifier.clickable(onClick = onChangeLibrary),
                    supporting = stringResource(R.string.settings_library_tap),
                )
            }
            LastSyncRow(s as? SessionState.Ready)
            // 再生の共有（ADR 0010 の決定 8）: Jellyfin のブックのライブラリのときだけ（ほかでは null で出さない）
            playbackShare?.let { PlaybackSharingRow(it) }
            HorizontalDivider()
            SectionTitle(stringResource(R.string.settings_section_download))
            // 手元のファイルの合計。保持ルールや固定を調整する動機は容量なので、見えるようにする。押すと内訳の画面
            ValueRow(
                stringResource(R.string.settings_storage),
                localStorage?.toText()?.resolve() ?: "-",
                modifier = Modifier.clickable(onClick = onOpenStorage),
                supporting = stringResource(R.string.settings_storage_tap),
            )
            // 取得元に見つからない番組（消失・取得元 ID 無し）をまとめて消す。無ければ行ごと出さない。同期の間は押せない
            if (unmatched.programCount > 0) {
                val row = removeUnmatchedRow(unmatched.programCount, isSyncing)
                ListItem(
                    modifier = Modifier.clickable(enabled = row.enabled, onClick = onRemoveUnmatched),
                    headlineContent = {
                        Text(
                            row.title.resolve(),
                            color = if (row.enabled) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    supportingContent = { Text(row.supporting.resolve()) },
                )
            }
            ListItem(
                modifier = Modifier.clickable { onSetWifiOnly(!wifiOnly) },
                headlineContent = { Text(stringResource(R.string.settings_wifi_only)) },
                supportingContent = { Text(stringResource(R.string.settings_wifi_only_description)) },
                trailingContent = { Switch(checked = wifiOnly, onCheckedChange = onSetWifiOnly) },
            )
            // 電池の最適化の対象のときだけ出す。外すと裏の同期が遅れにくくなる。押すと電池の最適化の一覧の画面
            if (batteryOptimized) {
                ListItem(
                    modifier = Modifier.clickable {
                        // その設定画面を持たない ROM では何も起きない（落とさない）
                        try {
                            context.startActivity(batteryOptimizationSettingsIntent())
                        } catch (_: ActivityNotFoundException) {
                        }
                    },
                    headlineContent = { Text(stringResource(R.string.settings_battery_optimization)) },
                    supportingContent = { Text(stringResource(R.string.settings_battery_optimization_description)) },
                )
            }
            HorizontalDivider()
            SectionTitle(stringResource(R.string.settings_section_display))
            // テーマ。ラベル上・選択肢下。選んだ瞬間に MainActivity 側で切り替わる（再起動不要）
            ListItem(
                overlineContent = { Text(stringResource(R.string.settings_theme)) },
                headlineContent = {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                        for (choice in ThemeMode.entries) {
                            FilterChip(
                                selected = themeMode == choice,
                                onClick = { onSetThemeMode(choice) },
                                enabled = themeMode != null,
                                label = { Text(stringResource(choice.label())) },
                            )
                        }
                    }
                },
            )
            // 言語。切替は OS のアプリ別言語設定（Android 13+）に任せ、ここはそこへのリンクだけ（ADR 0006）
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ListItem(
                    modifier = Modifier.clickable {
                        context.startActivity(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                    },
                    headlineContent = { Text(stringResource(R.string.settings_language)) },
                    supportingContent = { Text(stringResource(R.string.settings_language_description)) },
                )
            }
            HorizontalDivider()
            // 見出しが無いと「表示」の続きに見えるので群にする
            SectionTitle(stringResource(R.string.settings_section_account))
            ListItem(
                modifier = Modifier.clickable(enabled = isConnected) { confirmSignOut = true },
                headlineContent = { Text(stringResource(R.string.settings_sign_out)) },
                supportingContent = { Text(stringResource(R.string.settings_sign_out_description)) },
            )
            ListItem(
                modifier = Modifier.clickable { confirmReset = true },
                headlineContent = { Text(stringResource(R.string.settings_connect_elsewhere), color = MaterialTheme.colorScheme.error) },
                supportingContent = { Text(stringResource(R.string.settings_connect_elsewhere_description)) },
            )
            HorizontalDivider()
            // ライセンス。MPL-2.0 で公開し、LGPL-3.0 の jellyfin-sdk-kotlin を同梱しているので、出どころと依存の一覧をここに置く
            SectionTitle(stringResource(R.string.settings_section_about))
            ValueRow(stringResource(R.string.settings_version), BuildConfig.VERSION_NAME)
            val uriHandler = LocalUriHandler.current
            ValueRow(
                stringResource(R.string.settings_license),
                "MPL-2.0",
                modifier = Modifier.clickable { uriHandler.openUri(SOURCE_URL) },
                supporting = stringResource(R.string.settings_license_description),
            )
            ListItem(
                modifier = Modifier.clickable { uriHandler.openUri(PRIVACY_POLICY_URL) },
                headlineContent = { Text(stringResource(R.string.settings_privacy_policy)) },
                supportingContent = { Text(stringResource(R.string.settings_privacy_policy_description)) },
            )
            ListItem(
                modifier = Modifier.clickable(onClick = onOpenLicenses),
                headlineContent = { Text(stringResource(R.string.settings_open_source_licenses)) },
                supportingContent = { Text(stringResource(R.string.settings_open_source_licenses_description)) },
            )
        }
    }

    if (confirmSignOut) {
        AlertDialog(
            onDismissRequest = { confirmSignOut = false },
            title = { Text(stringResource(R.string.settings_sign_out_title)) },
            text = { Text(stringResource(R.string.settings_sign_out_text)) },
            confirmButton = { TextButton(onClick = { confirmSignOut = false; onSignOut() }) { Text(stringResource(R.string.settings_sign_out)) } },
            dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    removePreview?.counts?.let { preview ->
        val programs = pluralStringResource(R.plurals.settings_remove_unmatched_programs, preview.programCount, preview.programCount)
        val episodes = if (preview.pinnedEpisodeCount > 0) {
            pluralStringResource(R.plurals.settings_remove_unmatched_episodes_pinned, preview.localEpisodeCount, preview.localEpisodeCount, preview.pinnedEpisodeCount)
        } else {
            pluralStringResource(R.plurals.settings_remove_unmatched_episodes, preview.localEpisodeCount, preview.localEpisodeCount)
        }
        AlertDialog(
            onDismissRequest = onCancelRemoveUnmatched,
            title = { Text(stringResource(R.string.settings_remove_unmatched_title)) },
            text = { Text(stringResource(R.string.settings_remove_unmatched_text, programs, episodes)) },
            confirmButton = {
                TextButton(onClick = onConfirmRemoveUnmatched) {
                    Text(stringResource(R.string.settings_remove_unmatched_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = onCancelRemoveUnmatched) { Text(stringResource(R.string.common_cancel)) } },
        )
    }
    if (confirmReset) {
        ChangeSourceConfirmDialog(
            onConfirm = { confirmReset = false; onResetAndConnectElsewhere() },
            onDismiss = { confirmReset = false },
        )
    }
}

private fun ThemeMode.label(): Int = when (this) {
    ThemeMode.SYSTEM -> R.string.settings_theme_system
    ThemeMode.DARK -> R.string.settings_theme_dark
    ThemeMode.LIGHT -> R.string.settings_theme_light
}

private const val SOURCE_URL = "https://github.com/t-seki/kikidame"
private const val PRIVACY_POLICY_URL = "https://github.com/t-seki/kikidame/blob/main/PRIVACY.md"

private val previewJellyfinSession = Session(serverUrl = "https://jellyfin.example.com", userName = "alice", userId = "u1", accessToken = "t")

@Composable
private fun SettingsContentPreviewHost(session: SessionState) {
    KikidameTheme {
        SettingsContent(
            session = session,
            wifiOnly = true,
            localStorage = LocalStorageUsage(totalBytes = 1_234_567_890L, episodeCount = 12),
            themeMode = ThemeMode.SYSTEM,
            unmatched = UnmatchedPrograms(programCount = 2, localEpisodeCount = 5, pinnedEpisodeCount = 1),
            isSyncing = false,
            removePreview = null,
            batteryOptimized = true,
            snackbarHostState = remember { SnackbarHostState() },
            onBack = {},
            onChangeLibrary = {},
            onOpenLicenses = {},
            onOpenStorage = {},
            onRemoveUnmatched = {},
            onConfirmRemoveUnmatched = {},
            onCancelRemoveUnmatched = {},
            onSetWifiOnly = {},
            onSetThemeMode = {},
            onSignOut = {},
            onResetAndConnectElsewhere = {},
        )
    }
}

@Preview(showBackground = true, heightDp = 1400)
@Composable
private fun SettingsContentPreview() {
    SettingsContentPreviewHost(
        SessionState.Ready(
            ConnectedSource.Jellyfin(previewJellyfinSession, SelectedLibrary(SourceItemId("lib1"), "ラジオ")),
            lastFetchedAt = Instant.fromEpochSeconds(1_760_000_000),
        ),
    )
}

@Preview(showBackground = true, heightDp = 1400)
@Composable
private fun SettingsContentNeedsLibraryPreview() {
    SettingsContentPreviewHost(SessionState.NeedsLibrary(previewJellyfinSession))
}

@Preview(showBackground = true, heightDp = 1400)
@Composable
private fun SettingsContentSmbPreview() {
    SettingsContentPreviewHost(
        SessionState.Ready(
            ConnectedSource.Smb(SmbConnection(host = "nas.local", share = "radio", path = "録音/2026", userName = "alice", password = "")),
            lastFetchedAt = Instant.fromEpochSeconds(1_760_000_000),
            // 最終同期の後の全走査が失敗した（「最終同期」の補足の行が赤字で出る）
            lastSyncAttempt = SyncAttempt(Instant.fromEpochSeconds(1_760_090_000), SyncOutcome.Unreachable),
        ),
    )
}

@Preview(showBackground = true, heightDp = 1400)
@Composable
private fun SettingsContentDevicePreview() {
    SettingsContentPreviewHost(
        SessionState.Ready(
            ConnectedSource.Device(DeviceFolder(treeUri = "content://com.android.externalstorage.documents/tree/primary%3ARadio", name = "Radio")),
            lastFetchedAt = null,
        ),
    )
}

@Preview(showBackground = true, heightDp = 1400)
@Composable
private fun SettingsContentSignedOutPreview() {
    SettingsContentPreviewHost(SessionState.SignedOut(lastServerUrl = null, lastUserName = null))
}

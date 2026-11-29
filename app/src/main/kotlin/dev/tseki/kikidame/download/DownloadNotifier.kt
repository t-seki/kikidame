package dev.tseki.kikidame.download

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.tseki.kikidame.MainActivity
import dev.tseki.kikidame.R
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.resolveForNotification
import javax.inject.Inject
import javax.inject.Singleton

/** ダウンロードの通知の中身。[title] は題、[lines] は本文の行（上から）。 */
data class DownloadNotificationContent(val title: UiText, val lines: List<UiText>)

/** ダウンロードの通知を出す・消す口。何をいつ出すかは [DownloadNotice] が決める。テストでは偽物に差し替える。 */
interface DownloadNotifier {
    /** 通知を出す（出ていれば置き換える）。出したら true。通知が許可されていない（出せなかった）ときは何もせず false。 */
    fun show(content: DownloadNotificationContent): Boolean

    /** 出ている通知を消す。出ていなければ何もしない。 */
    fun cancel()
}

/**
 * Android の通知で出す [DownloadNotifier]。チャンネルは「ダウンロード」（[CHANNEL_ID]、重要度は `IMPORTANCE_LOW`。音もポップアップも無い）。
 * 同期の失敗の通知（チャンネル `sync`、通知 ID 346）や再生の通知（通知 ID 1001）とは、チャンネルも通知 ID も分けている。
 * 本文は `InboxStyle` で 1 行ずつ並べる。押すとアプリを開き直して番組一覧を出す。利用者が払っても受け取らない（`deleteIntent` は置かない）。
 *
 * 文言を `String` に解決するのは、通知を組み立てる [show] の 1 か所だけ（ADR 0017）。そこまでは [UiText] で持つ。
 * 通知が許可されていない端末では出さない（許可を求め直さない）。
 */
@Singleton
class AndroidDownloadNotifier @Inject constructor(
    @ApplicationContext private val context: Context,
) : DownloadNotifier {
    override fun show(content: DownloadNotificationContent): Boolean {
        if (!canPost()) return false
        ensureChannel()
        val open = PendingIntent.getActivity(
            context,
            0,
            // 番組一覧（ログイン済みの始まりの画面）から開き直す
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val lines = content.lines.map { it.resolveForNotification(context) }
        val style = NotificationCompat.InboxStyle()
        lines.forEach(style::addLine)
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(content.title.resolveForNotification(context))
            // 畳んだ表示には先頭の 1 行を出す
            .setContentText(lines.firstOrNull())
            .setStyle(style)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        return try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
            true
        } catch (e: SecurityException) {
            // 確かめた直後に許可が取り消されたとき。出さないままにする
            false
        }
    }

    override fun cancel() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    private fun canPost(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun ensureChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.download_notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "downloads"
        const val NOTIFICATION_ID = 347
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class DownloadNotifierModule {
    @Binds
    abstract fun bindDownloadNotifier(impl: AndroidDownloadNotifier): DownloadNotifier
}

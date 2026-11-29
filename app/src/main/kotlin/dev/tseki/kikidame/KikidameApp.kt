package dev.tseki.kikidame

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Configuration
import dagger.hilt.android.HiltAndroidApp
import dev.tseki.kikidame.di.ApplicationScope
import dev.tseki.kikidame.download.DownloadNotice
import dev.tseki.kikidame.sync.SyncScheduler
import kotlinx.coroutines.CoroutineScope
import javax.inject.Inject

@HiltAndroidApp
class KikidameApp : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var syncScheduler: SyncScheduler
    @Inject lateinit var appForeground: AppForeground
    @Inject lateinit var downloadNotice: DownloadNotice
    @Inject @ApplicationScope lateinit var applicationScope: CoroutineScope

    /** Worker に Hilt で注入するため、WorkManager の既定の initializer はマニフェストで外している。 */
    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        // アプリが前面に出るたび: ダウンロードの通知を消して数え直す。定期同期の登録（制約の変更を拾う）と、
        // 前回の同期（または失敗した試み）から 15 分以上なら起動時同期
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            AppForegroundObserver(appForeground, applicationScope, downloadNotice) { syncScheduler.onAppStart() },
        )
    }
}

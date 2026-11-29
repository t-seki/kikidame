package dev.tseki.kikidame

import javax.inject.Inject
import javax.inject.Singleton

/**
 * アプリが前面にあるか。書くのは [KikidameApp] の `ProcessLifecycleOwner` の observer だけ。
 * 初期値は false（WorkManager が裏でプロセスを起こしたときは、observer の `onStart` が来ない）。
 */
@Singleton
class AppForeground @Inject constructor() {
    @Volatile
    var isForeground: Boolean = false
}

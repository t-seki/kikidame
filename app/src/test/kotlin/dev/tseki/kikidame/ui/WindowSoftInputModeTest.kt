package dev.tseki.kikidame.ui

import android.content.ComponentName
import android.content.Context
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.test.assertEquals

/** キーボードを出しても窓の全体はずらさない（ずれるとトップバーが時計に重なる）。避けるのは各画面の余白で行う。 */
@RunWith(AndroidJUnit4::class)
class WindowSoftInputModeTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun mainActivityDoesNotPanForKeyboard() {
        val info = context.packageManager.getActivityInfo(ComponentName(context, MainActivity::class.java), 0)
        assertEquals(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            info.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST,
        )
    }
}

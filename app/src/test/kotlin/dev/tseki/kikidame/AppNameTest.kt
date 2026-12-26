package dev.tseki.kikidame

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** 利用者に見えるアプリの名前は、言語を問わず小文字の「kikidame」。 */
@RunWith(AndroidJUnit4::class)
class AppNameTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Given 端末の言語が日本語、When アプリを開く、Then 番組の画面の題が「kikidame」と出る。 */
    @Test
    @Config(qualifiers = "ja")
    fun programListTitleIsLowercaseInJapanese() {
        assertEquals("kikidame", context.getString(R.string.program_list_title))
    }

    /** Given 端末の言語が英語、When アプリを開く、Then 番組の画面の題が「kikidame」と出る。 */
    @Test
    @Config(qualifiers = "en")
    fun programListTitleIsLowercaseInEnglish() {
        assertEquals("kikidame", context.getString(R.string.program_list_title))
    }

    /** Given release と debug のビルド、When 端末のアプリの一覧を見る、Then 名前が「kikidame」と「kikidame (debug)」と出る。 */
    @Test
    fun appLabelIsLowercase() {
        val expected = if (BuildConfig.DEBUG) "kikidame (debug)" else "kikidame"
        assertEquals(expected, context.applicationInfo.loadLabel(context.packageManager).toString())
    }
}

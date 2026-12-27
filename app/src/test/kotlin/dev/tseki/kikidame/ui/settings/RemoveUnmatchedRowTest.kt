package dev.tseki.kikidame.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.ui.resolve
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals

/** 設定の「取得元に見つからない番組を手元から削除」の行の、名前・補足・押せるかどうか。 */
@RunWith(AndroidJUnit4::class)
class RemoveUnmatchedRowTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Given 端末の言語が日本語で、取得元に見つからない番組が 1 つ、When 設定を開く、Then 名前は数を持たず、補足が「1 番組」 */
    @Test
    @Config(qualifiers = "ja")
    fun japaneseRowShowsTheCountInTheSupportingText() {
        val row = removeUnmatchedRow(programCount = 1, isSyncing = false)
        assertEquals("取得元に見つからない番組を手元から削除", row.title.resolve(context))
        assertEquals("1 番組", row.supporting.resolve(context))
        assertEquals(true, row.enabled)
    }

    /** Given 端末の言語が英語で、取得元に見つからない番組が 1 つか 3 つ、When 設定を開く、Then 名前は数を持たず、補足が「1 program」か「3 programs」 */
    @Test
    @Config(qualifiers = "en")
    fun englishRowShowsTheCountInTheSupportingText() {
        for ((count, expected) in listOf(1 to "1 program", 3 to "3 programs")) {
            val row = removeUnmatchedRow(programCount = count, isSyncing = false)
            assertEquals("Remove programs not found on the source", row.title.resolve(context))
            assertEquals(expected, row.supporting.resolve(context))
        }
    }

    /** Given 取得元に見つからない番組があり、同期の間である、When 設定を見る、Then 補足が「同期が終わると使えます。」だけで、行を押せない */
    @Test
    @Config(qualifiers = "ja")
    fun rowIsDisabledWithoutTheCountWhileSyncing() {
        val row = removeUnmatchedRow(programCount = 3, isSyncing = true)
        assertEquals("取得元に見つからない番組を手元から削除", row.title.resolve(context))
        assertEquals("同期が終わると使えます。", row.supporting.resolve(context))
        assertEquals(false, row.enabled)
    }
}

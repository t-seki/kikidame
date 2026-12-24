package dev.tseki.kikidame.ui.settings

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.tseki.kikidame.R
import dev.tseki.kikidame.ui.resolve
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 確認ダイアログの本文と、削除した後のスナックバーの文言（日本語）。部品をつないだ後の形を見る。 */
@RunWith(AndroidJUnit4::class)
@Config(qualifiers = "ja")
class ConfirmAndMessageTextTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val res get() = context.resources

    /** Given 3 回を削除し、聴いている回 1 件を残した、When スナックバーが出る、Then 「。。」にならない */
    @Test
    fun snackbarAfterDeleteWithKeptHasSingleSentenceEnd() {
        assertEquals("3 回を削除しました。聴いている回 1 件は残しました。", deletedMessage(deleted = 3, kept = 1)!!.resolve(context))
    }

    @Test
    fun snackbarAfterDeleteOnly() {
        assertEquals("3 回を削除しました。", deletedMessage(deleted = 3, kept = 0)!!.resolve(context))
    }

    /** Given 見つからない番組 2・手元の回 5（うち固定 1）、When まとめて削除する確認を開く、Then 本文は決めた文面 */
    @Test
    fun removeUnmatchedDialogBody() {
        val programs = res.getQuantityString(R.plurals.settings_remove_unmatched_programs, 2, 2)
        val episodes = res.getQuantityString(R.plurals.settings_remove_unmatched_episodes_pinned, 5, 5, 1)
        assertEquals(
            "取得元に見つからない 2 番組を手元から削除しますか？ 手元の 5 回（うち固定 1 回）と再生位置も削除されます。取得元に戻っても、削除したものは元に戻りません。",
            res.getString(R.string.settings_remove_unmatched_text, programs, episodes),
        )
    }

    /** Given 取得元に見つからない回を含む 3 回を選んだ、When 削除の確認を開く、Then 「削除しますか？」と次の文の間は半角スペース 1 つ */
    @Test
    fun deleteDialogKeepsOneSpaceAfterQuestion() {
        val sentences = listOf(
            res.getQuantityString(R.plurals.storage_delete_text, 3, 3, "375 MB"),
            res.getQuantityString(R.plurals.storage_delete_text_unrecoverable, 1, 1),
        )
        val body = sentences.joinToString(res.getString(R.string.storage_sentence_separator))
        assertEquals("3 回（375 MB）のファイルを手元から削除しますか？ うち 1 回は取得元に見つからないため、一覧からも削除され、元に戻せません。", body)
        assertTrue("？ う" in body)
    }
}

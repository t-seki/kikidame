package dev.tseki.kikidame.text

import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SyncOutcome
import dev.tseki.kikidame.sync.reason
import org.junit.Test
import kotlin.test.assertEquals

class UiTextTest {
    private val base = UiText.Res(R.string.common_error_save_settings)

    @Test
    fun `Given 例外の名前がある失敗 When 詳細をつなぐ Then 文の後ろに common_error_detail が付く`() {
        assertEquals(
            UiText.Joined(listOf(base, UiText.Res(R.string.common_error_detail, "IOException"))),
            base.withErrorDetail("IOException"),
        )
    }

    @Test
    fun `Given 例外の名前や詳細が空の失敗 When 詳細をつなぐ Then 括弧は付かない`() {
        assertEquals(base, base.withErrorDetail(""))
        assertEquals(base, base.withErrorDetail("  "))
        assertEquals(base, base.withErrorDetail(null))
    }

    @Test
    fun `Given 取得元に届かない失敗 When 理由を作る Then 括弧は付かない`() {
        assertEquals(UiText.Res(R.string.sync_error_unreachable), SyncOutcome.Unreachable.reason())
    }

    @Test
    fun `Given 取得の失敗と取り込みの失敗 When 理由を作る Then 文の後ろに詳細が付き、空なら付かない`() {
        assertEquals(
            UiText.Joined(listOf(UiText.Res(R.string.sync_error_fetch_failed), UiText.Res(R.string.common_error_detail, "HTTP 500"))),
            SyncOutcome.FetchFailed("HTTP 500").reason(),
        )
        assertEquals(UiText.Res(R.string.sync_error_import_failed), SyncOutcome.ImportFailed("").reason())
    }
}

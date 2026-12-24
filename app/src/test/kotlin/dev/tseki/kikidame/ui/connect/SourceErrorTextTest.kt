package dev.tseki.kikidame.ui.connect

import dev.tseki.kikidame.R
import dev.tseki.kikidame.domain.SourceException
import dev.tseki.kikidame.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

class SourceErrorTextTest {
    @Test
    fun `Given 詳細のあるサーバーの失敗 When 接続画面の文言にする Then 文の後ろに common_error_detail が付く`() {
        assertEquals(
            UiText.Joined(listOf(UiText.Res(R.string.sync_error_server_failed), UiText.Res(R.string.common_error_detail, "HTTP 500"))),
            SourceException.Failed("HTTP 500").toUserMessage(),
        )
    }

    @Test
    fun `Given 詳細が空のサーバーの失敗 When 接続画面の文言にする Then 括弧は付かない`() {
        assertEquals(UiText.Res(R.string.sync_error_server_failed), SourceException.Failed("").toUserMessage())
    }

    @Test
    fun `Given 詳細のある共有フォルダの失敗 When SMB の文言にする Then 文の後ろに common_error_detail が付く`() {
        assertEquals(
            UiText.Joined(listOf(UiText.Res(R.string.smb_error_failed), UiText.Res(R.string.common_error_detail, "STATUS_IO_TIMEOUT"))),
            SourceException.Failed("STATUS_IO_TIMEOUT").toSmbUserMessage(),
        )
    }

    @Test
    fun `Given 詳細が空の共有フォルダの失敗 When SMB の文言にする Then 括弧は付かない`() {
        assertEquals(UiText.Res(R.string.smb_error_failed), SourceException.Failed("").toSmbUserMessage())
    }
}

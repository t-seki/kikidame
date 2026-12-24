package dev.tseki.kikidame.playback

import androidx.media3.common.PlaybackException
import dev.tseki.kikidame.R
import dev.tseki.kikidame.text.UiText
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackErrorTextTest {
    @Test
    fun `Given ファイルが無い失敗 When 再生の失敗の文言にする Then 括弧の付かないファイルの文言になる`() {
        assertEquals(
            UiText.Res(R.string.playback_error_file_not_found),
            playbackErrorText(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, "ERROR_CODE_IO_FILE_NOT_FOUND"),
        )
    }

    @Test
    fun `Given ファイル以外の理由の失敗 When 再生の失敗の文言にする Then 文の後ろに common_error_detail でエラーの名前が付く`() {
        assertEquals(
            UiText.Joined(
                listOf(
                    UiText.Res(R.string.playback_error_failed),
                    UiText.Res(R.string.common_error_detail, "ERROR_CODE_DECODING_FAILED"),
                ),
            ),
            playbackErrorText(PlaybackException.ERROR_CODE_DECODING_FAILED, "ERROR_CODE_DECODING_FAILED"),
        )
    }
}

package dev.tseki.kikidame.playback

import androidx.media3.common.PlaybackException
import dev.tseki.kikidame.R
import dev.tseki.kikidame.text.UiText
import dev.tseki.kikidame.text.withErrorDetail

/** 再生の失敗を知らせる文言。ファイルが無いときは専用の文、それ以外は文の後ろにエラーの名前を括弧でつなぐ。 */
internal fun playbackErrorText(errorCode: Int, errorCodeName: String): UiText =
    when (errorCode) {
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> UiText.Res(R.string.playback_error_file_not_found)
        else -> UiText.Res(R.string.playback_error_failed).withErrorDetail(errorCodeName)
    }

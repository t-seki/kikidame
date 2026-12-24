package dev.tseki.kikidame.text

import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import dev.tseki.kikidame.R

/**
 * Composable の外で作る文言（ADR 0006）。ViewModel・`LibraryRefresher`・`NowPlaying`・`EpisodeDetails` は `String` ではなく
 * これを返し、表示する Composable が `ui/` の `resolve()` で `strings.xml` から引く。文字列に解決するのは `ui/` の中だけで、
 * `Context.getString` を ViewModel や Service に書かない（例外は `PlaybackService`（ADR 0006）と、Android の通知を組み立てる箇所
 * （ADR 0017。[resolveForNotification] を使う）。通知と Android Auto へは `String` を渡すしかないため）。
 * 書式引数（[Res.args] / [Plural.args]）は `String` / `Int` などの値だけで、[UiText] は入れない（文言の入れ子は [Joined] で表す）。
 * data class なので、テストは `assertEquals(UiText.Res(R.string.x, 12), actual)` で「どの文言が、どの引数で選ばれたか」を比較できる。
 */
sealed interface UiText {
    /** 取得元から来た名前など、翻訳しない文字列。 */
    data class Plain(val text: String) : UiText

    data class Res(@StringRes val id: Int, val args: List<Any>) : UiText {
        constructor(@StringRes id: Int, vararg args: Any) : this(id, args.toList())
    }

    /** `<plurals>`。[args] が空なら [quantity] をそのまま書式の引数にする（`%d 回` の典型）。 */
    data class Plural(@PluralsRes val id: Int, val quantity: Int, val args: List<Any>) : UiText {
        constructor(@PluralsRes id: Int, quantity: Int, vararg args: Any) : this(id, quantity, args.toList())
    }

    /** 複数の文言を [separator] でつなぐ（同期の結果の「。」「、」など、区切りも言語で変わる）。 */
    data class Joined(val parts: List<UiText>, val separator: UiText = Plain("")) : UiText
}

/**
 * 文の後ろに例外の名前などの詳細を `（IOException）` の形でつなぐ（[R.string.common_error_detail]）。[detail] が空（空白だけを含む）なら何も付けない。
 */
fun UiText.withErrorDetail(detail: String?): UiText =
    if (detail.isNullOrBlank()) this else UiText.Joined(listOf(this, UiText.Res(R.string.common_error_detail, detail)))

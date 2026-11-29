package dev.tseki.kikidame.text

import android.content.Context

/**
 * 通知を組み立てる箇所が、[UiText] を文字列に解決する（システムの UI へは `String` を渡すしかないため。ADR 0017）。
 * 呼んでよいのは通知を組み立てる箇所だけ。画面の文言は `ui/` の `resolve()` で解決する（ADR 0006）。
 */
internal fun UiText.resolveForNotification(context: Context): String = when (this) {
    is UiText.Plain -> text
    is UiText.Res -> context.getString(id, *args.toTypedArray())
    is UiText.Plural -> context.resources.getQuantityString(id, quantity, *args.ifEmpty { listOf(quantity) }.toTypedArray())
    is UiText.Joined -> parts.joinToString(separator.resolveForNotification(context)) { it.resolveForNotification(context) }
}

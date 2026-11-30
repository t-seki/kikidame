package dev.tseki.kikidame.ui.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp

/**
 * シークバーの下の列で、ラベルを落としてアイコンだけにするボタンを決める（docs/ui.md の「再生画面」）。
 * [labeled] と [iconOnly] は各ボタンのラベルあり・アイコンだけのときの幅。[dropOrder] はラベルを落としてよいボタンの添字を、落とす順に並べたもの
 * （名前のラベルだけを入れる。値のラベルは落とすと値が見えなくなるので入れない）。
 * 全部の幅が [available] に収まるまで [dropOrder] の順に 1 つずつ落とし、収まった所で止める。全部落としても収まらなければ全部落とす。
 */
internal fun subActionLabelsToDrop(available: Int, labeled: List<Int>, iconOnly: List<Int>, dropOrder: List<Int>): Set<Int> {
    val dropped = mutableSetOf<Int>()
    fun total() = labeled.indices.sumOf { if (it in dropped) iconOnly[it] else labeled[it] }
    for (index in dropOrder) {
        if (total() <= available) break
        dropped += index
    }
    return dropped
}

/**
 * 再生画面の中身の並び。[content]（タイトルからボタン類まで）を先に測り、その上に [image] を [gap] を空けて置き、全体を縦の真ん中に寄せる。
 * 画像の枠は幅の [imageWidthFraction] を上限に、残りの高さに収まる大きさ。残りの高さが無いとき（[content] と [gap] で高さを使い切るとき）は、
 * 画像も [gap] も置かない（場所も取らない。画像の無い番組と同じ）。[content] の並びと大きさは画像のあるなしで変えない。
 */
@Composable
internal fun ImageAboveContent(
    image: (@Composable () -> Unit)?,
    gap: Dp,
    imageWidthFraction: Float,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Layout(contents = listOf(image ?: {}, content), modifier = modifier) { (imageMeasurables, contentMeasurables), constraints ->
        val width = constraints.maxWidth
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val body = contentMeasurables.map { it.measure(loose) }
        val bodyHeight = body.sumOf { it.height }
        val gapPx = gap.roundToPx()
        val maxImageWidth = (width * imageWidthFraction).toInt()
        val room = if (constraints.hasBoundedHeight) constraints.maxHeight - bodyHeight - gapPx else maxImageWidth
        val picture = if (room > 0) imageMeasurables.map { it.measure(Constraints(maxWidth = maxImageWidth, maxHeight = room)) } else emptyList()
        val pictureHeight = picture.maxOfOrNull { it.height } ?: 0
        val imageBlock = if (pictureHeight > 0) pictureHeight + gapPx else 0
        val total = imageBlock + bodyHeight
        val height = if (constraints.hasBoundedHeight) constraints.maxHeight else maxOf(total, constraints.minHeight)
        layout(width, height) {
            var y = (height - total) / 2
            if (pictureHeight > 0) {
                picture.forEach { it.placeRelative((width - it.width) / 2, y) }
                y += imageBlock
            }
            body.forEach {
                it.placeRelative((width - it.width) / 2, y)
                y += it.height
            }
        }
    }
}

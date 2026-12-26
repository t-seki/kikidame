package dev.tseki.kikidame.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.Dp

/**
 * 値を見せる行（docs/ui.md「共通の規則」）: ラベルが上（overline）、値が下（headline）。設定アプリと同じ向きで、
 * ラベル／値の組が並ぶ画面はラベルを目で追うのでこの向きが走査しやすい。回の詳細と設定で使う。操作の行は headline = 操作名、supporting = 説明で、これは使わない。
 */
@Composable
fun ValueRow(label: String, value: String, modifier: Modifier = Modifier, supporting: String? = null) {
    ListItem(
        modifier = modifier,
        overlineContent = { Text(label) },
        headlineContent = { Text(value) },
        supportingContent = supporting?.let { { Text(it) } },
    )
}

/**
 * 聴いている回の行を、画面の端まで塗らない角丸の面にする（docs/ui.md「共通の規則」）。背景を塗る `Surface` の modifier の先頭側、
 * クリックより前に置く（後に置くと波紋が角丸からはみ出す）。中身の左右の余白は [rowHorizontalPadding] にする。
 */
internal fun Modifier.nowPlayingPanel(listening: Boolean): Modifier =
    if (listening) padding(horizontal = 8.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp)) else this

/** 回の行の中身の左右の余白。聴いている回の面は外側に 8dp あるので内側は 8dp にし、中身の左端をほかの行（16dp）とそろえる。 */
internal fun rowHorizontalPadding(listening: Boolean): Dp = if (listening) 8.dp else 16.dp

/** 一覧の節の見出し。回の詳細、設定の「サーバー」などで同じ形。 */
@Composable
fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 4.dp),
    )
}

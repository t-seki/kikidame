package dev.tseki.kikidame.ui

import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** ボトムシートの見出しなど、行（[SheetListItem]）でない中身の左右の余白。`ListItem` の左右の余白と同じにして、左端を揃える。 */
internal val SheetHorizontalPadding = 16.dp

/** ボトムシートの中の行。`ListItem` の既定の背景（`surface`）はシートの面の色と違い、見出しとの境目に線が見えるので、背景を透明にする。 */
@Composable
internal fun SheetListItem(
    headlineContent: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    supportingContent: (@Composable () -> Unit)? = null,
    leadingContent: (@Composable () -> Unit)? = null,
    trailingContent: (@Composable () -> Unit)? = null,
) {
    ListItem(
        headlineContent = headlineContent,
        modifier = modifier,
        supportingContent = supportingContent,
        leadingContent = leadingContent,
        trailingContent = trailingContent,
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

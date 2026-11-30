package dev.tseki.kikidame.ui.player

import org.junit.Test
import kotlin.test.assertEquals

/** シークバーの下の列で、ラベルを落とすボタンの決め方。添字は 0 = 倍速、1 = スリープ、2 = チャプター。 */
class SubActionLabelsTest {
    private val labeled = listOf(80, 100, 120)
    private val iconOnly = listOf(58, 58, 58)

    @Test
    fun fitsWithAllLabels() {
        assertEquals(emptySet(), subActionLabelsToDrop(300, labeled, iconOnly, dropOrder = listOf(2, 1)))
    }

    @Test
    fun dropsChapterFirstAndKeepsSleepWhenThatFits() {
        // 80 + 100 + 58 = 238
        assertEquals(setOf(2), subActionLabelsToDrop(250, labeled, iconOnly, dropOrder = listOf(2, 1)))
    }

    @Test
    fun dropsSleepNameAfterChapter() {
        // 80 + 58 + 58 = 196
        assertEquals(setOf(2, 1), subActionLabelsToDrop(200, labeled, iconOnly, dropOrder = listOf(2, 1)))
    }

    @Test
    fun neverDropsValueLabels() {
        // スリープの残り時間（値）は dropOrder に入らないので、収まらなくても落とさない
        assertEquals(setOf(2), subActionLabelsToDrop(100, labeled, iconOnly, dropOrder = listOf(2)))
    }

    @Test
    fun withoutChaptersDropsSleepName() {
        assertEquals(setOf(1), subActionLabelsToDrop(150, listOf(80, 100), listOf(58, 58), dropOrder = listOf(1)))
    }
}

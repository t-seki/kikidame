package dev.tseki.kikidame.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import androidx.test.core.app.ApplicationProvider
import dev.tseki.kikidame.R
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** ランチャー アイコンの層を 108 のビューポートの 4 倍に描き、決まった点の色を見る。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class)
class LauncherIconTest {
    private val icon = ApplicationProvider.getApplicationContext<Application>()
        .getDrawable(R.mipmap.ic_launcher) as AdaptiveIconDrawable

    /** 図柄の上の点（上の棒、下の棒、本体）。 */
    private val inked = listOf(54.0 to 32.0, 54.0 to 39.5, 36.0 to 61.0)

    /** 図柄の外の点（再生の三角の抜き、2 本の棒の間、本体の外、隅）。 */
    private val blank = listOf(52.0 to 61.0, 54.0 to 36.0, 54.0 to 80.0, 10.0 to 10.0)

    private fun render(drawable: Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(108 * SCALE, 108 * SCALE, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, bitmap.width, bitmap.height)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    private fun Bitmap.at(point: Pair<Double, Double>) =
        "#%08X".format(getPixel((point.first * SCALE).toInt(), (point.second * SCALE).toInt()))

    private fun assertMark(bitmap: Bitmap, ink: String) {
        inked.forEach { assertEquals(ink, bitmap.at(it), "図柄の点 $it") }
        blank.forEach { assertEquals("#00000000", bitmap.at(it), "抜きの点 $it") }
    }

    /** unit test は debug しか無いので、release の地の色は main のリソースを直接読む。 */
    @Test
    fun `Given release のビルド、When ランチャーのアイコンを描く、Then #F5A623 の地に #3D2600 の上の図柄が出る`() {
        val background = File("src/main/res/drawable/ic_launcher_background.xml").readText()
        assertTrue("android:fillColor=\"#F5A623\"" in background)
        assertMark(render(icon.foreground), "#FF3D2600")
    }

    @Test
    fun `Given debug のビルド、When 同じく描く、Then 地が #4DB6AC で、図柄は同じである`() {
        val background = render(icon.background)
        (inked + blank).forEach { assertEquals("#FF4DB6AC", background.at(it), "地の点 $it") }
        assertMark(render(icon.foreground), "#FF3D2600")
    }

    @Test
    fun `Given Android 13 以降のテーマ アイコン、When 有効にする、Then 同じ図柄が 1 色で出る`() {
        // 色はシステムが付けるので、形（不透明な点と透明な点）が前景と同じことを見る
        val monochrome = assertNotNull(icon.monochrome)
        assertMark(render(monochrome), "#FF3D2600")
    }

    private companion object {
        const val SCALE = 4
    }
}

package ru.klaviatura

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.klaviatura.voice.VoicePalette
import ru.klaviatura.voice.VoiceRecorderActivity
import java.io.File

/**
 * 1.6.0: the voice tools page opened by a quick tap on the recorder key.
 * Renders light and dark variants to PNG (build/voice-shots) and checks colours, buttons and insets.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w393dp-h851dp-xxhdpi")
class VoiceRecorderUiTest {
    private fun buttons(v: View): List<Button> = when (v) {
        is Button -> listOf(v)
        is ViewGroup -> (0 until v.childCount).flatMap { buttons(v.getChildAt(it)) }
        else -> emptyList()
    }

    private fun render(night: Boolean, name: String, statusBarPx: Int = 0): View {
        RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
        val dir = File(RuntimeEnvironment.getApplication().filesDir, "recordings").apply { mkdirs() }
        listOf("voice-1765270000000.m4a", "voice-1765280000000.m4a").forEach { File(dir, it).writeBytes(ByteArray(300_000)) }
        val activity = Robolectric.buildActivity(VoiceRecorderActivity::class.java).setup().get()
        val content = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        if (statusBarPx > 0) {
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, statusBarPx, 0, 0))
                .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 0, statusBarPx / 2)).build()
            ViewCompat.dispatchApplyWindowInsets(content, insets)
        }
        val w = 1179; val h = 2556
        content.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        content.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        content.draw(Canvas(bmp))
        val out = File(System.getProperty("kl.shots.dir") ?: "build/voice-shots").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return content
    }

    @Test fun lightAndDarkPagesUseReadableThemeColours() {
        for (night in listOf(false, true)) {
            val content = render(night, if (night) "voice_dark" else "voice_light", statusBarPx = 141)
            val ctx = content.context
            val p = VoicePalette.resolve(ctx, useKeyboardTheme = false)
            assertEquals(night, p.dark)
            assertTrue("text contrast", ColorUtils.calculateContrast(p.onSurface, p.surface) >= 7.0)
            assertTrue("weak text contrast", ColorUtils.calculateContrast(p.onSurfaceWeak, p.background) >= 4.5)
            val all = buttons(content)
            assertTrue(all.size >= 6)
            val density = ctx.resources.displayMetrics.density
            for (b in all) {
                assertTrue("${b.text}: not all caps", !b.isAllCaps)
                assertTrue("${b.text}: touch target ${b.height}", b.height >= (40 * density).toInt() - 1)
            }
            // the top app bar starts below the status bar
            assertEquals(141, content.paddingTop)
        }
    }
}

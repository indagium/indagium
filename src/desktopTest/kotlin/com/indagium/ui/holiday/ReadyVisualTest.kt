package com.indagium.ui.holiday

import androidx.compose.ui.graphics.toPixelMap
import com.indagium.ui.holiday.ready.ReadyTheme
import org.junit.Test
import kotlin.test.assertTrue

class ReadyVisualTest {
    @Test fun computerGlowRemainsTranslucent() {
        val pixels = ReadyTheme.pictureFrame(0f, true).toPixelMap()
        val glow = pixels[10, 120]
        assertTrue(glow.alpha < .7f, "the monitor glow must not become an opaque black oval")
    }
}

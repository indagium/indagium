package com.indagium.ui.holiday

import androidx.compose.ui.graphics.Color
import com.indagium.model.HolidayMode
import com.indagium.model.HolidayPack
import com.indagium.model.HolidaySettings
import com.indagium.ui.holiday.ready.ReadyTheme
import org.junit.Test
import java.time.LocalDateTime
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ReadyThemeTest {
    @Test fun selectionAndEffectsUseTheSeasonalFramework() {
        val settings = HolidaySettings(mode = HolidayMode.ALWAYS, pack = HolidayPack.READY_PROMPT)
        assertNull(activeHolidayTheme(settings.copy(mode = HolidayMode.AUTOMATIC), LocalDateTime.of(2026, 6, 1, 12, 0)))
        assertEquals(Color(0xFF2a2165), ReadyTheme.palette(true).bg)
        assertEquals(Color(0xFFece6d6), ReadyTheme.palette(false).bg)
        assertEquals(2, resolveHolidayEffects(settings, ReadyTheme).activeEffects.size)
        assertEquals(1, resolveHolidayEffects(settings.copy(effectToggles = mapOf("ready.scanlines" to false)), ReadyTheme).activeEffects.size)
    }
}

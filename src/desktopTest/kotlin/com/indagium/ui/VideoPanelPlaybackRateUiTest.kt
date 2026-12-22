package com.indagium.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.indagium.model.LogTab
import com.indagium.model.VideoAttachment
import com.indagium.model.VideoSource
import com.indagium.video.defaultVideoPlayerController
import org.junit.Rule
import org.junit.Test

/** The speed stepper shows the player's speed, also after the panel is rebuilt (Maximize, tab switch). */
class VideoPanelPlaybackRateUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theShownSpeedSurvivesRebuildingThePanel() {
        // Never started, so nothing is opened or decoded.
        val controller = defaultVideoPlayerController("/nonexistent/video.mp4")
        val attachment = VideoAttachment(VideoSource.LocalFile("/nonexistent/video.mp4"), "video.mp4")
        val tab = LogTab(id = "tab", filename = "app.log", logData = emptyList(), rmap = emptyMap(), attachedVideo = attachment)
        val state = AppState()
        state.tabs = listOf(tab)
        var shown by mutableStateOf(true)
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides LIGHT_THEME) {
                if (shown) VideoPanel(state, tab, attachment, controller, onDetach = {}, modifier = Modifier.size(600.dp, 500.dp))
            }
        }

        openOverflowMenu()
        rule.onNodeWithText("+").performClick()
        rule.onNodeWithText("+").performClick()
        rule.onNodeWithText("2x").assertIsDisplayed()

        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        rule.runOnIdle { shown = true }
        openOverflowMenu()

        rule.onNodeWithText("2x").assertIsDisplayed()
        controller.close()
    }

    private fun openOverflowMenu() {
        rule.onNodeWithContentDescription("Rotate, playback speed").performClick()
    }
}

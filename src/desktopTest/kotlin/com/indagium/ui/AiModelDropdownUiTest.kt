package com.indagium.ui

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import com.indagium.ai.LlmModel
import com.indagium.ai.ModelDiscoveryResult
import org.junit.Rule
import org.junit.Test

/** A long model list scrolls inside the popup and leaves the manual entry on screen. */
class AiModelDropdownUiTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun aLongModelListScrollsAndKeepsTheManualEntryReachable() {
        val models = (1..MODEL_COUNT).map { LlmModel("model-$it") }
        rule.setContent {
            CompositionLocalProvider(LocalTheme provides LIGHT_THEME) {
                AiModelDropdown(
                    model = "",
                    discovery = ModelDiscoveryResult.Available(models),
                    onDiscoverModels = {},
                    onPickModel = {},
                    modifier = Modifier.width(260.dp),
                )
            }
        }
        rule.onNodeWithText("Choose a model").performClick()

        rule.onNodeWithText("Use").assertIsDisplayed()
        rule.onNodeWithText("model-$MODEL_COUNT").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Use").assertIsDisplayed()
    }

    private companion object {
        const val MODEL_COUNT = 120
    }
}

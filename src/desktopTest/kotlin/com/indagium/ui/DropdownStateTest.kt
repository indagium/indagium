package com.indagium.ui

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DropdownStateTest {
    private var now = 1_000L
    private val state = DropdownState { now }

    @Test
    fun aClickThatComesWithADismissDoesNotReopenThePopup() {
        assertTrue(state.toggle())
        state.dismiss()

        now += 199
        assertFalse(state.toggle())
        assertFalse(state.open)

        now += 1
        assertTrue(state.toggle())
        assertTrue(state.open)
    }

    @Test
    fun theFieldAnswersAtOnceAfterAPick() {
        state.toggle()
        state.close()

        assertTrue(state.toggle())
        assertTrue(state.open)
    }
}

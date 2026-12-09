package com.indagium.debug

import com.indagium.capture.CaptureScript
import com.indagium.capture.ScriptCaptureConfiguration
import com.indagium.model.AppSettings
import com.indagium.testing.run.streamScriptFingerprints
import com.indagium.ui.ExternalActionDetails
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** A run-start card and the script fingerprints the run is bound to come from the same settings. */
class ApprovalScriptSnapshotTest {
    private fun settingsRunning(path: String) =
        AppSettings().copy(scriptCaptureConfigurations = listOf(ScriptCaptureConfiguration("logs", "Live logs", CaptureScript(path), "plain-text")))

    private fun card(path: String) =
        ExternalActionDetails(title = "Start", summary = "runs $path", fields = emptyList(), allowLabel = "Start run", declinedMessage = "no")

    @Test
    fun aScriptEditedWhileTheCardIsDescribedIsDescribedAgainAndBoundAsShown() = runBlocking {
        var settings = settingsRunning("/old.sh")
        var described = 0

        val result = describeWithStableScripts({ settings }) {
            described++
            // The first description reads the run from disk; the user saves a new script path meanwhile.
            if (described == 1) settings = settingsRunning("/new.sh")
            card(settings.scriptCaptureConfigurations.single().script.path)
        }

        val stable = assertNotNull(result)
        assertEquals(2, described)
        assertEquals("runs /new.sh", stable.details?.summary)
        assertEquals(streamScriptFingerprints(settingsRunning("/new.sh")), stable.fingerprints, "bound to the scripts the card showed")
    }

    @Test
    fun scriptsThatKeepChangingRefuseTheCall() = runBlocking {
        var settings = settingsRunning("/0.sh")
        var edits = 0
        val result = describeWithStableScripts({ settings }) {
            settings = settingsRunning("/${++edits}.sh")
            card(settings.scriptCaptureConfigurations.single().script.path)
        }
        assertNull(result)
    }
}

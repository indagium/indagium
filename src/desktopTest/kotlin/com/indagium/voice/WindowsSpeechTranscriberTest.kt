package com.indagium.voice

import org.junit.Assume.assumeTrue
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsSpeechTranscriberTest {
    @Test
    fun unavailableRecognizerUsesFriendlyLanguageSpecificMessage() {
        assertEquals(
            "Windows Speech has no installed offline recognizer for Ukrainian. " +
                "Choose Local Whisper, or install Basic or Enhanced speech recognition for a supported Windows language.",
            WindowsSpeechTranscriber.failureMessage("INDAGIUM_SPEECH_LANGUAGE_UNAVAILABLE", "uk-UA"),
        )
    }

    @Test
    fun scriptPicksARecognizerByLanguageAndWritesUtf8() {
        val script = WindowsSpeechTranscriber.POWERSHELL_SCRIPT

        assertTrue(WindowsSpeechTranscriber.SELECT_RECOGNIZER_FUNCTION in script)
        assertTrue("Select-IndagiumRecognizer \$installed \$env:INDAGIUM_SPEECH_LOCALE \$uiCulture" in script)
        assertTrue("[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding" in script)
        // Java does not escape double quotes in a Windows process argument, so PowerShell would never see them.
        assertFalse('"' in script)
    }

    // Runs the real selection function with stand-in recognizers; skipped where no PowerShell is installed.
    @Test
    fun recognizerSelectionPrefersTheExactCultureThenTheSameLanguage() {
        val shell = listOf("pwsh", "powershell").firstOrNull(::isRunnable)
        assumeTrue("PowerShell is not installed", shell != null)
        val cases = """
            |${'$'}installed = @('en-GB','en-US','de-AT','de-DE') | ForEach-Object { [pscustomobject]@{ Culture = [pscustomobject]@{ Name = ${'$'}_ } } }
            |foreach (${'$'}case in @(@('de','de-DE'), @('de','en-US'), @('en-US','en-GB'), @('en-NZ','en-GB'), @('fr','de-DE'))) {
            |    ${'$'}match = Select-IndagiumRecognizer ${'$'}installed ${'$'}case[0] ${'$'}case[1]
            |    if (${'$'}null -eq ${'$'}match) { 'none' } else { ${'$'}match.Culture.Name }
            |}
        """.trimMargin()
        val file = File.createTempFile("indagium-speech-select-", ".ps1")
        try {
            file.writeText(WindowsSpeechTranscriber.SELECT_RECOGNIZER_FUNCTION + cases)
            val process = ProcessBuilder(checkNotNull(shell), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", file.absolutePath)
                .redirectErrorStream(true)
                .start()
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "PowerShell did not finish")
            val output = process.inputStream.bufferedReader().readText().trim().lines().map(String::trim)

            assertEquals(listOf("de-DE", "de-AT", "en-US", "en-GB", "none"), output)
        } finally {
            file.delete()
        }
    }

    private fun isRunnable(shell: String): Boolean = runCatching {
        val process = ProcessBuilder(shell, "-NoProfile", "-NonInteractive", "-Command", "exit 0").start()
        process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)
}

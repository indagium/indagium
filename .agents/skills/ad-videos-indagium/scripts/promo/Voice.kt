package com.indagium.voice
import com.indagium.model.*
import kotlinx.coroutines.CoroutineScope
import java.io.File
/** Stand-in for the microphone: the app's real dictation UI, with a scripted transcript. */
object VoiceInputControllerFactory {
    @JvmStatic var line = ""
    fun create(settings: () -> VoiceInputSettings, modelsDirectory: File, scope: CoroutineScope): VoiceInputRuntime {
        val c = VoiceInputController(
            hasInstalledModel = { true },
            capture = object : VoiceCapture { override fun start(): VoiceCaptureStartResult = VoiceCaptureStartResult.Started(object : VoiceCaptureSession {
                override fun stop() = VoiceCaptureResult.Captured(VoiceAudio(byteArrayOf(0, 64))); override fun cancel() = Unit }) },
            transcriber = { _, _ -> Thread.sleep(500); VoiceTranscriptionResult.Success(VoiceTranscript(line)) }, scope = scope)
        return VoiceInputRuntime(c, VoiceModelInstaller(modelsDirectory), VoiceRecognitionEngine.APPLE_SPEECH)
    }
}

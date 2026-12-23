// The host-native parts of the app: the speech, Whisper and mirror bridges, the Windows capture job, and the scrcpy server check.
// Applied by build.gradle.kts, which sets the `by extra` values and wires these tasks into the build by name.

import java.security.MessageDigest

val generatedNativeResourcesDir: Provider<Directory> by extra
val javaToolchains = extensions.getByType<JavaToolchainService>()
val isMacHost = org.gradle.internal.os.OperatingSystem.current().isMacOsX
val isWindowsHost = org.gradle.internal.os.OperatingSystem.current().isWindows
val isLinuxHost = org.gradle.internal.os.OperatingSystem.current().isLinux
val scrcpyServerResource = layout.projectDirectory.file("src/desktopMain/resources/scrcpy/scrcpy-server-v4.1")
val scrcpyServerMetadata = layout.projectDirectory.file("src/desktopMain/resources/scrcpy/scrcpy-server.properties")

// The embedded mirror is deliberately offline-only: this exact, independently verified scrcpy
// server asset is packaged when present, but Gradle never downloads it. A source checkout with
// the asset removed remains buildable and the runtime reports an actionable message.
val validateScrcpyServerAsset by tasks.registering {
    inputs.file(scrcpyServerMetadata)
    doLast {
        if (!scrcpyServerResource.asFile.isFile) {
            logger.lifecycle("Embedded scrcpy mirror disabled: ${scrcpyServerResource.asFile} is absent")
            return@doLast
        }
        val expected = "deacb991ed2509715160ffdc7907e47b4160eb30d1566217e9047fd5b8850cae"
        val actual = MessageDigest.getInstance("SHA-256")
            .digest(scrcpyServerResource.asFile.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }
        check(actual == expected) {
            "Embedded scrcpy server checksum mismatch: expected $expected, got $actual"
        }
    }
}

// Apple Speech is called inside the JVM process through a very small Objective-C JNI bridge.
// Keeping it generated rather than committed as a binary makes the native code reviewable and
// lets macOS code-signing/notarization sign the exact dylib produced for the release.
val compileAppleSpeechNative by tasks.registering(Exec::class) {
    onlyIf { isMacHost }
    val output = generatedNativeResourcesDir.get().file("native/macos/libindagium_speech.dylib").asFile
    inputs.file("native/macos/indagium_speech.m")
    outputs.file(output)
    doFirst {
        output.parentFile.mkdirs()
        val javaHome = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().metadata.installationPath.asFile
        commandLine(
            "clang", "-dynamiclib", "-fobjc-arc", "-fblocks",
            "-I$javaHome/include", "-I$javaHome/include/darwin",
            "-framework", "Foundation", "-framework", "Speech", "-framework", "AVFoundation",
            "native/macos/indagium_speech.m", "-o", output.absolutePath,
        )
    }
}

// Mirror-only macOS acceleration is a deliberately small JNI dylib: VideoToolbox decodes H.264
// into CVPixelBuffers and Metal presents them in a JAWT SurfaceLayers-hosted CAMetalLayer. It is
// generated during packaging just like the existing Apple Speech bridge, so a signed app contains
// one reviewable, host-native binary and no JOGL/VLC/GStreamer runtime.
val compileMacMirrorNative by tasks.registering(Exec::class) {
    onlyIf { isMacHost }
    val output = generatedNativeResourcesDir.get().file("native/macos/libindagium_mirror.dylib").asFile
    inputs.file("native/macos/indagium_mirror.mm")
    outputs.file(output)
    doFirst {
        output.parentFile.mkdirs()
        val javaHome = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().metadata.installationPath.asFile
        commandLine(
            "clang++", "-dynamiclib", "-std=c++17", "-fobjc-arc",
            "-I$javaHome/include", "-I$javaHome/include/darwin",
            "-L$javaHome/lib", "-ljawt",
            "-framework", "Foundation", "-framework", "AppKit", "-framework", "QuartzCore",
            "-framework", "VideoToolbox", "-framework", "CoreMedia", "-framework", "CoreVideo", "-framework", "Metal",
            "native/macos/indagium_mirror.mm", "-o", output.absolutePath,
        )
    }
}

// Linux mirror decode stays in the FFmpeg version already bundled by JavaCPP. The JNI bridge does
// not link to FFmpeg; it imports AVVAAPIDeviceContext from the vendored public FFmpeg header (the
// struct is the same in 8.0.1 and 8.1.2), exports the VA surface as DRM PRIME, and presents it
// through EGL without a CPU pixel transfer.
val compileLinuxMirrorNative by tasks.registering(Exec::class) {
    onlyIf { isLinuxHost }
    val output = generatedNativeResourcesDir.get().file("native/linux/libindagium_mirror.so").asFile
    inputs.files("native/linux/indagium_mirror.cpp", "native/linux/include/libavutil/hwcontext_vaapi.h")
    outputs.file(output)
    doFirst {
        output.parentFile.mkdirs()
        val javaHome = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().metadata.installationPath.asFile
        commandLine(
            "c++", "-std=c++17", "-fPIC", "-shared",
            "-I${file("native/linux/include").absolutePath}",
            "-I$javaHome/include", "-I$javaHome/include/linux",
            "-L$javaHome/lib", "-L$javaHome/lib/server", "-Wl,-rpath,$javaHome/lib",
            "native/linux/indagium_mirror.cpp", "-o", output.absolutePath,
            "-ljawt", "-lEGL", "-lGLESv2", "-lX11", "-lva",
        )
    }
}

// The speech recognizer is a small app-owned JNI adapter around pinned whisper.cpp. FetchContent
// downloads and verifies the release source into build/native/whisper/_deps; no JNI/native binary
// is committed or fetched as a Maven runtime dependency. The release link statically includes
// Whisper and GGML so installers do not depend on a separately installed native runtime.
val whisperNativeBuildDir = layout.buildDirectory.dir("native/whisper")
val whisperSourceLicense = whisperNativeBuildDir.map { it.file("_deps/whispercpp-src/LICENSE") }
val whisperNativeResourceFile = when {
    isMacHost -> generatedNativeResourcesDir.get().file("native/macos/libindagium_whisper.dylib")
    isWindowsHost -> generatedNativeResourcesDir.get().file("native/windows/indagium_whisper.dll")
    isLinuxHost -> generatedNativeResourcesDir.get().file("native/linux/libindagium_whisper.so")
    else -> error("Local Whisper native bridge does not support this OS")
}
val java21Home = javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(21)) }
val configureWhisperNative by tasks.registering(Exec::class) {
    group = "build"
    description = "Configures the pinned whisper.cpp and app-owned JNI bridge for this host."
    inputs.file("native/whisper/CMakeLists.txt")
    inputs.file("native/whisper/indagium_whisper.cpp")
    inputs.file("scripts/configure-windows-whisper.cmd")
    outputs.file(whisperNativeBuildDir.map { it.file("CMakeCache.txt") })
    doFirst {
        val jdkPath = java21Home.get().metadata.installationPath.asFile.absolutePath
        if (isWindowsHost) {
            // Git Bash does not inherit Visual Studio's C++ toolchain environment on hosted
            // Windows runners. Configure through the same VsDevCmd bootstrap used by the
            // D3D11 mirror bridge, so CMake can discover the VS generator reliably.
            val script = file("scripts/configure-windows-whisper.cmd")
            val configureCommand = listOf(
                "call",
                "\"${script.absolutePath}\"",
                "\"$jdkPath\"",
                "\"${file("native/whisper").absolutePath}\"",
                "\"${whisperNativeBuildDir.get().asFile.absolutePath}\"",
                "\"${whisperNativeResourceFile.asFile.parentFile.absolutePath}\"",
            ).joinToString(" ")
            commandLine(
                "cmd.exe", "/d", "/c",
                configureCommand,
            )
        } else {
            commandLine(
                "cmake", "-S", file("native/whisper").absolutePath,
                "-B", whisperNativeBuildDir.get().asFile.absolutePath,
                "-DCMAKE_BUILD_TYPE=Release",
                "-DCMAKE_POSITION_INDEPENDENT_CODE=ON",
                "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY=${whisperNativeResourceFile.asFile.parentFile.absolutePath}",
                "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY=${whisperNativeResourceFile.asFile.parentFile.absolutePath}",
                "-DCMAKE_LIBRARY_OUTPUT_DIRECTORY_RELEASE=${whisperNativeResourceFile.asFile.parentFile.absolutePath}",
                "-DCMAKE_RUNTIME_OUTPUT_DIRECTORY_RELEASE=${whisperNativeResourceFile.asFile.parentFile.absolutePath}",
                "-DJAVA_HOME=$jdkPath",
                "-G", "Unix Makefiles",
            )
        }
    }
}
val compileWhisperNative by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds the app-owned local Whisper bridge and statically linked whisper.cpp."
    dependsOn(configureWhisperNative)
    inputs.file("native/whisper/CMakeLists.txt")
    inputs.file("native/whisper/indagium_whisper.cpp")
    outputs.file(whisperNativeResourceFile)
    doFirst { whisperNativeResourceFile.asFile.parentFile.mkdirs() }
    commandLine(
        "cmake", "--build", whisperNativeBuildDir.get().asFile.absolutePath,
        "--config", "Release", "--target", "indagium_whisper", "--parallel",
    )
}

// Windows uses the bundled FFmpeg D3D11VA decoder and a small D3D11 video-processor swapchain
// presenter. The Visual Studio C++ tools and Windows SDK on windows-latest provide the headers and
// import libraries; no native runtime dependency is added to the MSI.
val compileWindowsMirrorNative by tasks.registering(Exec::class) {
    onlyIf { isWindowsHost }
    val output = generatedNativeResourcesDir.get().file("native/windows/indagium_mirror.dll").asFile
    inputs.files("native/windows/indagium_mirror.cpp", "scripts/compile-windows-mirror.cmd")
    outputs.file(output)
    doFirst {
        val javaHome = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().metadata.installationPath.asFile
        val script = file("scripts/compile-windows-mirror.cmd")
        val source = file("native/windows/indagium_mirror.cpp")
        commandLine(
            "cmd.exe", "/d", "/c",
            "call \"${script.absolutePath}\" \"${javaHome.absolutePath}\" \"${source.absolutePath}\" \"${output.absolutePath}\"",
        )
    }
}

val compileWindowsCaptureJob by tasks.registering(Exec::class) {
    onlyIf { isWindowsHost }
    val script = file("scripts/compile-windows-capture-job.cmd")
    val source = file("native/windows/indagium_capture_job.cpp")
    val output = generatedNativeResourcesDir.get().file("native/windows/indagium_capture_job.exe").asFile
    inputs.files(script, source)
    outputs.file(output)
    doFirst {
        commandLine(
            "cmd.exe", "/d", "/c",
            "call \"${script.absolutePath}\" \"${source.absolutePath}\" \"${output.absolutePath}\"",
        )
    }
}

// Focused host-native checks for the custom Annex-B parser and VideoToolbox session lifecycle.
// These exercise the exact implementation compiled into the packaged dylib, including parameter
// set reconfiguration and teardown, rather than a Kotlin model of that code.
val macMirrorNativeTestExecutable = layout.buildDirectory.file("native-tests/indagium_mirror_native_test")
val compileMacMirrorNativeTests by tasks.registering(Exec::class) {
    onlyIf { isMacHost }
    inputs.file("native/macos/indagium_mirror.mm")
    inputs.file("native/macos/indagium_mirror_native_test.mm")
    outputs.file(macMirrorNativeTestExecutable)
    doFirst {
        val output = macMirrorNativeTestExecutable.get().asFile
        output.parentFile.mkdirs()
        val javaHome = javaToolchains.launcherFor {
            languageVersion.set(JavaLanguageVersion.of(21))
        }.get().metadata.installationPath.asFile
        commandLine(
            "clang++", "-std=c++17", "-fobjc-arc", "-fblocks",
            "-I$javaHome/include", "-I$javaHome/include/darwin",
            "-L$javaHome/lib", "-L$javaHome/lib/server",
            "-Wl,-rpath,$javaHome/lib", "-Wl,-rpath,$javaHome/lib/server", "-ljawt", "-ljvm",
            "-framework", "Foundation", "-framework", "AppKit", "-framework", "QuartzCore",
            "-framework", "VideoToolbox", "-framework", "CoreMedia", "-framework", "CoreVideo",
            "-framework", "Metal",
            "native/macos/indagium_mirror_native_test.mm", "-o", output.absolutePath,
        )
    }
}

tasks.register<Exec>("testMacMirrorNative") {
    group = "verification"
    description = "Runs focused macOS native mirror parser, VideoToolbox reconfiguration, and teardown checks."
    onlyIf { isMacHost }
    dependsOn(compileMacMirrorNativeTests)
    commandLine(macMirrorNativeTestExecutable.get().asFile.absolutePath)
}

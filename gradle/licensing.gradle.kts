// The licence documents, the third-party inventories and their checks, the source archives, and the build info that names the licence.
// Applied by build.gradle.kts after gradle/native.gradle.kts, which sets the `by extra` values and wires these tasks in by name.

import java.security.MessageDigest
import java.util.zip.ZipFile

val appVersion: String by extra
val appAuthor: String by extra
val ffmpegVersion: String by extra
val javacvVersion: String by extra
val javacppVersion: String by extra
val bytedecoPlatform: String by extra
val zstdJniPlatform: String by extra
val mediaPlatform: String by extra
val pythonExecutable: String by extra
val distributionLicenseKind: String by extra
val distributionImageRoot: Provider<Directory> by extra
val generatedBuildInfoDir: Provider<Directory> by extra
val generatedLicenseResourcesDir: Provider<Directory> by extra

val licenseDocument = if (distributionLicenseKind == "eula") "EULA.md" else "LICENSE"
val licenseDocumentVersion = if (distributionLicenseKind == "eula") "1.0.0" else "2026-07-19"
val licenseTitle = if (distributionLicenseKind == "eula") "Indagium End User License Agreement" else "Indagium Source License Agreement"
val licenseBody = file(licenseDocument).readText().replace("\r\n", "\n").trimEnd() +
    if (distributionLicenseKind == "polyform") "\n\n---\n\n" + file("NOTICE").readText().replace("\r\n", "\n").trimEnd() else ""
val licenseDocumentDigest = MessageDigest.getInstance("SHA-256").digest(licenseBody.toByteArray(Charsets.UTF_8))
    .joinToString("") { "%02x".format(it) }
val licenseVersion = "$distributionLicenseKind-$licenseDocumentVersion:$licenseDocumentDigest"
val renderedLicenseAgreement = "# $licenseTitle\n\nTerms version: $licenseVersion\n\n---\n\n$licenseBody\n"
val mediaLegalDirectory = file("licenses/third-party")
val mediaSourceScript = file("scripts/prepare_media_sources.py")
val mediaLicenseInventory = file("licenses/third-party/media-components.json")
val applicationLegalDirectory = file("licenses/application")
val applicationLicenseInventory = file("licenses/application/application-components.json")
val mediaSourceLock = file("licenses/third-party/media-source-lock.json")
val whisperSourceLicense = layout.buildDirectory.file("native/whisper/_deps/whispercpp-src/LICENSE")

val generateBuildInfo by tasks.registering {
    inputs.property("appVersion", appVersion)
    inputs.files(fileTree("docs/releases") { include("*.md") })
    inputs.property("appAuthor", appAuthor)
    inputs.property("licenseVersion", licenseVersion)
    inputs.property("licenseKind", distributionLicenseKind)
    outputs.dir(generatedBuildInfoDir)
    doLast {
        val releaseVersions = file("docs/releases").listFiles().orEmpty().mapNotNull { file ->
            file.name.removeSuffix(".md").takeIf { file.extension == "md" && it.matches(Regex("[0-9]+(\\.[0-9]+)*")) }
        }.plus(appVersion).distinct().sorted().joinToString(",")
        val outputFile = generatedBuildInfoDir.get().file("com/indagium/generated/BuildInfo.kt").asFile
        outputFile.parentFile.mkdirs()
        outputFile.writeText(
            """
            package com.indagium.generated

            object BuildInfo {
                const val APP_VERSION: String = "$appVersion"
                const val RELEASE_VERSIONS: String = "$releaseVersions"
                const val APP_AUTHOR: String = "$appAuthor"
                const val LICENSE_VERSION: String = "$licenseVersion"
                const val LICENSE_KIND: String = "$distributionLicenseKind"
                const val LICENSE_TITLE: String = "$licenseTitle"
                const val LICENSE_DOCUMENT_VERSION: String = "$licenseDocumentVersion"
                const val LICENSE_AGREEMENT_SHA256: String = "${MessageDigest.getInstance("SHA-256").digest(renderedLicenseAgreement.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }}"
            }
            """.trimIndent() + "\n"
        )
    }
}

val validateMediaLicenseInventory by tasks.registering(Exec::class) {
    group = "verification"
    description = "Validates the pinned media licence inventory, source closure, and native build evidence offline."
    inputs.files(mediaSourceScript, mediaLicenseInventory, mediaSourceLock)
    inputs.dir(mediaLegalDirectory)
    commandLine(
        pythonExecutable, mediaSourceScript.absolutePath,
        "--app-version", appVersion,
        "--ffmpeg-version", ffmpegVersion,
        "--javacv-version", javacvVersion,
        "--javacpp-version", javacppVersion,
        "--zstd-jni-version", "1.6.0-2",
        "--inventory-only",
    )
}

val prepareMediaSources by tasks.registering(Exec::class) {
    group = "distribution"
    description = "Builds the SHA-256-verified native media source archive and manifest under build/."
    dependsOn(validateMediaLicenseInventory)
    inputs.files(mediaSourceScript, mediaLicenseInventory, mediaSourceLock, "NOTICE", "THIRD_PARTY_NOTICES.md")
    inputs.dir(mediaLegalDirectory)
    // Always re-check the ignored source cache. Otherwise Gradle can reuse an earlier archive
    // without noticing a changed or corrupt cached source input.
    outputs.upToDateWhen { false }
    outputs.files(
        layout.buildDirectory.file("Indagium-$appVersion-media-sources.tar.gz"),
        layout.buildDirectory.file("Indagium-$appVersion-media-sources.tar.gz.sha256"),
        layout.buildDirectory.file("Indagium-$appVersion-media-sources.tar.gz.manifest.json"),
    )
    commandLine(
        pythonExecutable, mediaSourceScript.absolutePath,
        "--app-version", appVersion,
        "--ffmpeg-version", ffmpegVersion,
        "--javacv-version", javacvVersion,
        "--javacpp-version", javacppVersion,
        "--zstd-jni-version", "1.6.0-2",
        "--fetch-missing",
    )
}

val validateApplicationSourceInventory by tasks.registering(Exec::class) {
    group = "verification"
    inputs.files("scripts/prepare_application_sources.py", "licenses/application/application-source-lock.json", applicationLicenseInventory, "gradle.lockfile")
    commandLine(pythonExecutable, "scripts/prepare_application_sources.py", "--inventory-only")
}

tasks.register<Exec>("prepareApplicationSources") {
    group = "distribution"
    description = "Builds the pinned Java-library and complete JVM source/build-material archive."
    dependsOn(validateApplicationSourceInventory)
    outputs.upToDateWhen { false }
    commandLine(pythonExecutable, "scripts/prepare_application_sources.py", "--app-version", appVersion, "--fetch-missing")
}

val testDistributionLicensing by tasks.registering(Exec::class) {
    group = "verification"
    commandLine(pythonExecutable, "-m", "unittest", "discover", "-s", "scripts", "-p", "test_distribution_licensing.py")
}

val testDebMetadataPatch by tasks.registering(Exec::class) {
    group = "verification"
    description = "Tests the fixes packageDeb makes to jpackage's .desktop entry, MIME file and postinst script."
    commandLine(pythonExecutable, file("scripts/test_patch_deb_metadata.py").absolutePath)
}

val validateMediaRuntimeArtifacts by tasks.registering(Exec::class) {
    group = "verification"
    description = "Checks the resolved FFmpeg and zstd-jni classifier JARs against the inspected native artifacts."
    dependsOn(validateMediaLicenseInventory)
    inputs.files(mediaSourceScript, mediaLicenseInventory, mediaSourceLock)
    inputs.dir(mediaLegalDirectory)
    doFirst {
        val runtimeJars = configurations.getByName("desktopRuntimeClasspath").files
        val ffmpegPrefix = "ffmpeg-$ffmpegVersion-$bytedecoPlatform"
        val zstdPrefix = "zstd-jni-1.6.0-2-$zstdJniPlatform"
        val ffmpegJar = runtimeJars.singleOrNull { it.name.startsWith(ffmpegPrefix) }
            ?: error("Could not resolve exactly one FFmpeg classifier JAR for $bytedecoPlatform")
        val zstdJar = runtimeJars.singleOrNull { it.name.startsWith(zstdPrefix) }
            ?: error("Could not resolve exactly one zstd-jni classifier JAR for $zstdJniPlatform")
        commandLine(
            pythonExecutable, mediaSourceScript.absolutePath,
            "--app-version", appVersion,
            "--ffmpeg-version", ffmpegVersion,
            "--javacv-version", javacvVersion,
            "--javacpp-version", javacppVersion,
            "--zstd-jni-version", "1.6.0-2",
            "--validate-runtime-artifacts",
            "--platform", mediaPlatform,
            "--ffmpeg-jar", ffmpegJar.absolutePath,
            "--zstd-jar", zstdJar.absolutePath,
        )
    }
}

val validatePackagedMediaResources by tasks.registering(Exec::class) {
    group = "verification"
    description = "Checks the staged app image contains the inspected native classifiers and all pinned legal resources."
    inputs.files(mediaSourceScript, mediaLicenseInventory, mediaSourceLock)
    inputs.dir(mediaLegalDirectory)
    doFirst {
        val arguments = mutableListOf(
            pythonExecutable, mediaSourceScript.absolutePath,
            "--app-version", appVersion,
            "--ffmpeg-version", ffmpegVersion,
            "--javacv-version", javacvVersion,
            "--javacpp-version", javacppVersion,
            "--zstd-jni-version", "1.6.0-2",
            "--validate-package",
            "--platform", mediaPlatform,
            "--package-root", distributionImageRoot.get().asFile.absolutePath,
            "--license-kind", distributionLicenseKind,
        )
        if (mediaPlatform == "macos-arm64") {
            val runtimeJars = configurations.getByName("desktopRuntimeClasspath").files
            val ffmpegPrefix = "ffmpeg-$ffmpegVersion-$bytedecoPlatform"
            val zstdPrefix = "zstd-jni-1.6.0-2-$zstdJniPlatform"
            val ffmpegJar = runtimeJars.singleOrNull { it.name.startsWith(ffmpegPrefix) }
                ?: error("Could not resolve exactly one original FFmpeg classifier JAR for $bytedecoPlatform")
            val zstdJar = runtimeJars.singleOrNull { it.name.startsWith(zstdPrefix) }
                ?: error("Could not resolve exactly one original zstd-jni classifier JAR for $zstdJniPlatform")
            arguments += listOf("--ffmpeg-jar", ffmpegJar.absolutePath, "--zstd-jar", zstdJar.absolutePath)
        }
        commandLine(arguments)
    }
}

val testMediaSourceGenerator by tasks.registering(Exec::class) {
    group = "verification"
    description = "Runs fail-closed tests for missing, corrupt, or unsupported media-source inputs."
    inputs.files(mediaSourceScript, "scripts/test_prepare_media_sources.py", mediaLicenseInventory, mediaSourceLock)
    commandLine(pythonExecutable, file("scripts/test_prepare_media_sources.py").absolutePath)
}

// Every module that ships on the runtime classpath must be attributed in the application inventory
// (or, for the media closure, in media-components.json). A new or renamed dependency fails here
// until its licence has been reviewed, instead of silently shipping without its notices.
val validateApplicationLicenseInventory by tasks.registering {
    group = "verification"
    description = "Checks every runtime-classpath module is covered by licenses/application/application-components.json."
    val runtimeClasspath = configurations.named("desktopRuntimeClasspath")
    inputs.dir(applicationLegalDirectory)
    doLast {
        val inventory = groovy.json.JsonSlurper().parse(applicationLicenseInventory) as Map<*, *>
        val components = (inventory["components"] as List<*>).map { it as Map<*, *> }
        val graphicsProvenance = groovy.json.JsonSlurper().parse(file("licenses/application/graphics-notice-provenance.json")) as Map<*, *>
        (graphicsProvenance["packagedTextHashes"] as Map<*, *>).forEach { (path, expected) ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file("licenses/$path").readBytes()).joinToString("") { "%02x".format(it) }
            check(digest == expected) { "Pinned native graphics/support notice changed: $path" }
        }
        val missingTexts = components.flatMap { component ->
            // Paths are resource paths under licenses/: third-party/ and application/ are copied
            // from the repository's licenses/ tree, anything else is a checked-in resource.
            (component["licenseFiles"] as List<*>).map { it as String }.filterNot { relative ->
                val source = if (relative.startsWith("third-party/") || relative.startsWith("application/")) {
                    file("licenses/$relative")
                } else {
                    file("src/desktopMain/resources/licenses/$relative")
                }
                source.isFile
            }.map { "${component["id"]}: $it" }
        }
        check(missingTexts.isEmpty()) { "Licence texts referenced by the application inventory are missing: $missingTexts" }
        val patterns = components.flatMap { component ->
            (component["modules"] as List<*>).map { it as String }.map { pattern ->
                Regex(pattern.split("*").joinToString(".*") { Regex.escape(it) })
            }
        }
        val modules = runtimeClasspath.get().incoming.resolutionResult.allComponents
            .filter { it.id is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
            .mapNotNull { it.moduleVersion }
            .map { "${it.group}:${it.name}" }
            .toSortedSet()
        val uncovered = modules.filter { module -> patterns.none { it.matches(module) } }
        check(uncovered.isEmpty()) {
            "Runtime modules without a licence entry in licenses/application/application-components.json " +
                "(review each licence, add its notices, then list it): $uncovered"
        }
        val sourceLock = groovy.json.JsonSlurper().parse(file("licenses/application/application-source-lock.json")) as Map<*, *>
        val reviewed = groovy.json.JsonSlurper().parse(file("licenses/application/reviewed-runtime-modules.json")) as Map<*, *>
        val reviewedModules = (reviewed["modules"] as List<*>).map { it.toString() }.toSet()
        val sourceEvidence = (sourceLock["sourceArchives"] as List<*>).map { it as Map<*, *> }
            .filter { it["kind"] == "binary-evidence" }.associateBy { it["coordinate"].toString() }
        val artifacts = runtimeClasspath.get().resolvedConfiguration.resolvedArtifacts.map { artifact ->
            check(artifact.moduleVersion.id.toString() in reviewedModules) {
                "Runtime artifact ${artifact.moduleVersion.id} requires a licence review in reviewed-runtime-modules.json"
            }
            val module = "${artifact.moduleVersion.id.group}:${artifact.name}"
            val matched = components.filter { component ->
                (component["modules"] as List<*>).any { pattern ->
                    Regex((pattern as String).split("*").joinToString(".*") { Regex.escape(it) }).matches(module)
                }
            }
            val notices = ZipFile(artifact.file).use { jar ->
                jar.entries().asSequence().map { it.name }.filter {
                    it.substringAfterLast('/').contains(Regex("(?i)license|licence|notice|copying|copyright|readme"))
                }.sorted().toList()
            }
            val checksum = MessageDigest.getInstance("SHA-256").digest(artifact.file.readBytes()).joinToString("") { "%02x".format(it) }
            sourceEvidence[artifact.moduleVersion.id.toString()]?.let { evidence ->
                check(checksum == evidence["sha256"]) { "Resolved ${artifact.file.name} differs from its application source evidence" }
            }
            mapOf(
                "coordinate" to artifact.moduleVersion.id.toString(), "file" to artifact.file.name,
                "sha256" to checksum,
                "componentIds" to matched.map { it["id"] }, "licenseExpressions" to matched.map { it["licenseExpression"] },
                "embeddedNoticePaths" to notices,
            )
        }.sortedBy { it["file"].toString() }
        val report = layout.buildDirectory.file("reports/licenses/runtime-artifacts-$mediaPlatform.json").get().asFile
        report.parentFile.mkdirs()
        report.writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(artifacts)) + "\n")
    }
}

// Keep the in-app agreement derived from the repository's canonical legal documents. This avoids
// displaying one set of terms in packaged builds while publishing different terms at the project root.
val generateLicenseResources by tasks.registering {
    val licenseDocuments = listOf(licenseDocument, "NOTICE")
    inputs.files(licenseDocuments.map(::file))
    inputs.file("THIRD_PARTY_NOTICES.md")
    inputs.file(whisperSourceLicense)
    inputs.dir(mediaLegalDirectory)
    inputs.dir(applicationLegalDirectory)
    inputs.property("licenseKind", distributionLicenseKind)
    inputs.property("licenseVersion", licenseVersion)
    outputs.dir(generatedLicenseResourcesDir)
    dependsOn("configureWhisperNative")
    dependsOn(validateMediaLicenseInventory)
    dependsOn(validateApplicationLicenseInventory)
    dependsOn(validateApplicationSourceInventory)
    doLast {
        val licenseDirectory = generatedLicenseResourcesDir.get().dir("licenses").asFile
        // Remove stale documents when switching between source and official distribution modes.
        licenseDirectory.deleteRecursively()
        licenseDirectory.mkdirs()
        val outputFile = File(licenseDirectory, "indagium-license-agreement.md")
        outputFile.writeText(renderedLicenseAgreement, Charsets.UTF_8)
        File(licenseDirectory, "indagium-license-agreement.txt").writeText(renderedLicenseAgreement, Charsets.UTF_8)
        file(licenseDocument).copyTo(File(licenseDirectory, licenseDocument), overwrite = true)
        val metadata = mapOf(
            "schemaVersion" to 1, "kind" to distributionLicenseKind, "document" to licenseDocument,
            "documentVersion" to licenseDocumentVersion, "documentSha256" to licenseDocumentDigest,
            "identity" to licenseVersion,
            "agreementSha256" to MessageDigest.getInstance("SHA-256").digest(outputFile.readBytes()).joinToString("") { "%02x".format(it) },
        )
        File(licenseDirectory, "distribution-license.json").writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(metadata)) + "\n")
        val releaseUrl = "https://github.com/indagium/indagium/releases"
        val sourceAcquisition = mapOf(
            "schemaVersion" to 1, "applicationVersion" to appVersion,
            "releaseUrl" to "$releaseUrl/tag/v$appVersion",
            "archives" to listOf("media", "application").map { kind ->
                val name = "Indagium-$appVersion-$kind-sources.tar.gz"
                val url = "$releaseUrl/download/v$appVersion/$name"
                mapOf("name" to name, "url" to url, "checksumUrl" to "$url.sha256", "manifestUrl" to "$url.manifest.json")
            },
        )
        File(licenseDirectory, "source-acquisition.json").writeText(groovy.json.JsonOutput.prettyPrint(groovy.json.JsonOutput.toJson(sourceAcquisition)) + "\n")
        whisperSourceLicense.get().asFile.copyTo(File(licenseDirectory, "whisper.cpp-LICENSE.txt"), overwrite = true)
        file("THIRD_PARTY_NOTICES.md").copyTo(File(licenseDirectory, "THIRD_PARTY_NOTICES.md"), overwrite = true)
        file("NOTICE").copyTo(File(licenseDirectory, "NOTICE"), overwrite = true)
        val thirdPartyDestination = File(licenseDirectory, "third-party")
        thirdPartyDestination.deleteRecursively()
        mediaLegalDirectory.copyRecursively(thirdPartyDestination, overwrite = true)
        val applicationDestination = File(licenseDirectory, "application")
        applicationDestination.deleteRecursively()
        applicationLegalDirectory.copyRecursively(applicationDestination, overwrite = true)
    }
}

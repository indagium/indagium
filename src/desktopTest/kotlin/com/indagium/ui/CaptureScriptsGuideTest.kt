package com.indagium.ui

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A fence's raw info string and code, found by plain line scanning, to check the parser-based extraction against. */
internal data class ScannedFence(val info: String, val code: String)

internal fun scanFences(markdown: String): List<ScannedFence> {
    val fences = mutableListOf<ScannedFence>()
    var info: String? = null
    val body = mutableListOf<String>()
    for (line in markdown.lines()) {
        if (info == null && line.startsWith("```")) {
            info = line.removePrefix("```").trim()
            body.clear()
        } else if (info != null && line.trim() == "```") {
            fences += ScannedFence(info, body.joinToString("\n"))
            info = null
        } else if (info != null) {
            body += line
        }
    }
    return fences
}

internal fun parsedFences(markdown: String): List<GuideCodeFence> {
    val tree = MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(markdown)
    val found = mutableListOf<GuideCodeFence>()

    fun walk(node: ASTNode) {
        if (node.type == MarkdownElementTypes.CODE_FENCE) guideCodeFence(markdown, node)?.let(found::add)
        node.children.forEach(::walk)
    }
    walk(tree)
    return found
}

class CaptureScriptsGuideTest {
    @get:Rule val folder = TemporaryFolder()

    private fun page(page: CaptureGuidePage) = requireNotNull(loadCaptureGuidePage(page)) { "${page.resource} is missing" }

    private val isWindows = System.getProperty("os.name").orEmpty().contains("windows", ignoreCase = true)

    @Test
    fun everyPageLoadsAndStartsWithAHeading() {
        CaptureGuidePage.entries.forEach { entry ->
            val text = page(entry)
            assertTrue(text.isNotBlank(), "${entry.name} is blank")
            assertTrue(text.startsWith("# "), "${entry.name} must start with a # heading")
        }
        assertEquals(
            listOf("Overview", "Log sources", "Video scripts", "Control scripts", "Troubleshooting"),
            CaptureGuidePage.entries.map { it.title },
        )
    }

    @Test
    fun aMissingResourceLoadsAsNull() {
        assertNull(loadCaptureGuidePage(CaptureGuidePage.OVERVIEW) { null })
    }

    @Test
    fun fenceInfoSplitsLanguageAndAcceptsOnlySafeFileNames() {
        assertEquals(GuideFence(null, null), parseGuideFenceInfo(""))
        assertEquals(GuideFence(null, null), parseGuideFenceInfo("   "))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh"))
        assertEquals(GuideFence("sh", "follow-file.sh"), parseGuideFenceInfo("sh follow-file.sh"))
        assertEquals(GuideFence("python", "serial-log.py"), parseGuideFenceInfo("  python   serial-log.py  "))
        assertEquals(GuideFence("sh", "control_v2.template"), parseGuideFenceInfo("sh control_v2.template"))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh ../x"))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh a/b.sh"))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh my file.sh"))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh ${"a".repeat(65)}"))
        assertEquals(GuideFence("sh", "a".repeat(64)), parseGuideFenceInfo("sh ${"a".repeat(64)}"))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh .."))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh ."))
        assertEquals(GuideFence("sh", null), parseGuideFenceInfo("sh C:\\x.sh"))
    }

    @Test
    fun theCodeTheDialogCopiesIsExactlyWhatIsBetweenTheFences() {
        CaptureGuidePage.entries.forEach { entry ->
            val text = page(entry)
            val scanned = scanFences(text)
            val parsed = parsedFences(text)
            assertEquals(scanned.size, parsed.size, "${entry.name}: fence count")
            scanned.zip(parsed).forEach { (expected, actual) ->
                assertEquals(expected.code, actual.code, "${entry.name}: code of the '${expected.info}' fence")
                assertEquals(parseGuideFenceInfo(expected.info), actual.info, "${entry.name}: info of '${expected.info}'")
            }
        }
    }

    @Test
    fun everyFenceHasAKnownLanguageAndEveryNamedFenceAScriptLanguage() {
        val scripts = setOf("sh", "python", "powershell")
        val named = mutableListOf<String>()
        CaptureGuidePage.entries.forEach { entry ->
            parsedFences(page(entry)).forEach { fence ->
                assertTrue(fence.info.language in scripts + "json", "${entry.name}: unknown language ${fence.info.language}")
                if (fence.info.fileName != null) {
                    assertTrue(fence.info.language in scripts, "${entry.name}: ${fence.info.fileName} has language ${fence.info.language}")
                    named += fence.info.fileName
                }
            }
        }
        assertTrue(named.isNotEmpty())
        assertEquals(named.size, named.toSet().size, "file names must be unique across the guide: $named")
    }

    @Test
    fun everyNamedShellExampleIsValidShellSyntax() {
        assumeTrue(!isWindows && File("/bin/sh").canExecute())
        val checked = checkNamed("sh") { file -> ProcessBuilder("/bin/sh", "-n", file.path) }
        assertTrue(checked > 0)
    }

    @Test
    fun everyNamedPythonExampleCompiles() {
        assumeTrue(!isWindows && toolExists("python3"))
        val checked = checkNamed("python") { file -> ProcessBuilder("python3", "-I", "-m", "py_compile", file.path) }
        assertTrue(checked > 0)
    }

    private fun checkNamed(language: String, command: (File) -> ProcessBuilder): Int {
        var checked = 0
        CaptureGuidePage.entries.forEach { entry ->
            parsedFences(page(entry)).filter { it.info.language == language && it.info.fileName != null }.forEach { fence ->
                val file = File(folder.newFolder(), fence.info.fileName!!).apply { writeText(fence.code + "\n") }
                val process = command(file).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().readText()
                assertTrue(process.waitFor(30, TimeUnit.SECONDS), "${file.name} check timed out")
                assertEquals(0, process.exitValue(), "${entry.name}: ${file.name} does not pass the syntax check:\n$output")
                checked++
            }
        }
        return checked
    }

    private fun toolExists(name: String): Boolean = System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .any { File(it, name).canExecute() }

    @Test
    fun noPageLinksToAPageThatDoesNotExist() {
        val known = CaptureGuidePage.entries.map { it.resource.substringAfterLast('/') }.toSet()
        val link = Regex("""\]\(([^)\s]+)\)""")
        CaptureGuidePage.entries.forEach { entry ->
            link.findAll(page(entry)).map { it.groupValues[1] }.filter { it.endsWith(".md") }.forEach { target ->
                assertTrue(target.substringAfterLast('/') in known, "${entry.name} links to a missing page: $target")
            }
        }
    }

    @Test
    fun saveWritesUtf8WithUnixLineEndsAndOneFinalNewline() {
        val target = folder.newFile("script.sh")
        assertTrue(saveGuideScript(target, "#!/bin/sh\r\necho 'é ü'\r\n", isWindows = false).isSuccess)
        assertEquals("#!/bin/sh\necho 'é ü'\n", String(Files.readAllBytes(target.toPath()), Charsets.UTF_8))
        assertTrue(saveGuideScript(target, "one\ntwo", isWindows = false).isSuccess)
        assertEquals("one\ntwo\n", target.readText())
    }

    @Test
    fun saveMakesShellPythonAndExtensionlessFilesExecutableButNeverWorldWritable() {
        assumeTrue(!isWindows)
        listOf("a.sh", "b.py", "c", "D.SH").forEach { name ->
            val target = File(folder.root, name)
            assertTrue(saveGuideScript(target, "x", isWindows = false).isSuccess)
            assertTrue(target.canExecute(), "$name should be executable")
            val permissions = Files.getPosixFilePermissions(target.toPath())
            assertTrue(PosixFilePermission.OTHERS_EXECUTE in permissions && PosixFilePermission.OWNER_EXECUTE in permissions, "$name: $permissions")
            assertFalse(PosixFilePermission.OTHERS_WRITE in permissions || PosixFilePermission.GROUP_WRITE in permissions, "$name: $permissions")
        }
        listOf("e.ps1", "f.json", "g.txt").forEach { name ->
            val target = File(folder.root, name)
            assertTrue(saveGuideScript(target, "x", isWindows = false).isSuccess)
            assertFalse(target.canExecute(), "$name should not be executable")
        }
    }

    @Test
    fun saveOnWindowsLeavesPermissionsAlone() {
        val target = folder.newFile("script.sh")
        target.setExecutable(false, false)
        assertTrue(saveGuideScript(target, "x", isWindows = true).isSuccess)
        assertEquals("x\n", target.readText())
        assumeTrue(!isWindows)
        assertFalse(target.canExecute())
    }

    @Test
    fun saveReportsAFailureInsteadOfThrowing() {
        val result = saveGuideScript(File(folder.root, "missing-folder/script.sh"), "x")
        assertTrue(result.isFailure)
        assertNotNull(result.exceptionOrNull())
    }
}

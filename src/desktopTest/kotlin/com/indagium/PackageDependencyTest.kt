package com.indagium

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Package dependency edges that were removed and must not come back. Reads imports and qualified names, not comments. */
class PackageDependencyTest {
    @Test
    fun noForbiddenPackageEdges() {
        val root = File("src/desktopMain/kotlin/com/indagium")
        assertTrue(root.isDirectory, "run from the project directory: ${root.absolutePath}")
        val violations = root.walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            val path = file.relativeTo(root).invariantSeparatorsPath
            val from = path.substringBefore('/').removeSuffix(".kt")
            code(file.readText()).lines().flatMapIndexed { line, text ->
                val compose = if (from == "capture") COMPOSE_UI.findAll(text).map { it.value } else emptySequence()
                (REFERENCE.findAll(text).map { it.groupValues[1] }.filter { forbidden(from, it) } + compose)
                    .map { to -> "$path:${line + 1}: $from must not depend on $to" }.toList()
            }
        }.toList()
        assertEquals(emptyList(), violations, violations.joinToString("\n"))
    }

    private fun forbidden(from: String, to: String): Boolean = from != to && when {
        to == "ui" -> from !in setOf("ui", "debug", "Main")
        from == "process" -> to != "utils"
        from == "codec" -> to !in setOf("model", "utils")
        from == "security" -> to == "testing" || to == "ai"
        from == "utils" -> to == "debug"
        else -> to == "debug" && from in setOf("capture", "video", "source", "cases", "diagram3", "singleinstance")
    }

    /** [source] with comments blanked. Strings are matched first, so "//" inside one does not start a comment. */
    private fun code(source: String): String = STRING_OR_COMMENT.replace(source) { match ->
        if (match.value.startsWith("/")) match.value.filter { it == '\n' } else match.value
    }

    private companion object {
        val REFERENCE = Regex("""\bcom\.indagium\.([a-z0-9]+)\.""")
        val COMPOSE_UI = Regex("""\bandroidx\.compose\.ui\.(awt|geometry)\b""")
        val STRING_OR_COMMENT = Regex("\"\"\"[\\s\\S]*?\"\"\"|\"(?:\\\\.|[^\"\\\\\n])*\"|'(?:\\\\.|[^'\\\\\n])+'|//[^\n]*|/\\*[\\s\\S]*?\\*/")
    }
}

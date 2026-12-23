package com.indagium.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** The app ships only the Material icons its sources import (`usedMaterialIcons` in build.gradle.kts), so a missed one would crash at run time. */
class MaterialIconsPackagingTest {
    @Test
    fun everyIconTheCompiledAppRefersToIsOnTheRuntimeClasspath() {
        val classes = File(AppState::class.java.protectionDomain.codeSource.location.toURI())
        val reference = Regex("""androidx/compose/material/icons/[a-z/]+/\w+Kt""")
        val icons = classes.walkTopDown().filter { it.extension == "class" }
            .flatMap { file -> reference.findAll(file.readText(Charsets.ISO_8859_1)).map { it.value } }
            .toSortedSet()
        assertTrue(icons.size > 50, "found only ${icons.size} icons in $classes")
        val missing = icons.filter { javaClass.classLoader.getResource("$it.class") == null }
        assertTrue(missing.isEmpty(), "Icons missing from the shipped jar: $missing")
    }
}

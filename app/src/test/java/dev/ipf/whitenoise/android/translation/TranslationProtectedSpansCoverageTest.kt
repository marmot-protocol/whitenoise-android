package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.appModuleFile
import dev.ipf.whitenoise.android.appModuleSource
import dev.ipf.whitenoise.android.functionBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationProtectedSpansCoverageTest {
    @Test
    fun everyEngineRequestRunsThroughTheProtectedSpanGate() {
        val gate = appModuleSource("src/main/java/dev/ipf/whitenoise/android/translation/TranslationEngine.kt")
        assertTrue(gate.functionBody("translateWithPrivacyGate").contains("translateKeepingProtectedSpans"))

        val callers =
            appModuleFile("src/main/java/dev/ipf/whitenoise/android/translation")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .filter { Regex("""\bengine(?:\(\))?\.translate\(""").containsMatchIn(it.readText()) }
                .map { it.name }
                .toSet()
        assertEquals(setOf("TranslationEngine.kt"), callers)
    }
}

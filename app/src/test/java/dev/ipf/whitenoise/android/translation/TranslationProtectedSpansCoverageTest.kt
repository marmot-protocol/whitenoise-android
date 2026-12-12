package dev.ipf.whitenoise.android.translation

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainKotlinFiles
import dev.ipf.whitenoise.android.mainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationProtectedSpansCoverageTest {
    @Test
    fun everyEngineRequestRunsThroughTheProtectedSpanGate() {
        val gate = mainSource("translation/TranslationEngine.kt")
        assertTrue(gate.functionBody("translateWithPrivacyGate").contains("translateKeepingProtectedSpans"))

        val callers =
            mainKotlinFiles("translation")
                .filter { Regex("""\bengine(?:\(\))?\.translate\(""").containsMatchIn(it.readText()) }
                .map { it.name }
                .toSet()
        assertEquals(setOf("TranslationEngine.kt"), callers)
    }
}

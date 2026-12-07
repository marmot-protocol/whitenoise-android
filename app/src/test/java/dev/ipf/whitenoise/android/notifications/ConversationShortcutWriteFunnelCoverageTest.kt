package dev.ipf.whitenoise.android.notifications

import dev.ipf.whitenoise.android.appModuleFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #4847: Direct Share and pin refreshes skip a write when nothing changed, and only [ConversationShortcutWrites] can
 * tell them that another path rewrote a shortcut, since Android's readback carries no icon or Person. Every in-place
 * shortcut write in production code must therefore go through it.
 */
class ConversationShortcutWriteFunnelCoverageTest {
    /**
     * No production source outside the funnel calls `pushDynamicShortcut`, `addDynamicShortcuts`, `updateShortcuts` or
     * `requestPinShortcut`, by any receiver — `addDynamicShortcuts` also rewrites an existing ID in place.
     */
    @Test
    fun inPlaceShortcutWritesGoThroughTheFunnel() {
        val bypasses =
            mainSources()
                .filterKeys { it != FUNNEL }
                .filterValues { source -> IN_PLACE_WRITE.containsMatchIn(source) }
                .keys
        assertEquals(emptySet<String>(), bypasses)
    }

    /** The funnel itself still makes every platform call, so the scan above cannot pass against a moved funnel. */
    @Test
    fun theFunnelMakesEveryPlatformWrite() {
        val funnel = checkNotNull(mainSources()[FUNNEL]) { "Missing $FUNNEL" }
        assertTrue(funnel.contains("ShortcutManagerCompat.pushDynamicShortcut("))
        assertTrue(funnel.contains("ShortcutManagerCompat.updateShortcuts("))
        assertTrue(funnel.contains("ShortcutManagerCompat.requestPinShortcut("))
    }

    /** Every production Kotlin source, keyed by its path below the app package. */
    private fun mainSources(): Map<String, String> {
        val root = appModuleFile("src/main/java/dev/ipf/whitenoise/android")
        return root
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root).invariantSeparatorsPath to it.readText() }
            .also { check(it.size > 1) { "No production sources under $root" } }
    }

    private companion object {
        const val FUNNEL = "notifications/ConversationShortcutWrites.kt"
        val IN_PLACE_WRITE =
            Regex("""\b(?:pushDynamicShortcut|addDynamicShortcuts|updateShortcuts|requestPinShortcut)\s*\(""")
    }
}

package dev.ipf.whitenoise.android.ui.common

import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.kotlinBlockFrom
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Invariant gate for docked bottom panels (#3646).
 *
 * Panels docked above the navigation bar or keyboard share [BottomPanelSurface], so they keep the composer's rounded
 * corners in every theme. A bare `Surface` with the AMOLED outline and no shape draws a gray square around the screen
 * edge on AMOLED, which is how the in-chat search bar and the share picker's action bar regressed.
 */
class DockedBottomPanelCoverageTest {
    /** The docked tint is reserved for the shared panel and a few reviewed surfaces that are not bottom panels. */
    @Test
    fun dockedElevationStaysOnReviewedSurfaces() {
        val users =
            mainSources()
                .filter { (_, source) -> "WhiteNoiseElevation.Docked" in source }
                .map { (path, _) -> path }
                .toSet()
        assertEquals(DOCKED_ELEVATION_OWNERS, users)
    }

    /** Every AMOLED outline on a material Surface follows an explicit, non-rectangular shape. */
    @Test
    fun amoledOutlinesNeverDrawARectangle() {
        mainSources().forEach { (path, source) ->
            val strokeCalls = Regex("""\bamoledSurfaceBorderStroke\(""").findAll(source).count()
            if (strokeCalls == 0) return@forEach
            val outlinedSurfaces = surfaceCalls(source).filter { "amoledSurfaceBorderStroke(" in it }
            outlinedSurfaces.forEach { call ->
                assertTrue("$path outlines a Surface without a shape:\n$call", "shape =" in call)
                assertFalse("$path outlines a rectangular Surface:\n$call", "RectangleShape" in call)
            }
            val checked = outlinedSurfaces.sumOf { Regex("""\bamoledSurfaceBorderStroke\(""").findAll(it).count() }
            assertEquals(
                "$path uses the AMOLED outline outside a checked Surface call",
                STROKE_CALLS_OUTSIDE_SURFACES[path] ?: 0,
                strokeCalls - checked,
            )
        }
    }

    /** The bars that replace the composer or pin a picker's action sit on the shared panel. */
    @Test
    fun bottomBarsUseTheSharedPanel() {
        val owners =
            mapOf(
                "ui/chats/ChatListTopBar.kt" to "ConversationSearchNavBar",
                "ui/common/StickyFormActionBar.kt" to "StickyFormActionBar",
                "ui/conversation/MessageSelectionBottomBar.kt" to "MessageSelectionBottomBar",
            )
        owners.forEach { (path, function) ->
            val body = File(sourceRoot(), path).readText().functionBody(function)
            assertTrue("$function must render on BottomPanelSurface", "BottomPanelSurface(" in body)
        }
    }

    /** Balanced argument lists of every material `Surface(` call in [source]. */
    private fun surfaceCalls(source: String): List<String> =
        Regex("""(?<![\w.])Surface\(""")
            .findAll(source)
            .map { match ->
                source.kotlinBlockFrom(
                    openDelimiter = match.range.last,
                    description = "Surface call",
                    opening = '(',
                    closing = ')',
                )
            }.toList()

    /** Every production Kotlin source with its path relative to the app package. */
    private fun mainSources(): List<Pair<String, String>> =
        sourceRoot()
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.relativeTo(sourceRoot()).invariantSeparatorsPath to it.readText() }
            .toList()

    /** The app package's source root, from either the module or the repository working directory. */
    private fun sourceRoot(): File =
        listOf(
            File("src/main/java/dev/ipf/whitenoise/android"),
            File("app/src/main/java/dev/ipf/whitenoise/android"),
        ).first(File::isDirectory)

    private companion object {
        /** Files allowed to use the docked tint, each reviewed against the shared panel. */
        val DOCKED_ELEVATION_OWNERS =
            setOf(
                // The shared rounded panel.
                "ui/common/BottomPanelSurface.kt",
                // Full-width pinned Save areas, borderless in every theme.
                "ui/settings/SettingsLayout.kt",
                // Sits inside the emoji pane's BottomPanelSurface.
                "ui/conversation/composer/EmojiCategoryBar.kt",
                // Docked under the status bar, not at the bottom.
                "ui/conversation/messages/ForwardOperationStatus.kt",
            )

        /** Reviewed outline uses that are not Surface borders: the helper itself and shaped native surfaces. */
        val STROKE_CALLS_OUTSIDE_SURFACES =
            mapOf(
                "ui/theme/AmoledSurface.kt" to 2,
                "ui/medialibrary/MediaLibrary.kt" to 1,
                "ui/medialibrary/MediaLibraryUrlTab.kt" to 1,
            )
    }
}

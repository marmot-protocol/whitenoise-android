package dev.ipf.whitenoise.android.ui.design

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Every popup scrim is a named dismiss button for a screen reader, and a caller's own name wins. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class KeyboardSafePopupScrimSemanticsTest {
    @get:Rule val rule = createComposeRule()

    private val dismiss = ApplicationProvider.getApplicationContext<Context>().getString(R.string.dismiss)

    /** A caller that only tags the scrim still gets a localized "Dismiss" button with a labelled click action. */
    @Test fun unnamedScrimReadsAsALocalizedDismissButton() {
        showPopup(Modifier.testTag(SCRIM))

        val scrim = rule.onNodeWithTag(SCRIM, useUnmergedTree = true).config()
        assertEquals(listOf(dismiss), scrim.getOrNull(SemanticsProperties.ContentDescription))
        assertEquals(Role.Button, scrim.getOrNull(SemanticsProperties.Role))
        assertEquals(dismiss, scrim.getOrNull(SemanticsActions.OnClick)?.label)
    }

    /** A caller's own scrim name and role win, while the click action stays the popup's own labelled dismissal. */
    @Test fun callerScrimNameAndRoleWinOverTheDefaults() {
        showPopup(
            Modifier.testTag(SCRIM).semantics {
                contentDescription = CALLER_LABEL
                role = Role.Image
            },
        )

        val scrim = rule.onNodeWithTag(SCRIM, useUnmergedTree = true).config()
        assertEquals(listOf(CALLER_LABEL), scrim.getOrNull(SemanticsProperties.ContentDescription))
        assertEquals(Role.Image, scrim.getOrNull(SemanticsProperties.Role))
        assertEquals(dismiss, scrim.getOrNull(SemanticsActions.OnClick)?.label)
    }

    /** Opens an expanded popup whose scrim carries [scrimModifier]. */
    private fun showPopup(scrimModifier: Modifier) {
        rule.setContent {
            KeyboardSafePopup(
                expanded = true,
                onDismissRequest = {},
                popupPositionProvider = BottomAnchoredPopupPositionProvider,
                scrimModifier = scrimModifier,
            ) {
                Box(Modifier.size(100.dp))
            }
        }
    }

    /** The unmerged semantics configuration of this node. */
    private fun SemanticsNodeInteraction.config() = fetchSemanticsNode().config

    private companion object {
        const val SCRIM = "test.popup.scrim"
        const val CALLER_LABEL = "Close the sheet"
    }
}

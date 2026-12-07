package dev.ipf.whitenoise.android.ui.common

import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.widget.Magnifier
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuItem
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuSession
import androidx.compose.foundation.text.contextmenu.provider.LocalTextContextMenuToolbarProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuDataProvider
import androidx.compose.foundation.text.contextmenu.provider.TextContextMenuProvider
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/**
 * Invariant gate for #4369: native text selection copies public text through the shared [ClipboardCopier], so
 * Android 12 and earlier confirm the toolbar Copy with the app's Copied notice, as every other public copy does,
 * and Android 13 and later leave the confirmation to the system.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(shadows = [SelectionMagnifierShadow::class])
class PublicSelectionCopyCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    @Config(sdk = [32])
    fun toolbarCopyOfSelectedTextConfirmsOnAndroid12() {
        assertEquals(listOf(R.string.copied), copySelectedErrorMessage())
    }

    @Test
    @Config(sdk = [33])
    fun toolbarCopyOfSelectedTextLeavesConfirmationToAndroid13() {
        assertEquals(emptyList<Int>(), copySelectedErrorMessage())
    }

    private fun copySelectedErrorMessage(): List<Int> {
        val clipboard =
            ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        clipboard.clearPrimaryClip()
        val menu = CapturingTextContextMenuProvider()
        val notices = mutableListOf<Int>()
        val host =
            TopNoticeHost(
                snackbarHostState = SnackbarHostState(),
                notice = { null },
                present = { title, _ -> notices += title },
            )
        composeRule.setContent {
            WhiteNoiseTheme {
                CompositionLocalProvider(
                    LocalTextContextMenuToolbarProvider provides menu,
                    LocalTopNoticeHost provides host,
                ) {
                    ErrorCallout(message = MESSAGE, report = null)
                }
            }
        }

        composeRule.onNodeWithText(MESSAGE).performTouchInput { longClick() }
        composeRule.waitUntil(5_000) { menu.dataProvider != null }
        composeRule.runOnIdle {
            checkNotNull(menu.dataProvider)
                .data()
                .components
                .filterIsInstance<TextContextMenuItem>()
                .single { it.key == TextContextMenuKeys.CopyKey }
                .onClick(MENU_SESSION)
        }
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            clipboard.hasPrimaryClip()
        }
        composeRule.runOnIdle {
            assertEquals(
                MESSAGE,
                clipboard.primaryClip
                    ?.getItemAt(0)
                    ?.text
                    ?.toString(),
            )
        }
        return composeRule.runOnIdle { notices.toList() }
    }

    private class CapturingTextContextMenuProvider : TextContextMenuProvider {
        var dataProvider by mutableStateOf<TextContextMenuDataProvider?>(null)
            private set

        override suspend fun showTextContextMenu(dataProvider: TextContextMenuDataProvider): Nothing {
            this.dataProvider = dataProvider
            awaitCancellation()
        }
    }

    private companion object {
        const val MESSAGE = "Unreachable"
        val MENU_SESSION =
            object : TextContextMenuSession {
                override fun close() = Unit
            }
    }
}

/** Robolectric has no Surface for the platform magnifier popup that a selection drag shows. */
@Implements(Magnifier::class)
@Suppress("UnusedParameter")
class SelectionMagnifierShadow {
    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
    ) = Unit

    @Implementation
    fun show(
        sourceCenterX: Float,
        sourceCenterY: Float,
        magnifierCenterX: Float,
        magnifierCenterY: Float,
    ) = Unit

    @Implementation
    fun update() = Unit

    @Implementation
    fun dismiss() = Unit
}

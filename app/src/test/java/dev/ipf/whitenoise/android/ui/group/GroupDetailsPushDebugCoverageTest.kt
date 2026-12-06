package dev.ipf.whitenoise.android.ui.group

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.GroupPushDebugInfoFfi
import dev.ipf.marmotkit.GroupPushTokenDebugEntryFfi
import dev.ipf.marmotkit.LocalPushRegistrationDebugFfi
import dev.ipf.marmotkit.PushPlatformFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.conversationControllerSource
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.motionOwnerSource
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h2400dp-mdpi")
class GroupDetailsPushDebugCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun developerModeLoadsGroupPushDiagnosticsThroughController() {
        val screen = groupDetailsSource()
        val controller = conversationControllerSource()

        assertTrue(
            "group details must load push diagnostics only from the developer-mode refresh path",
            "suspend fun refreshPushDebugInfo()" in screen &&
                "if (!appState.developerMode) return" in screen &&
                "pushDebugInfo = controller.groupPushDebugInfo()" in screen,
        )
        assertTrue(
            "the controller must request per-group push diagnostics from marmot using the active conversation account",
            Regex(
                """suspend\s+fun\s+groupPushDebugInfo\s*\(\s*\).*""" +
                    """val\s+account\s*=\s*conversationAccountRef\s*\?:\s*return\s+null.*""" +
                    """appState\.marmotIo\s*\{\s*groupPushDebugInfo\s*\(\s*account\s*,\s*group\.groupIdHex\s*\)\s*\}""",
                RegexOption.DOT_MATCHES_ALL,
            ).containsMatchIn(controller),
        )
        assertTrue(
            "push debug load must structurally rethrow cancellation like the neighboring MLS loader",
            "runCatchingCancellable {" in controller.functionBody("groupPushDebugInfo"),
        )
        assertTrue(
            "push debug load failures should surface a privacy-safe diagnostic report",
            "R.string.toast_couldnt_load_push_debug_info" in controller.functionBody("groupPushDebugInfo") &&
                "presentFailure(" in controller.functionBody("groupPushDebugInfo"),
        )
    }

    @Test
    fun pushDebugSectionRendersOnlyInsideDeveloperModeBlock() {
        val screen = groupDetailsSource()
        val developerPanelsBody = screen.functionBody("developerPanels")
        val developerGate = developerPanelsBody.indexOf("if (!appState.developerMode) return")
        val pushSection = developerPanelsBody.indexOf("PushDeliveryDebugSection(")

        assertTrue(
            "push delivery diagnostics must only render from inside developer mode",
            developerPanelsBody.removePrefix("{").trimStart().startsWith("if (!appState.developerMode) return") &&
                developerGate in 0 until pushSection &&
                "R.string.push_delivery" in screen.functionBody("PushDeliveryDebugSection"),
        )
    }

    /** Token health, local registration and per-token state render with their values; a fingerprint copies whole. */
    @Test
    fun pushDebugSectionSurfacesTokenHealthAndCopyableIdentifiers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fingerprint = "ab12cd34ef56ab12cd34ef56ab12cd34"
        val info = pushDebugInfo(fingerprint)
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore(NoDrafts),
                accountIdHexResolver = { "01".repeat(32) },
                accounts = listOf(AccountSummaryFfi("personal", "01".repeat(32), true, false, false, true, false)),
                activeAccountRef = "personal",
            )
        composeRule.setContent {
            WhiteNoiseTheme { PushDeliveryDebugSection(info = info, loading = false, appState = appState) }
        }
        val yes = context.getString(R.string.yes)
        val no = context.getString(R.string.no)

        assertEquals("7", valueBeside(context.getString(R.string.push_debug_stale_tokens)))
        assertEquals("5", valueBeside(context.getString(R.string.push_debug_missing_relay_hints)))
        assertEquals("1700000000123", valueBeside(context.getString(R.string.push_debug_last_token_list_update)))
        assertEquals(yes, valueBeside(context.getString(R.string.push_debug_local_notifications_enabled)))
        assertEquals(no, valueBeside(context.getString(R.string.native_push)))
        assertEquals(yes, valueBeside(context.getString(R.string.push_debug_relay_hint)))
        assertEquals(yes, valueBeside(context.getString(R.string.push_debug_member_matches_active_leaf)))
        val shownFingerprint = valueBeside(context.getString(R.string.push_debug_token_fingerprint))
        assertEquals(IdentityFormatter.short(fingerprint), shownFingerprint)
        assertNotEquals(fingerprint, shownFingerprint)

        composeRule.onNodeWithText(shownFingerprint, substring = true).performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals(
            fingerprint,
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
    }

    /** One token's diagnostics with distinct counts and yes/no values, so each row shows its own field. */
    private fun pushDebugInfo(fingerprint: String) =
        GroupPushDebugInfoFfi(
            totalTokenCount = 4u,
            activeTokenCount = 3u,
            staleTokenCount = 7u,
            missingRelayHintCount = 5u,
            lastTokenListUpdatedAtMs = 1_700_000_000_123L,
            localRegistration =
                LocalPushRegistrationDebugFfi(
                    registered = false,
                    shareable = false,
                    localNotificationsEnabled = true,
                    nativePushEnabled = false,
                    localLeafIndex = null,
                    localTokenCached = false,
                ),
            tokens =
                listOf(
                    GroupPushTokenDebugEntryFfi(
                        memberIdHex = "02".repeat(32),
                        leafIndex = 9u,
                        platform = PushPlatformFfi.FCM,
                        tokenFingerprint = fingerprint,
                        serverPubkeyHex = "03".repeat(32),
                        hasRelayHint = true,
                        activeLeaf = false,
                        memberMatchesActiveLeaf = true,
                        isLocalMember = false,
                        updatedAtMs = 1_700_000_000_456L,
                    ),
                ),
        )

    /** The text drawn on the same line as the [label] text, to its end side. */
    private fun valueBeside(label: String): String {
        val texts =
            composeRule
                .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes()
        val labelNode = texts.firstOrNull { it.config[SemanticsProperties.Text].joinToString("") == label }
        assertNotNull("no row labelled $label", labelNode)
        val labelBounds = labelNode!!.boundsInRoot
        val values = texts.filter { it.boundsInRoot.top == labelBounds.top && it.boundsInRoot.left > labelBounds.left }
        assertEquals("one value beside $label", 1, values.size)
        return values.single().config[SemanticsProperties.Text].joinToString("")
    }

    private object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }

    private fun groupDetailsSource(): String {
        val owner =
            listOf(
                File("src/main/java/dev/ipf/whitenoise/android/ui/group/GroupDetailsScreen.kt"),
                File("app/src/main/java/dev/ipf/whitenoise/android/ui/group/GroupDetailsScreen.kt"),
            ).firstOrNull { it.exists() }
                ?: error("Missing GroupDetailsScreen.kt source file")
        return listOf(owner.motionOwnerSource(), File(owner.parentFile, "GroupDetailsDiagnostics.kt").readText())
            .joinToString("\n")
    }
}

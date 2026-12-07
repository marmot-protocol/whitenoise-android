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
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.state.DraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h2400dp-mdpi")
class GroupDetailsPushDebugCoverageTest {
    @get:Rule
    val composeRule = createComposeRule()

    /** Token health, local registration and per-token state render with their values; a fingerprint copies whole. */
    @Test
    fun pushDebugSectionSurfacesTokenHealthAndCopyableIdentifiers() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val fingerprints = listOf("ab12cd34ef56ab12cd34ef56ab12cd34", "99887766554433221100ffeeddccbbaa")
        val info = pushDebugInfo(fingerprints)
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

        fun values(label: Int) = valuesAfter(context.getString(label))

        assertEquals(listOf("7"), values(R.string.push_debug_stale_tokens))
        assertEquals(listOf("5"), values(R.string.push_debug_missing_relay_hints))
        assertEquals(listOf("1700000000123"), values(R.string.push_debug_last_token_list_update))
        assertEquals(listOf(yes), values(R.string.push_debug_local_notifications_enabled))
        assertEquals(listOf(no), values(R.string.native_push))
        // Each token sets only one of these flags, so a row reading any other token field shows the wrong pair.
        assertEquals(listOf(yes, no), values(R.string.push_debug_relay_hint))
        assertEquals(listOf(no, yes), values(R.string.push_debug_member_matches_active_leaf))
        val shown = values(R.string.push_debug_token_fingerprint)
        assertEquals(fingerprints.map { IdentityFormatter.short(it) }, shown)
        assertNotEquals(fingerprints.first(), shown.first())

        composeRule.onNodeWithText(shown.first(), substring = true).performClick()
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        assertEquals(
            fingerprints.first(),
            clipboard.primaryClip
                ?.getItemAt(0)
                ?.text
                ?.toString(),
        )
    }

    /** Two tokens: the first has only a relay hint, the second only matches its active leaf; counts are distinct. */
    private fun pushDebugInfo(fingerprints: List<String>) =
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
                fingerprints.mapIndexed { index, fingerprint ->
                    GroupPushTokenDebugEntryFfi(
                        memberIdHex = "0${index + 2}".repeat(32),
                        leafIndex = (index + 9).toUInt(),
                        platform = PushPlatformFfi.FCM,
                        tokenFingerprint = fingerprint,
                        serverPubkeyHex = "05".repeat(32),
                        hasRelayHint = index == 0,
                        activeLeaf = false,
                        memberMatchesActiveLeaf = index == 1,
                        isLocalMember = false,
                        updatedAtMs = 1_700_000_000_456L + index,
                    )
                },
        )

    /** The value text that follows each [label] text in its row, in screen order. */
    private fun valuesAfter(label: String): List<String> {
        val texts =
            composeRule
                .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes()
                .map { it.config[SemanticsProperties.Text].joinToString("") }
        val values = texts.indices.filter { texts[it] == label }.mapNotNull { texts.getOrNull(it + 1) }
        assertTrue("no row labelled $label", values.isNotEmpty())
        return values
    }

    private object NoDrafts : DraftPersistence {
        override fun read(): Map<String, String> = emptyMap()

        override fun write(
            key: String,
            value: String?,
        ) = Unit
    }
}

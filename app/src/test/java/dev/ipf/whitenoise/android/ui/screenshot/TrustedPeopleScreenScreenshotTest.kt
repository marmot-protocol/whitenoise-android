package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AutoFetchHostPolicyFfi
import dev.ipf.marmotkit.AutoFetchNetworkRuleFfi
import dev.ipf.marmotkit.AutoFetchSenderAudienceFfi
import dev.ipf.marmotkit.AutomaticFetchPolicyFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.core.OfficialAccounts
import dev.ipf.whitenoise.android.core.SupportContact
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.TrustedFetchLoadStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.settings.TrustedPeopleScreen
import kotlinx.coroutines.cancel
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

/** Visual baselines for Manage trusted people across themes, RTL, 200% font scale, and empty/populated states. */
@Config(qualifiers = "w360dp-h1000dp-mdpi")
class TrustedPeopleScreenScreenshotTest : ShotsComposeTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Populated allowlist in light theme, including two contacts sharing a display name with distinct keys. */
    @Test fun trustedPeoplePopulatedLight() =
        capture(
            name = "trusted_people_populated_light",
            look = ShotsLook.Light,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = setOf(ALICE_1_HEX, ALICE_2_HEX),
        )

    /** Restricted audience with an empty allowlist in AMOLED dark theme shows the blocking callout clearly. */
    @Test fun trustedPeopleRestrictedEmptyAmoled() =
        capture(
            name = "trusted_people_restricted_empty_amoled",
            look = ShotsLook.Amoled,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = emptySet(),
        )

    /** RTL at 200% font scale: wrapping identity rows, search field, and mirrored navigation chrome. */
    @Test fun trustedPeopleRtlLargeFont() =
        capture(
            name = "trusted_people_rtl_large_font",
            look = ShotsLook.LargeRtl,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = setOf(ALICE_1_HEX),
        )

    /** Official accounts alongside ordinary same-name contacts in both saved and suggestion sections. */
    @Test fun trustedPeopleOfficialBadgesLight() =
        capture(
            name = "trusted_people_official_badges_light",
            look = ShotsLook.Light,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = linkedSetOf(WHITE_NOISE_SUPPORT_HEX, ORDINARY_SUPPORT_HEX),
            suggestions = listOf(MARMOT_PROTOCOL_HEX, ORDINARY_MARMOT_HEX),
        )

    /** Official chip alignment beside Remove and Trust person under RTL and 200% font scale. */
    @Config(qualifiers = "w360dp-h2000dp-mdpi")
    @Test
    fun trustedPeopleOfficialBadgesRtlLargeFont() =
        capture(
            name = "trusted_people_official_badges_rtl_large_font",
            look = ShotsLook.LargeRtl,
            audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
            trusted = linkedSetOf(WHITE_NOISE_SUPPORT_HEX, ORDINARY_SUPPORT_HEX),
            suggestions = listOf(MARMOT_PROTOCOL_HEX, ORDINARY_MARMOT_HEX),
        )

    /** When the follows cannot be read, a message with Retry says that suggestions are missing. */
    @Test fun trustedPeopleSuggestionsFailedLight() = captureFailedSuggestions("light", ShotsLook.Light)

    /** The same message in the dark theme. */
    @Test fun trustedPeopleSuggestionsFailedDark() = captureFailedSuggestions("dark", ShotsLook.Dark)

    /** Draws one trusted person and a follows read that failed. */
    private fun captureFailedSuggestions(
        theme: String,
        look: ShotsLook,
    ) = capture(
        name = "trusted_people_suggestions_failed_$theme",
        look = look,
        audience = AutoFetchSenderAudienceFfi.TRUSTED_ONLY,
        trusted = setOf(ALICE_1_HEX),
        suggestions = null,
    )

    /** Draws the screen; null [suggestions] make the follows read fail. */
    private fun capture(
        name: String,
        look: ShotsLook,
        audience: AutoFetchSenderAudienceFfi,
        trusted: Set<String>,
        suggestions: List<String>? = emptyList(),
    ) {
        val preferences = ShotsSettingsFixtures.clearedPrefs("trusted-people-screenshot-$name", context)
        val runtime =
            if (suggestions?.isEmpty() == true) {
                null
            } else {
                AppMarmotRuntime("test", nativeProxy(audience, trusted, suggestions))
            }
        val appState =
            WhiteNoiseAppState(
                context = context,
                draftStore = DraftStore.forContext(context),
                accountIdHexResolver = { null },
                accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)),
                activeAccountRef = ACCOUNT_REF,
                initialMarmotRuntime = runtime,
                preferences = preferences,
                profileDisplayNameReader = { hex ->
                    when (hex.lowercase()) {
                        ALICE_1_HEX, ALICE_2_HEX -> "Alice"
                        WHITE_NOISE_SUPPORT_HEX, ORDINARY_SUPPORT_HEX -> "White Noise Support"
                        MARMOT_PROTOCOL_HEX, ORDINARY_MARMOT_HEX -> "Marmot Protocol"
                        else -> null
                    }
                },
            ).also { state ->
                state.runtimeMirrors.blocks.install(
                    BlockListSnapshotFfi(0uL, emptyList()),
                    accountRef = ACCOUNT_REF,
                )
                state.runtimeMirrors.trustedFetch.installForTest(
                    accountRef = ACCOUNT_REF,
                    status = TrustedFetchLoadStatus.Ready,
                    senderAudience = audience,
                    trustedSenders = trusted,
                )
            }
        try {
            composeRule.setThemedContent(look) { TrustedPeopleScreen(appState = appState, onBack = {}) }
            if (runtime != null) {
                val section =
                    if (suggestions == null) "trusted_people.suggestions_error" else "trusted_people.suggestions"
                composeRule.waitUntil(5_000L) {
                    composeRule
                        .onAllNodesWithTag(section)
                        .fetchSemanticsNodes()
                        .isNotEmpty()
                }
            }
            composeRule.waitForIdle()
            composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
        } finally {
            appState.runtimeMirrors.trustedFetch.stop()
            appState.mutationsScope.cancel()
        }
    }

    private fun nativeProxy(
        audience: AutoFetchSenderAudienceFfi,
        trusted: Set<String>,
        suggestions: List<String>?,
    ): MarmotInterface =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, args ->
            when (method.name.substringBefore('-')) {
                "automaticFetchPolicy" ->
                    AutomaticFetchPolicyFfi(
                        images = AutoFetchNetworkRuleFfi.ALWAYS,
                        videos = AutoFetchNetworkRuleFfi.UNMETERED_ONLY,
                        audio = AutoFetchNetworkRuleFfi.ALWAYS,
                        files = AutoFetchNetworkRuleFfi.NEVER,
                        remoteAvatars = AutoFetchNetworkRuleFfi.ALWAYS,
                        senderAudience = audience,
                        hostPolicy = AutoFetchHostPolicyFfi.TRUSTED_SERVERS_ONLY,
                    )
                "trustedFetchSenders" -> trusted.toList()
                "accountFollows" -> suggestions ?: error("follows unavailable")
                "toString" -> "TrustedPeopleScreenshotProxy"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> error("Unexpected native method: ${method.name}")
            }
        } as MarmotInterface

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val SELF_HEX = "11".repeat(32)
        val ALICE_1_HEX = "aa".repeat(32)
        val ALICE_2_HEX = "bb".repeat(32)
        val WHITE_NOISE_SUPPORT_HEX =
            requireNotNull(OfficialAccounts.canonicalHexKey(SupportContact.NPUB))
        val ORDINARY_SUPPORT_HEX = "cc".repeat(32)
        val MARMOT_PROTOCOL_HEX =
            requireNotNull(OfficialAccounts.canonicalHexKey(OfficialAccounts.MARMOT_PROTOCOL_NPUB))
        val ORDINARY_MARMOT_HEX = "dd".repeat(32)
    }
}

package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.ChatListIdentifierSearch
import dev.ipf.whitenoise.android.search.GlobalSearchContentFilterSelection
import dev.ipf.whitenoise.android.search.GlobalSearchContentKind
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.FollowedPeople
import dev.ipf.whitenoise.android.ui.common.LocalFollowedPeople
import dev.ipf.whitenoise.android.ui.common.SectionHeader
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeTest
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.search.GlobalPersonRow
import dev.ipf.whitenoise.android.ui.search.GlobalSearchContentFilterChips
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Native-result presentation only; filter examples do not establish production search execution readiness. */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class GlobalSearchPresentationScreenshotTest : ShotsComposeTest() {
    private enum class PersonPreview(
        val displayName: String?,
    ) {
        Followed("Alice Rivera"),
        Unknown(null),
    }

    @Test fun emptyLight() = capture("empty_light")

    @Test fun typedDark() = capture("typed_dark", query = "alice", dark = true)

    /** AMOLED preserves visible search boundaries without account accent fills. */
    @Test fun typedAmoled() = capture("typed_amoled", query = "alice", dark = true, amoled = true)

    /** Narrow, RTL and large text use the real theme's font scale across roots. */
    @Test
    @Config(sdk = [36], qualifiers = "ar-w320dp-h780dp-mdpi")
    fun typedLargeRtl() = capture("typed_large_rtl", query = "بحث", largeRtl = true)

    /** The identifier row presents the published name, followed frame and copyable public key. */
    @Test fun identifierLight() = capture("identifier_light", query = "npub1", person = PersonPreview.Followed)

    /** A valid key with no published metadata still offers a tappable profile and copyable key. */
    @Test fun identifierFallbackLight() = capture("identifier_fallback_light", "npub1", person = PersonPreview.Unknown)

    /** A typed address waits for a tap on the row that names the domain it would contact. */
    @Test fun addressOfferLight() = capture("address_offer_light", ADDRESS, lookup = addressLookup())

    /** The offer keeps its contrast in the dark theme. */
    @Test fun addressOfferDark() = capture("address_offer_dark", ADDRESS, dark = true, lookup = addressLookup())

    /** A long domain wraps in full at large text, so the person can read where the request goes. */
    @Test
    @Config(sdk = [36], qualifiers = "ar-w320dp-h780dp-mdpi")
    fun addressOfferLargeRtl() {
        val address = "alice@" + LONG_DOMAIN
        capture("address_offer_large_rtl", address, largeRtl = true, lookup = addressLookup(address))
    }

    /** A failed lookup names the address and offers another try. */
    @Test fun addressFailedLight() = capture("address_failed_light", ADDRESS, lookup = failedAddressLookup())

    /** Retry sits below the message at large text, so neither is squeezed. */
    @Test
    @Config(sdk = [36], qualifiers = "ar-w320dp-h780dp-mdpi")
    fun addressFailedLargeRtl() {
        capture("address_failed_large_rtl", ADDRESS, largeRtl = true, lookup = failedAddressLookup())
    }

    /** The state a typed address starts in, before any request. */
    private fun addressLookup(address: String = ADDRESS): ChatListIdentifierLookup {
        val identifier = ChatListIdentifierSearch.Identifier.Nip05(address)
        return ChatListIdentifierLookup(identifier)
    }

    /** The state after the domain gave no answer. */
    private fun failedAddressLookup() =
        addressLookup().apply {
            resolution =
                IdentifierResolution.Failed(R.string.chat_list_search_nip05_not_found, ADDRESS, canRetry = true)
        }

    /** Check-row presentation remains a bounded component, not a claim of native filter availability. */
    @Test fun stagedContentLargeRtl() = capture("staged_content_large_rtl", largeRtl = true, content = true)

    /** Renders through the actual search-mode header; all result callbacks stay inert in screenshots. */
    @Suppress("LongParameterList") // Independent visual dimensions share one screenshot fixture.
    private fun capture(
        name: String,
        query: String = "",
        dark: Boolean = false,
        amoled: Boolean = false,
        largeRtl: Boolean = false,
        person: PersonPreview? = null,
        content: Boolean = false,
        lookup: ChatListIdentifierLookup? = null,
    ) {
        val app =
            WhiteNoiseAppState(
                ApplicationProvider.getApplicationContext<Context>(),
                DraftStore(ShotsFixtures.NoDrafts),
                { null },
                emptyList(),
                "",
            )
        val personId = "b".repeat(64)
        val followedPeople = FollowedPeople.of(setOf(personId), ownAccountIdHex = null)
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f) {
                CompositionLocalProvider(
                    LocalLayoutDirection provides if (largeRtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalFollowedPeople provides followedPeople,
                ) {
                    Surface {
                        Column(Modifier.fillMaxWidth().testTag("global-search-preview")) {
                            ChatListTopBar(app, true, query, remember { FocusRequester() }, {}, {}, {}, {}, {}, {})
                            if (person != null) {
                                SectionHeader("People", Modifier.testTag("global-search-heading"))
                                GlobalPersonRow(
                                    "npub1" + "a".repeat(58),
                                    displayName = person.displayName,
                                    followedAccount = personId.takeIf { person == PersonPreview.Followed },
                                    onOpen = {},
                                )
                            }
                            if (lookup != null) {
                                ChatListIdentifierResult(lookup, app, null, { null }, {}, {})
                            }
                            if (content) {
                                GlobalSearchContentFilterChips(
                                    GlobalSearchContentFilterSelection(setOf(GlobalSearchContentKind.TEXT)),
                                    {},
                                )
                            }
                        }
                    }
                }
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("global-search-preview").captureRoboImage(
            "src/test/snapshots/global_search_presentation_" + name + ".png",
        )
    }

    private companion object {
        const val ADDRESS = "alice@example.com"
        const val LONG_DOMAIN = "community.directory.example.com"
    }
}

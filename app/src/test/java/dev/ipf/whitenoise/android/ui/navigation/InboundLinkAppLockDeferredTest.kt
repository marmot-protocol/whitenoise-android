package dev.ipf.whitenoise.android.ui.navigation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import dev.ipf.whitenoise.android.notifications.setAppLockScreenVisibleForTest
import dev.ipf.whitenoise.android.ui.InboundLinkEffect
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies inbound profile and unsupported deep links stay deferred while App Lock is visible (#5130). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class InboundLinkAppLockDeferredTest {
    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private val app = MountedContractApp(composeRule)

    @Test
    fun profileAndUnsupportedDeepLinksRemainDeferredBehindAppLock() {
        val fixture = ReturnFixture()
        val appState = fixture.appState
        val seededBootstrap = CompletableDeferred<Unit>()
        app.seedReadyStartup(appState, seededBootstrap)
        var inboundPayload by mutableStateOf<String?>("https://example.invalid/unsupported-link")
        val handled = mutableListOf<String>()
        try {
            composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(true) }
            composeRule.setContent {
                InboundLinkEffect(
                    inboundProfilePayload = inboundPayload,
                    appState = appState,
                    profileEntryTicket = null,
                    onProfilePayloadHandled = { handled += it },
                    onChatLinkResolved = { _, _ -> },
                    showChatLinkOutcome = {},
                )
            }

            composeRule.runOnIdle {
                assertTrue("unsupported link must stay deferred while App Lock is visible", handled.isEmpty())
                assertNull("no unseen error toast may fire behind App Lock", appState.transientNotice)
            }

            inboundPayload = "marmot://profile/npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqsut4260"
            composeRule.runOnIdle {
                assertTrue("profile link must stay deferred while App Lock is visible", handled.isEmpty())
                assertNull("pendingProfileNpub must not mutate behind App Lock", appState.pendingProfileNpub)
            }

            composeRule.runOnIdle { appState.setAppLockScreenVisibleForTest(false) }
            composeRule.runOnIdle {
                assertEquals(listOf(inboundPayload), handled)
            }
        } finally {
            seededBootstrap.complete(Unit)
        }
    }
}

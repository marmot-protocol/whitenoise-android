package dev.ipf.whitenoise.android.ui.chats

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.ExternalTreeInviteHostFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.PendingExternalTreeInviteFfi
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ConversationTimelineTestDraftPersistence
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.PendingExternalTreeInvites
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.publishExternalTreeInviteRuntime
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsTheme
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ExternalTreeInviteCardScreenshotTest : ShotsComposeV2Test() {
    /** The card names the group, its sender and the outside host before the user agrees to contact it. */
    @Test fun inviteLight() = capture(dark = false, amoled = false, largeRtl = false, name = "light")

    /** Dark theme keeps the host note readable above the chat rows. */
    @Test fun inviteDark() = capture(dark = true, amoled = false, largeRtl = false, name = "dark")

    /** In RTL at 200% text the bounded card scrolls from the disclosure to both actions. */
    @Test
    fun inviteAmoledLargeRtl() = capture(dark = true, amoled = true, largeRtl = true, name = "amoled_large_rtl")

    /** Without a sender or group name the card still names the host, and a look-alike host shows its ASCII form. */
    @Test fun anonymousInviteNamesTheHost() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(
                    invite =
                        INVITE.copy(
                            transportSenderHex = null,
                            unverifiedGroupName = null,
                            externalHosts =
                                listOf(
                                    ExternalTreeInviteHostFfi(
                                        ascii = "xn--blssom-wxa.example",
                                        unicode = "blössom.example",
                                    ),
                                ),
                        ),
                    senderName = null,
                    enabled = true,
                    onDecline = {},
                    onLoad = {},
                )
            }
        }
        composeRule.onNodeWithText("Group invite").assertIsDisplayed()
        composeRule
            .onNodeWithText("\u2066blössom.example\u2069 (\u2066xn--blssom-wxa.example\u2069)", substring = true)
            .assertIsDisplayed()
    }

    /** Both actions wait while another invite's answer is running. */
    @Test fun actionsAreDisabledWhileAnotherAnswerRuns() {
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(INVITE, senderName = "Bob", enabled = false, onDecline = {}, onLoad = {})
            }
        }
        composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG).assertIsNotEnabled()
        composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG).assertIsNotEnabled()
    }

    /** The first card responds immediately; a replacement guards both actions against a second tap. */
    @Test fun replacementCardWaitsBeforeAcceptingEitherAction() {
        var invite by mutableStateOf(INVITE)
        var declines = 0
        var loads = 0
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent {
            WhiteNoiseTheme {
                ExternalTreeInviteCard(
                    invite,
                    senderName = "Bob",
                    enabled = true,
                    onDecline = {
                        declines++
                        invite = INVITE.copy(deliveryIdHex = "d".repeat(64))
                    },
                    onLoad = { loads++ },
                )
            }
        }
        val decline = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG)
        val load = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG)
        load.assertIsEnabled()
        decline.assertIsEnabled().performClick()
        composeRule.mainClock.advanceTimeByFrame()
        decline.assertIsNotEnabled().performClick()
        load.assertIsNotEnabled().performClick()
        composeRule.runOnIdle {
            assertEquals(1, declines)
            assertEquals(0, loads)
        }
        composeRule.mainClock.advanceTimeBy(400)
        decline.assertIsNotEnabled()
        load.assertIsNotEnabled()
        composeRule.mainClock.advanceTimeBy(150)
        decline.assertIsEnabled()
        load.assertIsEnabled().performClick()
        composeRule.runOnIdle { assertEquals(1, loads) }
    }

    /** A runtime attached after composition wakes the null holder even without a destructive generation change. */
    @Test fun nullRuntimeAttachRecomposesTheHolder() {
        val state =
            WhiteNoiseAppState(
                context = ApplicationProvider.getApplicationContext(),
                draftStore = DraftStore(ConversationTimelineTestDraftPersistence()),
                accountIdHexResolver = { null },
                accounts = emptyList(),
                activeAccountRef = "alice",
            )
        val lifecycleOwner =
            object : LifecycleOwner {
                override val lifecycle = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
            }
        var holder: PendingExternalTreeInvites? = null
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides lifecycleOwner) {
                holder = rememberPendingExternalTreeInvites(state)
            }
        }
        composeRule.runOnIdle {
            assertNull(holder)
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "equals" -> proxy === args?.firstOrNull()
                        "hashCode" -> System.identityHashCode(proxy)
                        "toString" -> "StoppedMarmotInterface"
                        else -> error("A stopped lifecycle must not call native")
                    }
                } as MarmotInterface
            state.publishExternalTreeInviteRuntime {
                WhiteNoiseAppState::class.java
                    .getDeclaredField("marmotRuntime")
                    .apply { isAccessible = true }
                    .set(state, AppMarmotRuntime("test", native))
            }
        }
        composeRule.runOnIdle {
            assertEquals(0, state.runtimeGeneration)
            assertNotNull(holder)
        }
        composeRule.runOnIdle {
            state.publishExternalTreeInviteRuntime {
                WhiteNoiseAppState::class.java
                    .getDeclaredField("marmotRuntime")
                    .apply { isAccessible = true }
                    .set(state, null)
            }
        }
        composeRule.runOnIdle { assertNull(holder) }
    }

    /** Captures the themed card and verifies both actions remain reachable in its scroll area. */
    private fun capture(
        dark: Boolean,
        amoled: Boolean,
        largeRtl: Boolean,
        name: String,
    ) {
        var loads = 0
        var declines = 0
        composeRule.setContent {
            ShotsTheme(darkTheme = dark, amoled = amoled, fontScale = if (largeRtl) 2f else 1f, rtl = largeRtl) {
                ExternalTreeInviteCard(
                    invite = INVITE,
                    senderName = "Bob",
                    enabled = true,
                    onDecline = { declines++ },
                    onLoad = { loads++ },
                    modifier = Modifier.width(360.dp),
                )
            }
        }
        composeRule.onNodeWithText("Book club").assertIsDisplayed()
        composeRule.onNodeWithText("Invited to chat by Bob", substring = true).assertIsDisplayed()
        composeRule.onNodeWithText("media.example.org", substring = true).assertIsDisplayed()
        val load = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_LOAD_TAG)
        val decline = composeRule.onNodeWithTag(EXTERNAL_TREE_INVITE_DECLINE_TAG)
        if (largeRtl) load.performScrollTo()
        composeRule
            .onNodeWithTag(EXTERNAL_TREE_INVITE_TAG)
            .captureRoboImage("src/test/snapshots/external_tree_invite_$name.png")
        load.assertIsDisplayed().performClick()
        if (largeRtl) decline.performScrollTo()
        decline.assertIsDisplayed().performClick()
        composeRule.runOnIdle {
            assertEquals(1, loads)
            assertEquals(1, declines)
        }
    }

    private companion object {
        val INVITE =
            PendingExternalTreeInviteFfi(
                deliveryIdHex = "a".repeat(64),
                transportSenderHex = "b".repeat(64),
                unverifiedGroupIdHex = "c".repeat(64),
                unverifiedGroupName = "Book club",
                unverifiedGroupDescription = null,
                externalHosts =
                    listOf(ExternalTreeInviteHostFfi(ascii = "media.example.org", unicode = "media.example.org")),
                blobSize = 2_000_000u,
                receivedAt = 1_790_000_000uL,
                availableUntil = 1_790_600_000uL,
            )
    }
}

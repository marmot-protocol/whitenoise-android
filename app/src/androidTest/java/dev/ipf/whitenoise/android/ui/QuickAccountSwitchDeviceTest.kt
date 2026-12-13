package dev.ipf.whitenoise.android.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.ui.account.otherAccountAvatarTag
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

/** A real avatar tap, native handoff and first target row tap, with two disposable local identities. */
@PullRequestDeviceSmoke
class QuickAccountSwitchDeviceTest {
    @get:Rule val compose = createComposeRule()

    /** Pause the Compose clock on the first target list, before any reveal animation could finish. */
    @Test
    fun firstTargetFrameTakesTheFirstChatTap() =
        runBlocking {
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            MarmotAndroid.initialize(context)
            val root = File(context.cacheDir, "switch-${UUID.randomUUID()}").apply { mkdirs() }
            LoopbackNostrRelay().use { relay ->
                val relays = listOf(relay.url)
                val options =
                    MarmotOptions(
                        relayPolicy = RelayPolicyFfi.ALLOW_LOOPBACK_RELAYS_AND_BLOBS,
                        deployment = marmotDeploymentWhiteNoise(),
                    )
                val native = Marmot.newWithConfiguration(root.path, relays, options)
                try {
                    withTimeout(60_000) {
                        native.start()
                        val source = native.createIdentity(relays, relays)
                        val target = native.createIdentity(relays, relays)
                        native.createGroup(source.label, SOURCE, emptyList(), null).requireCreatedGroupId()
                        native.createGroup(target.label, TARGET, emptyList(), null).requireCreatedGroupId()
                        val accounts = listOf(source, target)
                        val app =
                            WhiteNoiseAppState(
                                context = context,
                                draftStore = DraftStore.forContext(context),
                                accountIdHexResolver = { ref -> accounts.firstOrNull { it.label == ref }?.accountIdHex },
                                accounts = accounts,
                                activeAccountRef = source.label,
                                initialMarmotRuntime = AppMarmotRuntime(root.path, native),
                                schedulePushWakeRecovery = { false },
                                preferences = context.getSharedPreferences(root.name, Context.MODE_PRIVATE),
                            )
                        exerciseSwitch(app, target.label)
                    }
                } finally {
                    native.shutdownAndClose()
                    context.deleteSharedPreferences(root.name)
                    root.deleteRecursively()
                }
            }
        }

    private suspend fun exerciseSwitch(
        app: WhiteNoiseAppState,
        target: String,
    ) {
        var mounted by mutableStateOf(true)
        compose.setContent { if (mounted) WhiteNoiseTheme { MainShell(appState = app) } }
        try {
            awaitRow(SOURCE)
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag(otherAccountAvatarTag(target), useUnmergedTree = true).performTouchInput { click() }
            awaitRow(TARGET)
            assertEquals(target, app.activeAccountRef)
            compose.onNodeWithText(SOURCE).assertDoesNotExist()
            compose.onNodeWithTag("quick-account-switch-cue").assertDoesNotExist()
            compose.onNodeWithText(TARGET).assertIsDisplayed().performTouchInput { click() }
            compose.mainClock.autoAdvance = true
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag(CONVERSATION_TOP_BAR_TAG)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag(CONVERSATION_TOP_BAR_TAG).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { mounted = false }
            compose.waitForIdle()
            withContext(Dispatchers.Main.immediate) { app.accountSetup.close() }
            app.stopNotificationListenerForAccountTeardown()
            app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
        }
    }

    private fun awaitRow(title: String) {
        compose.waitUntil(10_000) {
            if (!compose.mainClock.autoAdvance) compose.mainClock.advanceTimeByFrame()
            compose.onAllNodes(hasText(title)).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private companion object {
        const val SOURCE = "Source group"
        const val TARGET = "Destination group"
    }
}

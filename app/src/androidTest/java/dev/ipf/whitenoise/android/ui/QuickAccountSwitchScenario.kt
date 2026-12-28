package dev.ipf.whitenoise.android.ui

import android.animation.ValueAnimator
import android.content.Context
import android.provider.Settings
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTouchInput
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.Marmot
import dev.ipf.marmotkit.MarmotAndroid
import dev.ipf.marmotkit.MarmotOptions
import dev.ipf.marmotkit.RelayPolicyFfi
import dev.ipf.marmotkit.marmotDeploymentWhiteNoise
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.ChatFolderPreferences
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.LoopbackNostrRelay
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.requireCreatedGroupId
import dev.ipf.whitenoise.android.state.stopNotificationListenerForAccountTeardown
import dev.ipf.whitenoise.android.ui.account.otherAccountAvatarTag
import dev.ipf.whitenoise.android.ui.chats.chatListFilterChipTag
import dev.ipf.whitenoise.android.ui.conversation.CONVERSATION_TOP_BAR_TAG
import dev.ipf.whitenoise.android.ui.navigation.MainShell
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import java.io.File
import java.util.UUID

/** A real avatar tap, native handoff and first target row tap, with two disposable local identities. */
internal class QuickAccountSwitchScenario(
    private val compose: ComposeContentTestRule,
) {
    /** Stop the Compose clock before selecting the account and drive it one frame at a time. */
    fun exerciseFirstTap(
        usePicker: Boolean,
        fromArchived: Boolean = false,
    ) {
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
                        if (fromArchived) {
                            val archived = native.createGroup(source.label, ARCHIVED, emptyList(), null)
                            native.setGroupArchived(source.label, archived.requireCreatedGroupId(), true)
                        }
                        native.createGroup(target.label, TARGET, emptyList(), null).requireCreatedGroupId()
                        val accounts = listOf(source, target)
                        val app =
                            WhiteNoiseAppState(
                                context = context,
                                draftStore = DraftStore.forContext(context),
                                accountIdHexResolver = { id -> accounts.find { it.label == id }?.accountIdHex },
                                accounts = accounts,
                                activeAccountRef = source.label,
                                initialMarmotRuntime = AppMarmotRuntime(root.path, native),
                                schedulePushWakeRecovery = { false },
                                preferences = context.getSharedPreferences(root.name, Context.MODE_PRIVATE),
                            )
                        withAnimations(context) { exerciseSwitch(app, target.label, usePicker, fromArchived) }
                    }
                } finally {
                    native.shutdownAndClose()
                    context.deleteSharedPreferences(root.name)
                    root.deleteRecursively()
                }
            }
        }
    }

    /** The emulator normally disables animation. Restore the exact previous scale even on failure. */
    private suspend fun withAnimations(
        context: Context,
        exercise: suspend () -> Unit,
    ) {
        val resolver = context.contentResolver
        val scale = Settings.Global.ANIMATOR_DURATION_SCALE
        val previous = Settings.Global.getString(resolver, scale)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
        try {
            check(Settings.Global.putFloat(resolver, scale, 1f))
            compose.waitUntil(5_000) { ValueAnimator.areAnimatorsEnabled() }
            exercise()
        } finally {
            try {
                check(Settings.Global.putString(resolver, scale, previous))
            } finally {
                automation.dropShellPermissionIdentity()
            }
        }
    }

    /** Start in the source account's archive while the target has only active chats. */
    private fun openArchive() {
        val tag = chatListFilterChipTag(ChatFolderPreferences.SYSTEM_FOLDER_ARCHIVED_ID)
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag(tag)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag(tag).assertIsDisplayed().performTouchInput { click() }
        compose.waitUntil(10_000) { compose.onAllNodes(hasText(ARCHIVED)).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(ARCHIVED).assertIsDisplayed()
        compose.onNodeWithText(SOURCE).assertDoesNotExist()
    }

    /** Mounts the shell, selects [target] by tap or long-press picker, and taps its first row frame by frame. */
    private suspend fun exerciseSwitch(
        app: WhiteNoiseAppState,
        target: String,
        usePicker: Boolean,
        fromArchived: Boolean,
    ) {
        var mounted by mutableStateOf(true)
        compose.setContent { if (mounted) WhiteNoiseTheme { MainShell(appState = app) } }
        try {
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasText(SOURCE)).fetchSemanticsNodes().isNotEmpty()
            }
            if (fromArchived) openArchive()
            val avatar = compose.onNodeWithTag(otherAccountAvatarTag(target), useUnmergedTree = true)
            val action =
                if (usePicker) {
                    avatar.performTouchInput { longClick() }
                    compose.onNodeWithTag("profile_switcher.profile.$target").assertIsDisplayed()
                } else {
                    avatar
                }
            compose.mainClock.autoAdvance = false
            action.performTouchInput { click() }
            // Wait for native publication without advancing through a loading frame or a fade.
            compose.waitUntil(10_000) { compose.runOnUiThread { app.activeAccountRef == target } }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(target, app.activeAccountRef)
            compose.onNodeWithText(SOURCE).assertDoesNotExist()
            compose.onNodeWithText(ARCHIVED).assertDoesNotExist()
            compose.onNodeWithTag("quick-account-switch-cue").assertDoesNotExist()
            if (usePicker) compose.onNodeWithTag("profile_switcher.profile.$target").assertDoesNotExist()
            compose.onNodeWithText(TARGET).assertIsDisplayed().performTouchInput { click() }
            compose.mainClock.autoAdvance = true
            val title = hasText(TARGET) and hasAnyAncestor(hasTestTag(CONVERSATION_TOP_BAR_TAG))
            compose.waitUntil(10_000) {
                compose.onAllNodes(title, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNode(title, useUnmergedTree = true).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { mounted = false }
            compose.waitForIdle()
            withContext(NonCancellable) {
                withContext(Dispatchers.Main.immediate) { app.accountSetup.close() }
                app.stopNotificationListenerForAccountTeardown()
                app.mutationsScope.coroutineContext[Job]?.cancelAndJoin()
            }
        }
    }

    private companion object {
        const val SOURCE = "Source group"
        const val ARCHIVED = "Archived source group"
        const val TARGET = "Destination group"
    }
}

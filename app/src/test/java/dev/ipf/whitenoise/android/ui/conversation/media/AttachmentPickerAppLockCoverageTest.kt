package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import dev.ipf.whitenoise.android.mainMotionSource
import dev.ipf.whitenoise.android.ui.conversation.share.PickContactPhoneRow
import dev.ipf.whitenoise.android.ui.navigation.rememberProtectedShellSavedState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Runs the conversation's photo, document and contact launchers through the protected shell's lock
 * disposal. An accepted selection reaches its original account/chat exactly once, never another one.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AttachmentPickerAppLockCoverageTest {
    @get:Rule val composeRule = createComposeRule()

    @Test
    fun conversationPickersShareTheOriginGuardedLauncher() {
        val source = mainMotionSource("ui/conversation/ConversationScreen.kt")
        listOf(
            "val imagePickerLauncher =",
            "val cameraPermissionLauncher =",
            "val contactPickerLauncher =",
            "val locationPermissionLauncher =",
            "val documentPickerLauncher =",
        ).forEach { declaration ->
            val call = extractOriginGuardedCallArgs(source, declaration)
            assertTrue(
                "$declaration must keep its origin across lock disposal",
                call != null,
            )
            assertTrue(
                "$declaration must show a non-empty recovery handler on ActivityNotFoundException",
                call != null && hasNonEmptyLaunchUnavailableHandler(call),
            )
        }
        assertFalse(
            "negative fixture: commented-out or empty onLaunchUnavailable must not pass",
            hasNonEmptyLaunchUnavailableHandler("contract, origin, isCurrent, /* onLaunchUnavailable = {} */"),
        )
        assertFalse(
            "negative fixture: empty onLaunchUnavailable block must not pass",
            hasNonEmptyLaunchUnavailableHandler("contract, origin, isCurrent, onLaunchUnavailable = { }"),
        )
        assertTrue("a full shelf must explain a refused capture", "onRejected =" in source)
    }

    /** Missing contact picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingContactPickerRecoversAndAcceptsLaterLaunch() = contacts().exerciseMissingHandlerThenSuccess()

    /** Missing photo picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingPhotoPickerRecoversAndAcceptsLaterLaunch() = photos().exerciseMissingHandlerThenSuccess()

    /** Missing document picker notifies recovery, clears the failed origin, and lets a later launch succeed. */
    @Test fun missingDocumentPickerRecoversAndAcceptsLaterLaunch() = documents().exerciseMissingHandlerThenSuccess()

    /** A photo selection accepted before lock disposal reaches its chat once after unlock. */
    @Test fun photoResultBeforeLockAttachesOnce() = photos().exercise(PickerOrdering.BeforeLock)

    /** A photo selection delivered while locked waits for unlock and attaches once. */
    @Test fun photoResultWhileLockedAttachesOnce() = photos().exercise(PickerOrdering.WhileLocked)

    /** A photo selection survives saved-state restoration while locked. */
    @Test fun photoResultAfterRestoreAttachesOnce() = photos().exercise(PickerOrdering.RestoredWhileLocked)

    /** A photo selection after a locked account change is not attached to the new account. */
    @Test fun photoResultAfterAccountChangeIsDropped() = photos().exercise(PickerOrdering.AccountChanged)

    /** A photo selection after the screen moved to another chat is not attached there. */
    @Test fun photoResultAfterChatChangeIsDropped() = photos().exercise(PickerOrdering.ChatChanged)

    /** A document selection delivered while locked waits for unlock and attaches once. */
    @Test fun documentResultWhileLockedAttachesOnce() = documents().exercise(PickerOrdering.WhileLocked)

    /** A document selection survives saved-state restoration while locked. */
    @Test fun documentResultAfterRestoreAttachesOnce() = documents().exercise(PickerOrdering.RestoredWhileLocked)

    /** A document selection after a locked account change is not attached to the new account. */
    @Test fun documentResultAfterAccountChangeIsDropped() = documents().exercise(PickerOrdering.AccountChanged)

    /** A contact selection accepted before lock disposal reaches its chat once after unlock. */
    @Test fun contactResultBeforeLockAttachesOnce() = contacts().exercise(PickerOrdering.BeforeLock)

    /** A contact selection delivered while locked waits for unlock and attaches once. */
    @Test fun contactResultWhileLockedAttachesOnce() = contacts().exercise(PickerOrdering.WhileLocked)

    /** A contact selection after the screen moved to another chat is not attached there. */
    @Test fun contactResultAfterChatChangeIsDropped() = contacts().exercise(PickerOrdering.ChatChanged)

    private fun photos() =
        PickerFixture(
            composeRule,
            ActivityResultContracts.PickMultipleVisualMedia(maxItems = 10),
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
            listOf(Uri.parse("content://fixture/photo/1")),
            listOf(Uri.parse("content://fixture/photo/2")),
        )

    private fun documents() =
        PickerFixture(
            composeRule,
            ActivityResultContracts.OpenMultipleDocuments(),
            arrayOf("*/*"),
            listOf(Uri.parse("content://fixture/document/1")),
            listOf(Uri.parse("content://fixture/document/2")),
        )

    private fun contacts() =
        PickerFixture(
            composeRule,
            PickContactPhoneRow(),
            Unit,
            Uri.parse("content://fixture/contact/1"),
            Uri.parse("content://fixture/contact/2"),
        )
}

private val NON_EMPTY_UNAVAILABLE_LAMBDA =
    Regex("""(?<![/\w])onLaunchUnavailable\s*=\s*\{\s*[^}\s]+[^}]*\}""")

private fun extractOriginGuardedCallArgs(
    source: String,
    declaration: String,
): String? {
    val startIndex = source.indexOf(declaration)
    val callHeader = "rememberOriginGuardedResultLauncher("
    val callStart =
        if (startIndex >= 0) {
            source.indexOf(callHeader, startIndex).takeIf { it >= 0 && it - startIndex < 80 }
        } else {
            null
        }
    return callStart?.let { matchedStart ->
        val argsStart = matchedStart + callHeader.length
        var depth = 1
        var i = argsStart
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '(' -> depth += 1
                ')' -> depth -= 1
            }
            i += 1
        }
        if (depth == 0) source.substring(argsStart, i - 1) else null
    }
}

private fun hasNonEmptyLaunchUnavailableHandler(callArgs: String): Boolean {
    val withoutComments =
        callArgs
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")
    return NON_EMPTY_UNAVAILABLE_LAMBDA.containsMatchIn(withoutComments)
}

/** One lock/result ordering for a guarded picker request. */
internal enum class PickerOrdering {
    BeforeLock,
    WhileLocked,
    RestoredWhileLocked,
    AccountChanged,
    ChatChanged,
}

/** Mounts one guarded launcher under the protected-shell saved-state provider and a recording registry. */
private class PickerFixture<I, O>(
    private val composeRule: androidx.compose.ui.test.junit4.ComposeContentTestRule,
    private val contract: ActivityResultContract<I, O>,
    private val input: I,
    private val selection: O,
    private val retrySelection: O,
) {
    private val registry = PickerRegistry()
    private val restoration = StateRestorationTester(composeRule)
    private val locked = mutableStateOf(false)
    private val account = mutableStateOf("picker-account")
    private val chat = mutableStateOf("picker-chat")
    private var launcher: OriginGuardedResultLauncher<I>? = null
    private var accepted = emptyList<String>()
    private var unavailableCount = 0
    private var onUnavailableProbe: (() -> Unit)? = null
    private var composed = false

    /**
     * Proves a failed launch clears its pending origin *before* [onLaunchUnavailable] runs (by forcing
     * a real ActivityResultRegistry callback delivery inside recovery and right afterward), keeps a
     * re-entrant/later launch in another chat isolated, and accepts a distinct retry selection once.
     */
    fun exerciseMissingHandlerThenSuccess() {
        mount()
        // Seed two unanswered launches so ActivityResultRegistry.launchedKeys retains two entries even
        // after the failing launch removes its own key, ensuring dispatchResult truly invokes onResult.
        composeRule.runOnIdle {
            checkNotNull(launcher).launch(input)
            checkNotNull(launcher).launch(input)
        }
        var dispatchedInsideUnavailable = false
        onUnavailableProbe = {
            dispatchedInsideUnavailable = registry.dispatchResult(registry.requestCode, selection)
        }
        registry.failNextLaunches = 1
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        composeRule.runOnIdle {
            assertEquals("missing picker must invoke recovery notice once", 1, unavailableCount)
            assertTrue("registry must actually invoke onResult inside recovery probe", dispatchedInsideUnavailable)
            assertEquals(
                "origin must clear before onLaunchUnavailable so stray results drop",
                emptyList<String>(),
                accepted,
            )
        }
        onUnavailableProbe = null
        // A second stray platform delivery right after recovery must also invoke onResult and be dropped.
        var dispatchedAfterRecovery = false
        composeRule.runOnIdle {
            dispatchedAfterRecovery = registry.dispatchResult(registry.requestCode, selection)
        }
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            assertTrue("registry must actually invoke onResult after recovery", dispatchedAfterRecovery)
            assertEquals(emptyList<String>(), accepted)
        }
        // Switch chats, recompose, and verify a subsequent launch succeeds with a fresh origin and distinct pick.
        composeRule.runOnIdle { chat.value = "other-chat" }
        composeRule.waitForIdle()
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        deliver(retrySelection)
        composeRule.runOnIdle {
            assertEquals(1, unavailableCount)
            assertEquals(listOf(retrySelection.toString()), accepted)
        }
    }

    /** Launches, applies [ordering], unlocks and checks the selection landed only at its origin, once. */
    fun exercise(ordering: PickerOrdering) {
        mount()
        composeRule.runOnIdle { checkNotNull(launcher).launch(input) }
        if (ordering == PickerOrdering.BeforeLock) deliver()
        setLocked(true)
        composeRule.runOnIdle { assertFalse("protected content must be uncomposed", composed) }
        if (ordering == PickerOrdering.RestoredWhileLocked) restoration.emulateSavedInstanceStateRestore()
        composeRule.runOnIdle {
            if (ordering == PickerOrdering.AccountChanged) account.value = "other-account"
            if (ordering == PickerOrdering.ChatChanged) chat.value = "other-chat"
        }
        if (ordering != PickerOrdering.BeforeLock) deliver()
        setLocked(false)
        val dropped = ordering == PickerOrdering.AccountChanged || ordering == PickerOrdering.ChatChanged
        val expected = if (dropped) emptyList() else listOf(selection.toString())
        composeRule.runOnIdle {
            assertTrue(composed)
            assertEquals(expected, accepted)
        }
        // A duplicate platform delivery cannot attach the selection a second time.
        deliver()
        composeRule.runOnIdle { assertEquals(expected, accepted) }
    }

    /** Composes the guarded launcher and its saved selection list under the lock gate. */
    private fun mount() {
        restoration.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                val state = rememberProtectedShellSavedState("picker-account", 4, suspended = locked.value)
                if (!locked.value) {
                    state.holder.SaveableStateProvider(state.key) {
                        androidx.compose.runtime.DisposableEffect(Unit) {
                            composed = true
                            onDispose { composed = false }
                        }
                        var selections by rememberSaveable { mutableStateOf(emptyList<String>()) }
                        launcher =
                            rememberOriginGuardedResultLauncher(
                                contract,
                                "4:${account.value}:${chat.value}",
                                isCurrent = { account.value == "picker-account" },
                                onLaunchUnavailable = {
                                    unavailableCount += 1
                                    onUnavailableProbe?.invoke()
                                },
                            ) { result -> selections = selections + result.toString() }
                        accepted = selections
                    }
                }
            }
        }
    }

    /** Toggles the lock gate and waits for the protected subtree to follow. */
    private fun setLocked(value: Boolean) {
        composeRule.runOnIdle { locked.value = value }
        composeRule.waitForIdle()
    }

    private fun deliver(value: O = selection) {
        composeRule.runOnIdle { registry.dispatchResult(registry.requestCode, value) }
        composeRule.waitForIdle()
    }
}

/** Records the last launched request code so a test can answer it like the platform does. */
private class PickerRegistry :
    ActivityResultRegistry(),
    ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    var requestCode = 0
    var failNextLaunches = 0

    override fun <I, O> onLaunch(
        requestCode: Int,
        contract: ActivityResultContract<I, O>,
        input: I,
        options: ActivityOptionsCompat?,
    ) {
        this.requestCode = requestCode
        if (failNextLaunches > 0) {
            failNextLaunches -= 1
            throw ActivityNotFoundException("No Activity found to handle $contract")
        }
    }
}

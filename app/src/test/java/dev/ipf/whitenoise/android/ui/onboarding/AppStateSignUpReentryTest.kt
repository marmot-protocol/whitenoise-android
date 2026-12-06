package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppProfileSignUp
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Real AppState native adapters and app-root bootstrap re-entry preserve the accepted Sign Up owner. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h780dp-mdpi")
class AppStateSignUpReentryTest {
    @get:Rule val composeRule = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Recreating the root during upload and after publication failure never hides Retry or creates another account. */
    @Suppress("LongMethod", "CyclomaticComplexMethod") // Single native callback/re-entry scenario.
    @Test
    fun resumedBootstrapKeepsAcceptedProfileAttemptVisibleUntilExplicitRetry() {
        val created = AccountSummaryFfi("created", "11".repeat(32), true, false, false, true, false)
        val creations = AtomicInteger()
        val uploads = AtomicInteger()
        val publications = AtomicInteger()
        val uploadEntered = CountDownLatch(1)
        val uploadRelease = CountDownLatch(1)
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (method.name) {
                    "createIdentityWithInitialProfile" -> {
                        creations.incrementAndGet()
                        IdentityCreationResultFfi(
                            created,
                            args!![0] as UserProfileMetadataFfi,
                            AccountSetupReadinessFfi.LOCAL_READY,
                        )
                    }
                    "accountSetupReadiness" -> AccountSetupReadinessFfi.NETWORK_READY
                    "uploadProfileImage" -> {
                        assertEquals("created", args!![0])
                        uploads.incrementAndGet()
                        uploadEntered.countDown()
                        check(uploadRelease.await(10, TimeUnit.SECONDS))
                        "https://images.example/profile.jpg"
                    }
                    "accountRelayLists" ->
                        AccountRelayListsFfi(
                            complete = true,
                            missing = emptyList(),
                            defaultRelays = listOf("wss://relay.example"),
                            bootstrapRelays = emptyList(),
                            nip65 = RelayListFfi(kind = 10_002uL, relays = listOf("wss://relay.example")),
                            inbox = RelayListFfi(kind = 10_050uL, relays = listOf("wss://relay.example")),
                        )
                    "accountNip65Relays" -> listOf("wss://relay.example")
                    "publishUserProfile" -> {
                        assertEquals("created", args!![0])
                        if (publications.incrementAndGet() == 1) error("Synthetic publication failure")
                        Unit
                    }
                    "listAccounts" -> listOf(created)
                    "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                    "setAttachmentDownloadPolicy" -> Unit
                    "randomProfilePseudonym" -> "Quiet Otter"
                    "toString" -> "SignUpNativeTestDouble"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
                }
            } as MarmotInterface
        val app =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                { null },
                emptyList(),
                "",
                initialMarmotRuntime = AppMarmotRuntime(context.cacheDir.resolve("signup-native-test").path, native),
            )
        // Match an already-completed process bootstrap; root recreation must call the real resume path.
        listOf("bootstrapCompleted", "networkNotificationRecoverySuppressed").forEach { field ->
            WhiteNoiseAppState::class.java
                .getDeclaredField(field)
                .apply { isAccessible = true }
                .setBoolean(app, true)
        }
        app.markDefaultNotificationsEnableAttempted()
        app.beginProfileSignUp()
        val controller = checkNotNull(app.pendingProfileSignUp)
        val shell = MainShellStateHolder(app, SavedStateHandle())
        val visible = mutableStateOf(true)
        try {
            composeRule.setContent { WhiteNoiseTheme { if (visible.value) WhiteNoiseApp(app, shell, 0, 0) } }
            composeRule.runOnIdle {
                controller.submit(
                    SignUpProfileDraft(
                        "Alice",
                        "Retained draft",
                        ImageUploadDraft(byteArrayOf(1, 2), "image/jpeg", null, null, null),
                    ),
                )
            }
            waitFor { uploadEntered.count == 0L }
            recreate(visible)
            waitFor { app.phase == AppPhase.Ready }
            assertSame(controller, app.profileSignUpForPresentation)
            composeRule.onNodeWithTag("onboarding.sign_up.name").assertExists()
            uploadRelease.countDown()
            waitFor { controller.stage == SignUpStage.PublishFailed }
            recreate(visible)
            assertSame(controller, app.profileSignUpForPresentation)
            composeRule.onNodeWithTag("onboarding.sign_up.action").assertExists()
            composeRule.runOnIdle { controller.retry() }
            waitFor { controller.stage == SignUpStage.Complete }
            assertNull(app.profileSignUpForPresentation)
            assertEquals(1, creations.get())
            assertEquals(1, uploads.get())
            assertEquals(2, publications.get())
        } finally {
            uploadRelease.countDown()
            composeRule.runOnIdle {
                visible.value = false
                shell.release()
            }
        }
    }

    /** A teardown during the actual adapter's setup wait stops the form without a profile save or second account. */
    @Test
    fun teardownDuringSetupWaitStopsTheFormWithoutPublishing() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.PUBLISHING }
        // A wait that ignored the teardown would expire into PublishFailed instead.
        f.signUp.setupWaitTimeoutMillis = 1_000
        f.controller.submit(SignUpProfileDraft("Alice", "About"))
        idleUntil { f.readinessReads.get() > 0 }
        f.app.wipeInProgress = true
        idleUntil { f.controller.stage == SignUpStage.OwnerChanged || f.controller.stage == SignUpStage.PublishFailed }
        assertEquals(SignUpStage.OwnerChanged, f.controller.stage)
        assertEquals(1, f.creations.get())
        assertEquals(0, f.publications.get())
    }

    /** A profile that differs from the one created with the account is published only once relay setup is ready. */
    @Test
    fun changedProfileIsPublishedOnlyAfterSetupIsReady() {
        // The readiness read runs on an IO thread, so the flag needs a visible write.
        val ready = AtomicBoolean(false)
        val f =
            SetupWaitFixture {
                if (ready.get()) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
        val photo = ImageUploadDraft(byteArrayOf(1, 2), "image/jpeg", null, null, null)
        f.controller.submit(SignUpProfileDraft("Alice", "About", photo))
        idleUntil { f.readinessReads.get() > 0 }
        assertEquals(0, f.publications.get())
        ready.set(true)
        idleUntil { f.controller.stage == SignUpStage.Complete }
        assertEquals(1, f.publications.get())
    }

    /** A teardown that lands while the final readiness read is suspended still blocks the profile save. */
    @Test
    fun teardownDuringTheReadyReadBlocksTheProfileSave() {
        lateinit var f: SetupWaitFixture
        f =
            SetupWaitFixture {
                f.app.wipeInProgress = true
                AccountSetupReadinessFfi.NETWORK_READY
            }
        f.controller.submit(SignUpProfileDraft("Alice", "About"))
        idleUntil { f.controller.stage == SignUpStage.OwnerChanged }
        assertEquals(1, f.creations.get())
        assertEquals(0, f.publications.get())
    }

    /** After the actual adapter's setup wait expires, Retry restarts MDK setup through start() for the same account. */
    @Test
    fun expiredSetupWaitRetryResumesThroughStart() {
        lateinit var f: SetupWaitFixture
        // MDK's background attempts stopped; only start() resumes the journaled setup.
        f =
            SetupWaitFixture {
                if (f.starts.get() == 0) AccountSetupReadinessFfi.PUBLISHING else AccountSetupReadinessFfi.NETWORK_READY
            }
        f.signUp.setupWaitTimeoutMillis = 1_000
        f.controller.submit(SignUpProfileDraft("Alice", "About"))
        idleUntil { f.controller.stage == SignUpStage.PublishFailed }
        assertEquals(0, f.starts.get())
        f.controller.retry()
        idleUntil { f.controller.stage == SignUpStage.Complete }
        assertEquals(1, f.starts.get())
        assertEquals(1, f.creations.get())
        assertEquals(0, f.publications.get())
    }

    /** Ordinary sign-up ends a prepared first-run entry, so a later sign-out returns to Welcome. */
    @Test
    fun ordinarySignUpEndsPreparedFirstRunEntry() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        runBlocking { f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" } }
        assertEquals("Quiet Otter", f.app.firstRunChats.nickname)
        f.controller.submit(SignUpProfileDraft("Alice", "About"))
        idleUntil { f.controller.stage == SignUpStage.Complete }
        assertEquals("created", f.app.activeAccountRef)
        assertNull(f.app.firstRunChats.nickname)
        assertNull(f.app.preferences.getString(FirstRunChats.NICKNAME, null))
        assertTrue(f.app.preferences.getBoolean(FirstRunChats.COMPLETE, false))
        assertEquals(1, f.creations.get())
    }

    /** First-run setup publishes its suggested name as an active identity, then ends entry and opens Chats. */
    @Test
    fun firstRunSetupOpensChatsWithoutAWait() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        runBlocking { f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" } }
        val preferences = f.app.preferences
        assertTrue(preferences.edit().remove(WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY).commit())
        var savedOwnerAtActivation: String? = null
        val listener =
            SharedPreferences.OnSharedPreferenceChangeListener { touched, key ->
                if (key == WhiteNoiseAppState.ACTIVE_ACCOUNT_KEY) {
                    savedOwnerAtActivation = touched.getString(FirstRunChats.CREATED, null)
                }
            }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        try {
            f.app.startFirstRunSetup()
            idleUntil { f.app.firstRunChats.nickname == null }
        } finally {
            preferences.unregisterOnSharedPreferenceChangeListener(listener)
        }
        assertEquals(AppPhase.Ready, f.app.phase)
        assertEquals("created", f.app.activeAccountRef)
        assertEquals("created", savedOwnerAtActivation)
        assertTrue(f.app.preferences.getBoolean(FirstRunChats.COMPLETE, false))
        assertEquals(1, f.creations.get())
        assertEquals(0, f.readinessReads.get())
    }

    /** A personal invite shows Welcome, and leaving it opens first-run Chats without creating the suggested account. */
    @Test
    fun cancelledPersonalInviteNeverStartsFirstRunSetup() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        runBlocking { f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" } }
        // The fixture opens the sign-up form; close it so the route shows Welcome.
        f.app.dismissProfileSignUp()
        val invite = mutableStateOf(true)
        composeRule.setContent { WhiteNoiseTheme { OnboardingRoute(f.app, invite.value) { invite.value = false } } }
        composeRule.waitForIdle()
        composeRule.runOnIdle { invite.value = false }
        settle()
        assertEquals(0, f.creations.get())
        assertFalse(f.app.firstRunChats.started)
        assertEquals("Quiet Otter", f.app.firstRunChats.nickname)
    }

    /** Recreating first-run Chats' Sign in page after a failed setup creates nothing; only Retry would. */
    @Test
    fun restoredSignInPageNeverStartsFirstRunSetup() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        val setup = f.app.firstRunChats
        runBlocking {
            setup.prepare(freshInstall = true) { "Quiet Otter" }
            assertFalse(setup.connect { error("Offline") })
        }
        f.app.dismissProfileSignUp()
        val restoration = StateRestorationTester(composeRule)
        restoration.setContent { WhiteNoiseTheme { OnboardingRoute(f.app, false) {} } }
        composeRule.onNodeWithText(context.getString(R.string.first_run_sign_in_existing)).performClick()
        composeRule.waitForIdle()
        restoration.emulateSavedInstanceStateRestore()
        settle()
        assertEquals(0, f.creations.get())
        assertFalse(setup.connecting)
        assertTrue(setup.failed)
    }

    /** First-run Chats and its Sign in page create nothing; the first tap on Share creates the account once. */
    @Test
    fun firstRunChatsCreatesTheAccountOnlyOnShare() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        val setup = f.app.firstRunChats
        runBlocking { setup.prepare(freshInstall = true) { "Quiet Otter" } }
        f.app.dismissProfileSignUp()
        var back: OnBackPressedDispatcher? = null
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            WhiteNoiseTheme { OnboardingRoute(f.app, false) {} }
        }
        composeRule.onNodeWithText(context.getString(R.string.first_run_sign_in_existing)).performClick()
        settle()
        composeRule.runOnIdle { checkNotNull(back).onBackPressed() }
        settle()
        assertEquals(0, f.creations.get())
        assertFalse(setup.started)

        composeRule.onNodeWithText(context.getString(R.string.first_run_share_contact)).performClick()
        idleUntil { setup.nickname == null }
        assertEquals(1, f.creations.get())
        assertEquals("ShareProfile", setup.pendingAction)
    }

    /** Gives a wrongly started creation time to reach the native double before a negative assertion. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /** The real adapter over a native double whose setup readiness each test scripts. */
    private inner class SetupWaitFixture(
        private val readiness: () -> AccountSetupReadinessFfi,
    ) {
        val creations = AtomicInteger()
        val readinessReads = AtomicInteger()
        val starts = AtomicInteger()
        val publications = AtomicInteger()
        val app: WhiteNoiseAppState
        val signUp: AppProfileSignUp
        val controller: SignUpController

        init {
            val created = AccountSummaryFfi("created", "11".repeat(32), true, false, false, true, false)
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "createIdentityWithInitialProfile" -> {
                            creations.incrementAndGet()
                            IdentityCreationResultFfi(
                                created,
                                args!![0] as UserProfileMetadataFfi,
                                AccountSetupReadinessFfi.LOCAL_READY,
                            )
                        }
                        "accountSetupReadiness" -> readinessReads.incrementAndGet().let { readiness() }
                        "start" -> starts.incrementAndGet().let { Unit }
                        "uploadProfileImage" -> "https://images.example/profile.jpg"
                        "publishUserProfile" -> publications.incrementAndGet().let { Unit }
                        "accountRelayLists" ->
                            AccountRelayListsFfi(
                                complete = true,
                                missing = emptyList(),
                                defaultRelays = listOf("wss://relay.example"),
                                bootstrapRelays = emptyList(),
                                nip65 = RelayListFfi(kind = 10_002uL, relays = listOf("wss://relay.example")),
                                inbox = RelayListFfi(kind = 10_050uL, relays = listOf("wss://relay.example")),
                            )
                        "accountNip65Relays" -> listOf("wss://relay.example")
                        "listAccounts" -> listOf(created)
                        "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                        "setAttachmentDownloadPolicy" -> Unit
                        "toString" -> "SetupWaitTestDouble"
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === args?.firstOrNull()
                        else -> throw UnsupportedOperationException("Unused native test call: ${method.name}")
                    }
                } as MarmotInterface
            app =
                WhiteNoiseAppState(
                    context,
                    DraftStore.forContext(context),
                    { null },
                    emptyList(),
                    // A fresh install has no active account; first-run setup captures that null owner.
                    null,
                    initialMarmotRuntime = AppMarmotRuntime(context.cacheDir.resolve("signup-wait-test").path, native),
                )
            WhiteNoiseAppState::class.java
                .getDeclaredField("bootstrapCompleted")
                .apply { isAccessible = true }
                .setBoolean(app, true)
            signUp =
                WhiteNoiseAppState::class.java
                    .getDeclaredField("profileSignUp")
                    .apply { isAccessible = true }
                    .get(app) as AppProfileSignUp
            app.beginProfileSignUp()
            controller = checkNotNull(app.pendingProfileSignUp)
        }
    }

    /** The actual adapter's destructive-operation flag rejects creation before accessing native state. */
    @Test fun wipeInProgressBlocksActualCreationAdapter() {
        var nativeAccess = 0
        val app =
            WhiteNoiseAppState(
                context,
                DraftStore.forContext(context),
                { null },
                emptyList(),
                "",
                marmotAccessObserver = { nativeAccess++ },
            )
        app.beginProfileSignUp()
        app.wipeInProgress = true
        checkNotNull(app.pendingProfileSignUp).submit(SignUpProfileDraft("Local", ""))
        assertEquals(SignUpStage.Editing, app.pendingProfileSignUp?.stage)
        assertNull(app.profileSignUpForPresentation)
        assertEquals(0, nativeAccess)
    }

    /** Remove/recreate the real root without replacing the app-owned state holder. */
    private fun recreate(visible: androidx.compose.runtime.MutableState<Boolean>) {
        composeRule.runOnIdle { visible.value = false }
        composeRule.waitForIdle()
        composeRule.runOnIdle { visible.value = true }
        composeRule.waitForIdle()
    }

    /** Advances the paused main looper, so the wait's poll delays fire, while IO-side adapter work completes. */
    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not reached" }
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /** Native adapters run on IO while their owner completions return to the real main looper. */
    private fun waitFor(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            condition()
        }
    }
}

private const val SETTLE_ROUNDS = 20

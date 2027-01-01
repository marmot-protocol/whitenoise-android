package dev.ipf.whitenoise.android.ui.onboarding

import android.content.Context
import android.content.SharedPreferences
import android.os.Looper
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayEndpointClassificationFfi
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppPhase
import dev.ipf.whitenoise.android.state.AppProfileSignUp
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.FirstRunChats
import dev.ipf.whitenoise.android.state.SignUpProfileNotice
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.signUpProfileDelivery
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.WhiteNoiseApp
import dev.ipf.whitenoise.android.ui.chats.WelcomeAction
import dev.ipf.whitenoise.android.ui.navigation.MainShellStateHolder
import dev.ipf.whitenoise.android.ui.profile.ProfileEditDraft
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    /** Chats opens while the photo still uploads; recreating the root keeps its Retry and makes no other account. */
    @Suppress("LongMethod", "CyclomaticComplexMethod") // Single native callback/re-entry scenario.
    @Test
    fun chatsOpensBeforeThePhotoIsPublishedAndKeepsItsRetry() {
        val created = UiOtherFixtures.account("created", "11".repeat(32))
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
                    "userProfile" -> null
                    "publishUserProfileUsingAccountRelays" -> {
                        assertEquals("created", args!![0])
                        if (publications.incrementAndGet() == 1) error("Synthetic publication failure")
                        UiOtherFixtures.publishedProfile(args)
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
            assertEquals(SignUpStage.Complete, controller.stage)
            assertNull(app.profileSignUpForPresentation)
            waitFor { app.phase == AppPhase.Ready }
            recreate(visible)
            composeRule.onNodeWithTag("onboarding.sign_up.name").assertDoesNotExist()
            assertNull(app.signUpProfileDelivery.notice(created.accountIdHex))
            uploadRelease.countDown()
            waitFor { app.signUpProfileDelivery.notice(created.accountIdHex) == SignUpProfileNotice.Retry }
            recreate(visible)
            composeRule.runOnIdle { app.signUpProfileDelivery.retry(created.accountIdHex) }
            waitFor { publications.get() == 2 }
            waitFor { app.signUpProfileDelivery.notice(created.accountIdHex) == null }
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

    /** With relay setup held and no photo, the form ends for the new account and publishes nothing. */
    @Test fun theFormEndsWhileRelaySetupIsHeld() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.PUBLISHING }
        f.controller.submit(SignUpProfileDraft("Alice", "About"))
        idleUntil { f.controller.stage == SignUpStage.Complete }
        assertEquals(AppPhase.Ready, f.app.phase)
        assertEquals("created", f.app.activeAccountRef)
        idleUntil { f.readinessReads.get() > 0 }
        assertEquals(1, f.creations.get())
        assertEquals(0, f.publications.get())
    }

    /** Nothing is read or sent while an account is being wiped; the photo follows once that ended. */
    @Test fun teardownDuringTheSetupWaitHoldsThePhotoBack() {
        val ready = AtomicBoolean(false)
        val f =
            SetupWaitFixture {
                if (ready.get()) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
        f.controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { f.readinessReads.get() > 0 }
        f.app.wipeInProgress = true
        ready.set(true)
        letWorkersRun()
        assertEquals(0, f.publications.get())
        f.app.wipeInProgress = false
        idleUntil { f.publications.get() == 1 }
    }

    /** A profile edit that is still being saved goes first, so the photo is added to it instead of replacing it. */
    @Test fun thePhotoWaitsForAProfileEditBeingSaved() {
        val ready = AtomicBoolean(false)
        val f =
            SetupWaitFixture {
                if (ready.get()) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
        f.controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { f.readinessReads.get() > 0 }
        val saved = CompletableDeferred<UserProfileMetadataFfi>()
        val edit = ProfileEditDraft(displayName = "Alicia")
        val intent = checkNotNull(f.app.profileSave.capture(f.app.profileSave.owner))
        assertTrue(f.app.profileSave.submit(intent, ProfileEditDraft(), edit, edit.metadata()) { saved.await() })
        ready.set(true)
        letWorkersRun()
        assertEquals(0, f.publications.get())
        saved.complete(edit.metadata())
        idleUntil { f.publications.get() == 1 }
    }

    /** An edit saved while the photo is being published waits for it, and then keeps the photo. */
    @Test fun anEditSavedWhileThePhotoGoesOutKeepsThePhoto() {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        val release = CountDownLatch(1)
        f.beforePublish = { release.await(5, TimeUnit.SECONDS) }
        f.controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        try {
            idleUntil { f.publications.get() == 1 }
            val shown = ProfileEditDraft(displayName = "Alice", about = "About")
            val edit = shown.copy(about = "Edited")
            val intent = checkNotNull(f.app.profileSave.capture(f.app.profileSave.owner))
            assertTrue(f.app.profileSave.submit(intent, shown, edit, edit.metadata(), publish = null))
            letWorkersRun()
            assertNull(f.editPublication)
        } finally {
            release.countDown()
        }
        idleUntil { f.editPublication != null }
        assertEquals("Edited", f.editPublication?.about)
        assertEquals("https://images.example/profile.jpg", f.editPublication?.picture)
    }

    /** A photo is published only once relay setup is ready, also when another account is active by then. */
    @Test fun thePhotoIsPublishedForItsAccountOnlyAfterSetupIsReady() {
        // The readiness read runs on an IO thread, so the flag needs a visible write.
        val ready = AtomicBoolean(false)
        val f =
            SetupWaitFixture {
                if (ready.get()) AccountSetupReadinessFfi.NETWORK_READY else AccountSetupReadinessFfi.PUBLISHING
            }
        f.controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { f.readinessReads.get() > 0 }
        assertEquals(0, f.publications.get())
        WhiteNoiseAppState::class.java
            .getDeclaredMethod("setActiveAccountRef", String::class.java)
            .apply { isAccessible = true }
            .invoke(f.app, "other")
        ready.set(true)
        idleUntil { f.publications.get() == 1 }
        assertEquals("created", f.publishedAccount)
    }

    /** After the setup wait expires, MDK's setup is restarted through start() without the user or a new account. */
    @Test fun expiredSetupWaitRestartsSetupByItself() {
        lateinit var f: SetupWaitFixture
        // MDK's background attempts stopped; only start() resumes the journaled setup.
        f =
            SetupWaitFixture {
                if (f.starts.get() == 0) AccountSetupReadinessFfi.PUBLISHING else AccountSetupReadinessFfi.NETWORK_READY
            }
        f.signUp.setupWaitTimeoutMillis = 1_000
        f.controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { f.publications.get() == 1 }
        assertEquals(1, f.starts.get())
        assertEquals(1, f.creations.get())
    }

    /** Ordinary sign-up ends a prepared first-run entry, so a later sign-out returns to Welcome. */
    @Test fun ordinarySignUpEndsPreparedFirstRunEntry() =
        runTest {
            val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
            f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" }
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
    @Test fun firstRunSetupOpensChatsWithoutAWait() =
        runTest {
            val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
            f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" }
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
                f.app.startFirstRunSetup(limit = false)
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

    /** Recreating first-run Chats' Sign in page after a failed setup creates nothing; only Retry would. */
    @Test fun restoredSignInPageNeverStartsFirstRunSetup() =
        runTest {
            val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
            val setup = f.app.firstRunChats
            setup.prepare(freshInstall = true) { "Quiet Otter" }
            assertFalse(setup.connect { error("Offline") })
            f.app.dismissProfileSignUp()
            val restoration = StateRestorationTester(composeRule)
            restoration.setContent { WhiteNoiseTheme { OnboardingRoute(f.app) } }
            composeRule.onNodeWithText(context.getString(R.string.first_run_sign_in_existing)).performClick()
            composeRule.waitForIdle()
            restoration.emulateSavedInstanceStateRestore()
            settle()
            assertEquals(0, f.creations.get())
            assertFalse(setup.connecting)
            assertTrue(setup.failed)
        }

    /** First-run Chats and its Sign in page create nothing; the first tap on Share creates the account once. */
    @Test fun firstRunChatsCreatesTheAccountOnlyOnShare() =
        runTest {
            val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
            val setup = f.app.firstRunChats
            setup.prepare(freshInstall = true) { "Quiet Otter" }
            f.app.dismissProfileSignUp()
            var back: OnBackPressedDispatcher? = null
            composeRule.setContent {
                back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
                WhiteNoiseTheme { OnboardingRoute(f.app) }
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

    /** Back leaves Connect your agent, so a Copy or Share press released before the next frame creates nothing. */
    @Test fun anAgentPressAfterBackCreatesNothing() {
        pressAfterBack("first_run.agent", "ai_agents.copy_setup_prompt", "ai_agents.share_setup_prompt")
    }

    /** Back leaves Find people, so a press released before the next frame creates nothing. */
    @Test fun aFindPressAfterBackCreatesNothing() = pressAfterBack("first_run.find", "first_run.search_by_name")

    /** Opens the page of [row], then delivers Back and presses of the still drawn [buttons] before the next frame. */
    private fun pressAfterBack(
        row: String,
        vararg buttons: String,
    ) = runTest {
        val f = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
        f.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" }
        f.app.dismissProfileSignUp()
        var back: OnBackPressedDispatcher? = null
        composeRule.setContent {
            back = LocalOnBackPressedDispatcherOwner.current?.onBackPressedDispatcher
            WhiteNoiseTheme { OnboardingRoute(f.app) }
        }
        composeRule.onNodeWithTag(row).performClick()
        val nodes = buttons.map { composeRule.onNodeWithTag(it).fetchSemanticsNode() }
        composeRule.runOnIdle {
            checkNotNull(back).onBackPressed()
            nodes.forEach { checkNotNull(it.config[SemanticsActions.OnClick].action)() }
        }
        settle()
        assertEquals(0, f.creations.get())
        assertFalse(f.app.firstRunChats.started)
    }

    /** After a failed setup the Retry row names the agent, creates one account and keeps the tap for AI agents. */
    @Test fun retryAfterAFailureKeepsThePromptTap() = retryOpensTheAgentPage(restarted = false)

    /** Cold Retry keeps the restricted submission but never replays a prompt tap that could copy or share. */
    @Test fun retryAfterARestartForgetsThePromptTap() = retryOpensTheAgentPage(restarted = true)

    /** Fails the setup a Copy tap started, reads the saved attempt again when [restarted], and presses Retry. */
    private fun retryOpensTheAgentPage(restarted: Boolean) =
        runTest {
            val failed = SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY }
            failed.app.firstRunChats.prepare(freshInstall = true) { "Quiet Otter" }
            failed.app.firstRunChats.queue(WelcomeAction.ConnectAgent.name, prompt = AgentPromptAction.Copy)
            assertFalse(failed.app.firstRunChats.connect(restricted = true) { error("Offline") })
            val f = if (restarted) SetupWaitFixture { AccountSetupReadinessFfi.NETWORK_READY } else failed
            val setup = f.app.firstRunChats
            setup.prepare(freshInstall = false) { error("The saved name is used") }
            f.app.dismissProfileSignUp()
            composeRule.setContent { WhiteNoiseTheme { OnboardingRoute(f.app) } }
            composeRule.onNodeWithTag("first_run.retry").assertTextEquals("Retry", "Connect your agent").performClick()
            idleUntil { setup.nickname == null }
            assertEquals(1, f.creations.get())
            assertEquals("created", f.app.activeAccountRef)
            assertEquals(WelcomeAction.ConnectAgent.name, setup.pendingAction)
            assertTrue(f.submittedRestriction.get())
            assertEquals(if (restarted) null else AgentPromptAction.Copy, setup.promptTap.action)
        }

    /** Runs pending main-looper and frame work so a wrongly started setup sets its flags before a negative check. */
    private fun settle() {
        repeat(SETTLE_ROUNDS) {
            composeRule.waitForIdle()
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
        }
    }

    /**
     * Gives the main looper and the IO workers time for work that must not happen. [settle] would wait two seconds a
     * round while a native call is held.
     */
    private fun letWorkersRun() {
        repeat(SETTLE_ROUNDS) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /** The real adapter over a native double whose setup readiness each test scripts. */
    private inner class SetupWaitFixture(
        private val readiness: () -> AccountSetupReadinessFfi,
    ) {
        val creations = AtomicInteger()
        val submittedRestriction = AtomicBoolean()
        val readinessReads = AtomicInteger()
        val starts = AtomicInteger()
        val publications = AtomicInteger()

        @Volatile var publishedAccount: String? = null

        /** Runs inside the native publication of the photo, before it counts as published. */
        @Volatile var beforePublish: () -> Unit = {}

        /** The profile native last accepted from sign-up, which reads then return. */
        @Volatile var storedProfile: UserProfileMetadataFfi? = null

        /** The profile Edit Profile last sent. */
        @Volatile var editPublication: UserProfileMetadataFfi? = null
        val app: WhiteNoiseAppState
        val signUp: AppProfileSignUp
        val controller: SignUpController

        init {
            val created = UiOtherFixtures.account("created", "11".repeat(32))
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "createIdentityWithInitialProfile" -> {
                            creations.incrementAndGet()
                            submittedRestriction.set(args!![4] as Boolean)
                            val profile = args[0] as UserProfileMetadataFfi
                            IdentityCreationResultFfi(created, profile, AccountSetupReadinessFfi.LOCAL_READY)
                        }
                        "accountSetupReadiness" -> readinessReads.incrementAndGet().let { readiness() }
                        "start" -> starts.incrementAndGet().let { Unit }
                        "uploadProfileImage" -> "https://images.example/profile.jpg"
                        "userProfile" -> storedProfile
                        "publishUserProfileUsingAccountRelays" -> {
                            publishedAccount = args!![0] as String
                            publications.incrementAndGet()
                            beforePublish()
                            UiOtherFixtures.publishedProfile(args).also { storedProfile = it }
                        }
                        "publishUserProfile" ->
                            UiOtherFixtures.publishedProfile(args!!).also { editPublication = it }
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
                        "classifyRelayEndpoints" -> emptyList<RelayEndpointClassificationFfi>()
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
        composeRule.runOnIdle { visible.value = true }
        composeRule.waitForIdle()
    }

    /**
     * Advances the paused main looper, so the wait's poll delays fire, while IO-side adapter work completes. It also
     * announces state changes, which a composition does in the app but nothing does in a test without one.
     */
    private fun idleUntil(condition: () -> Boolean) {
        composeRule.waitUntil(5_000) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(50))
            condition()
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
private val PHOTO = ImageUploadDraft(byteArrayOf(1, 2), "image/jpeg", null, null, null)

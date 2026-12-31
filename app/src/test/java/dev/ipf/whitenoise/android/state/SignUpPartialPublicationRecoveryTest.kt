package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountRelayListsFfi
import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.RelayListFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.UiOtherFixtures
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpStage
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

private const val IDLE_TIMEOUT_MILLIS = 5_000L
private val PHOTO = ImageUploadDraft(byteArrayOf(1, 2), "image/jpeg", null, null, null)

/**
 * A new account's choice to keep setup off public indexers reaches MDK on every creation attempt, and a setup that
 * stalls part way through publication resumes through MDK, which saved the choice, instead of a second creation.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SignUpPartialPublicationRecoveryTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** Both native creation calls carry the choice and leave it off when none is given. */
    @Test
    fun creationCallsCarryTheChoice() =
        runTest {
            val profile = UserProfileMetadataFfi("Alice", "Alice", null, null, null, null, null)
            val created = UiOtherFixtures.account("created", "11".repeat(32))
            val choices = mutableListOf<Pair<String, Any?>>()
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { _, method, arguments ->
                    // The last argument of a suspend call is its continuation, so the choice comes just before it.
                    choices += method.name to arguments!![arguments.size - 2]
                    when (method.name) {
                        "createIdentity" -> created
                        "createIdentityWithInitialProfile" ->
                            IdentityCreationResultFfi(created, profile, AccountSetupReadinessFfi.LOCAL_READY)
                        else -> error("Unexpected native call: ${method.name}")
                    }
                } as MarmotInterface
            native.createIdentityWithBootstrapRelays(selectedRelaysOnly = true)
            native.createNamedIdentity(profile, selectedRelaysOnly = true)
            native.createIdentityWithBootstrapRelays()
            native.createNamedIdentity(profile)
            assertEquals(
                listOf(
                    "createIdentity" to true,
                    "createIdentityWithInitialProfile" to true,
                    "createIdentity" to false,
                    "createIdentityWithInitialProfile" to false,
                ),
                choices,
            )
        }

    /**
     * A restricted sign-up keeps its choice when the first creation fails and the person submits again. When relay
     * publication then stalls, the setup restarts through MDK's `start()`, which resumes with the saved choice,
     * and never through a second creation that could carry another one.
     */
    @Test
    fun restrictedSignUpKeepsItsChoiceThroughRetryAndStalledPublication() {
        lateinit var f: Fixture
        f =
            Fixture(failFirstCreation = true) {
                if (f.starts.get() == 0) AccountSetupReadinessFfi.PUBLISHING else AccountSetupReadinessFfi.NETWORK_READY
            }
        f.signUp.setupWaitTimeoutMillis = 1_000
        f.signUp.begin(selectedRelaysOnly = true)
        val controller = checkNotNull(f.app.pendingProfileSignUp)
        controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { controller.stage == SignUpStage.CreateFailed }
        controller.submit(SignUpProfileDraft("Alice", "About", PHOTO))
        idleUntil { f.publications.get() == 1 }
        assertEquals(listOf(true, true), f.creationChoices.toList())
        assertEquals(1, f.starts.get())
    }

    /** Cancelling a restricted draft must not narrow a different profile's default setup. */
    @Test
    fun cancelledDraftDoesNotSetTheNextAccountsChoice() {
        val f = Fixture { AccountSetupReadinessFfi.NETWORK_READY }
        f.signUp.begin(selectedRelaysOnly = true)
        assertTrue(f.signUp.dismiss())
        f.signUp.begin()
        checkNotNull(f.app.pendingProfileSignUp).submit(SignUpProfileDraft("Bob", "About", PHOTO))
        idleUntil { f.creationChoices.isNotEmpty() }
        assertEquals(listOf(false), f.creationChoices.toList())
    }

    /** The legacy no-profile creation carries the choice to MDK too. */
    @Test
    fun directCreationCarriesTheChoice() {
        val f = Fixture { AccountSetupReadinessFfi.NETWORK_READY }
        f.app.mutationsScope.launch { f.signUp.createIdentityWithoutProfile(selectedRelaysOnly = true) }
        idleUntil { f.creationChoices.isNotEmpty() }
        assertEquals(listOf(true), f.creationChoices.toList())
        assertEquals(1, f.creations.get())
    }

    /**
     * Advances the paused main looper, so the setup wait's poll delays fire, while IO-side adapter work completes,
     * and announces state changes, which a composition does in the app but nothing does without one.
     */
    private fun idleUntil(condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + IDLE_TIMEOUT_MILLIS
        while (!condition()) {
            check(System.currentTimeMillis() < deadline) { "Condition not met within $IDLE_TIMEOUT_MILLIS ms" }
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50))
            Thread.sleep(10)
        }
    }

    /** The real sign-up adapter over a native double whose creation outcome and setup readiness a test scripts. */
    private inner class Fixture(
        failFirstCreation: Boolean = false,
        private val readiness: () -> AccountSetupReadinessFfi,
    ) {
        val creations = AtomicInteger()
        val starts = AtomicInteger()
        val publications = AtomicInteger()

        /** The selected-relays-only choice each native creation call carried, in order. */
        val creationChoices = ConcurrentLinkedQueue<Boolean>()
        val app: WhiteNoiseAppState
        val signUp: AppProfileSignUp

        init {
            val created = UiOtherFixtures.account("created", "11".repeat(32))
            var storedProfile: UserProfileMetadataFfi? = null
            val native =
                Proxy.newProxyInstance(
                    MarmotInterface::class.java.classLoader,
                    arrayOf(MarmotInterface::class.java),
                ) { proxy, method, args ->
                    when (method.name) {
                        "createIdentity", "createIdentityWithInitialProfile" -> {
                            creationChoices += args!![args.size - 2] as Boolean
                            if (creations.incrementAndGet() == 1 && failFirstCreation) {
                                error("Synthetic creation failure")
                            }
                            if (method.name == "createIdentity") {
                                created
                            } else {
                                IdentityCreationResultFfi(
                                    created,
                                    args[0] as UserProfileMetadataFfi,
                                    AccountSetupReadinessFfi.LOCAL_READY,
                                )
                            }
                        }
                        "accountSetupReadiness" -> readiness()
                        "start" -> starts.incrementAndGet().let { Unit }
                        "uploadProfileImage" -> "https://images.example/profile.jpg"
                        "userProfile" -> storedProfile
                        "publishUserProfileUsingAccountRelays" -> {
                            publications.incrementAndGet()
                            UiOtherFixtures.publishedProfile(args!!).also { storedProfile = it }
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
                        "listAccounts" -> listOf(created)
                        "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                        "setAttachmentDownloadPolicy" -> Unit
                        "toString" -> "SignUpRelayChoiceTestDouble"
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
                    null,
                    initialMarmotRuntime =
                        AppMarmotRuntime(context.cacheDir.resolve("signup-choice-test").path, native),
                )
            WhiteNoiseAppState::class.java
                .getDeclaredField("bootstrapCompleted")
                .apply { isAccessible = true }
                .setBoolean(app, true)
            signUp = app.profileSignUp
        }
    }
}

package dev.ipf.whitenoise.android.state

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Looper
import dev.ipf.marmotkit.AccountSetupReadinessFfi
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.AttachmentDownloadPolicyFfi
import dev.ipf.marmotkit.IdentityCreationResultFfi
import dev.ipf.marmotkit.LocalCleanupReportFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.OnboardingSnapshotFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.marmotkit.WipeOutcomeFfi
import dev.ipf.whitenoise.android.notifications.PushTokenKeyRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resumeWithException

/** Encrypted contact records and a runtime whose account list follows a wipe or reimport. */
internal abstract class ContactDetailsResidueFixture {
    @get:Rule
    val pushTokenKey = PushTokenKeyRule()

    protected val leaving = "account-a"
    protected val staying = "account-a2"
    protected val privateContact = "ab".repeat(32)
    protected var wiped = false
    protected var amberOnboardingFailure: (() -> Throwable)? = null
    protected var amberOnboarding: ((String) -> OnboardingSnapshotFfi)? = null
    protected var createdAccount: AccountSummaryFfi? = null
    protected var onAccountInventory: (() -> Unit)? = null
    protected var inventoryUnavailable = false
    protected val application: Application = RuntimeEnvironment.getApplication()
    protected var failDetailCommits = false
    protected var failMarkCommits = false
    private val context: Context =
        object : ContextWrapper(application) {
            /** Returns this wrapper so store helpers see the failable preferences override. */
            override fun getApplicationContext(): Context = this

            /** Wraps the contact-details and agent-mark preferences so tests can inject commit failures. */
            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences {
                val delegate = super.getSharedPreferences(name, mode)
                return when (name) {
                    ContactDetailsSecureStore.SECURE_PREFERENCES_NAME -> failableCommits(delegate) { failDetailCommits }
                    MyAgentsStore.PREFS_NAME -> failableCommits(delegate) { failMarkCommits }
                    else -> delegate
                }
            }
        }

    /** Installs a deterministic AES test key provider for encrypted contact stores. */
    @Before
    fun installKeys() {
        val provider =
            object : SecureStoreKeyProvider {
                /** Supplies a fixed 256-bit AES key for deterministic Robolectric store tests. */
                override fun secretKey(): SecretKey = SecretKeySpec(ByteArray(32) { 7 }, "AES")
            }
        ContactDetailsSecureStore.installKeyProvider(provider)
        ContactPictureStore.installKeyProvider(provider)
    }

    /** Clears the test key provider after each test. */
    @After
    fun restoreKeys() {
        ContactDetailsSecureStore.installKeyProvider(null)
        ContactPictureStore.installKeyProvider(null)
    }

    /** Writes the record a wipe commits before native removal, leaving removal unconfirmed. */
    protected fun recordUnconfirmedWipe(
        state: WhiteNoiseAppState,
        lastProfile: Boolean = false,
    ) {
        val record =
            buildPreparedAccountWipeCleanup(null, leaving, account(leaving).accountIdHex, owed = false)
                .copy(fcmTokenDelete = lastProfile)
        assertTrue(state.accountWipeCleanupJournal().record(record))
    }

    /** Seeds a nickname, note, and encrypted picture file for [account]. */
    protected fun seed(
        state: WhiteNoiseAppState,
        account: String,
    ) = assertTrue(
        state.contactPictureStore.save(
            account,
            privateContact,
            "Nickname $account",
            "Note $account",
            ContactPictureChange.Replace(contactPicturePng(Color.RED)),
        ) { true },
    )

    /** Returns the on-disk encrypted picture directory for [account]. */
    protected fun pictureDirectory(
        state: WhiteNoiseAppState,
        account: String,
    ): File {
        val reference = checkNotNull(state.contactPictureStore.reference(account, privateContact))
        val directory = File(application.noBackupFilesDir, "contact-pictures/${reference.owner}")
        assertTrue(directory.isDirectory)
        return directory
    }

    /** Asserts that [account]'s nickname, note, and picture reference remain stored. */
    protected fun assertKept(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val store = state.contactPictureStore.detailsStore
        assertEquals("Nickname $account", ContactNicknamePreferences.readNickname(store, account, privateContact))
        assertEquals("Note $account", ContactNotesPreferences.readNotes(store, account, privateContact))
        assertNotNull(state.contactPictureStore.reference(account, privateContact))
    }

    /** Asserts that [account]'s nickname, note, and picture reference are absent. */
    protected fun assertRemoved(
        state: WhiteNoiseAppState,
        account: String,
    ) {
        val store = state.contactPictureStore.detailsStore
        assertNull(ContactNicknamePreferences.readNickname(store, account, privateContact))
        assertNull(ContactNotesPreferences.readNotes(store, account, privateContact))
        assertNull(state.contactPictureStore.reference(account, privateContact))
    }

    /** Builds a [WhiteNoiseAppState] backed by the failable-commit test context and the fake engine. */
    protected fun appState(
        active: String? = staying,
        identityLoginCalls: IdentityLoginCalls? = null,
    ) = WhiteNoiseAppState(
        context = context,
        draftStore = DraftStore.forContext(context),
        accountIdHexResolver = { null },
        accounts = if (inventoryUnavailable) emptyList() else listOf(account(leaving), account(staying)),
        activeAccountRef = active,
        identityLoginCalls = identityLoginCalls,
    ).also { state ->
        WhiteNoiseAppState::class.java
            .getDeclaredField("marmotRuntime")
            .apply { isAccessible = true }
            .set(state, AppMarmotRuntime(rootPath = "test", marmot = marmot))
    }

    /** The engine calls a wipe of [leaving] and a later activation make; [wiped] drops it from the account list. */
    private val marmot =
        Proxy.newProxyInstance(
            MarmotInterface::class.java.classLoader,
            arrayOf(MarmotInterface::class.java),
        ) { proxy, method, arguments ->
            when (method.name) {
                "signOutAndWipe" -> {
                    wiped = true
                    WipeOutcomeFfi(
                        groupsLeft = 0u,
                        groupLeaveFailures = emptyList(),
                        keyPackagesDeleted = 1u,
                        keyPackageFailures = emptyList(),
                        localCleanup = LocalCleanupReportFfi(completed = true, reason = null),
                        groupsLeftToSiblings = 0u,
                        siblingsNotReached = false,
                    )
                }
                "listAccounts" -> {
                    onAccountInventory?.invoke()
                    when {
                        createdAccount != null -> listOf(checkNotNull(createdAccount))
                        inventoryUnavailable -> emptyList()
                        wiped -> listOf(account(staying))
                        else -> listOf(account(leaving), account(staying))
                    }
                }
                "accountNip65Relays" ->
                    if (inventoryUnavailable || wiped && arguments?.firstOrNull() == leaving) {
                        failSuspendedCall(arguments, MarmotKitException.UnknownAccount(leaving))
                    } else {
                        emptyList<String>()
                    }
                "accountIdHex" -> arguments?.first()
                "beginExternalSignerOnboarding" ->
                    amberOnboarding?.invoke(arguments?.firstOrNull() as String)
                        ?: failSuspendedCall(arguments, checkNotNull(amberOnboardingFailure).invoke())
                "createIdentityWithInitialProfile" -> {
                    val created = account("created").also { createdAccount = it }
                    IdentityCreationResultFfi(
                        created,
                        arguments?.firstOrNull() as UserProfileMetadataFfi,
                        AccountSetupReadinessFfi.LOCAL_READY,
                    )
                }
                "accountSetupReadiness" -> AccountSetupReadinessFfi.NETWORK_READY
                "setAttachmentDownloadPolicy" -> Unit
                "accountSelectedRelaysOnly" -> false
                "signInAccount" -> Unit
                "onboardingRecoveryRequired" -> false
                "onboardingSnapshot" -> null
                "attachmentDownloadPolicy" -> AttachmentDownloadPolicyFfi(true, 2_000uL, 300uL, 40uL)
                "accountUnreadSummary", "chatList" -> emptyList<Any>()
                "toString" -> "ContactDetailsResidueMarmotFake"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === arguments?.firstOrNull()
                else -> {
                    val failure = UnsupportedOperationException("Unexpected Marmot call: ${method.name}")
                    failSuspendedCall(arguments, failure)
                }
            }
        } as MarmotInterface

    @Suppress("UNCHECKED_CAST")
    private fun failSuspendedCall(
        arguments: Array<out Any?>?,
        failure: Throwable,
    ): Any {
        val continuation = arguments?.lastOrNull() as? Continuation<Any?> ?: throw failure
        continuation.resumeWithException(failure)
        return COROUTINE_SUSPENDED
    }

    /** Runs [block] while pumping the main looper, which the wipe and activation dispatch to. */
    protected fun runMainLooperTest(block: suspend CoroutineScope.() -> Unit) =
        runBlocking {
            val test = async(block = block)
            withTimeout(30_000) {
                while (!test.isCompleted) {
                    shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1))
                    delay(1)
                }
                test.await()
            }
        }

    /** Creates a synthetic account summary for [label]. */
    protected fun account(
        label: String,
        signedOut: Boolean = false,
    ) = StateRecords.accountSummary(
        label = label,
        accountIdHex =
            when (label) {
                leaving -> "a1"
                staying -> "b2"
                else -> "c3"
            }.repeat(32),
        signedOut = signedOut,
        running = !signedOut,
    )

    /** Fails commits without writing while [failing] says so. */
    private fun failableCommits(
        delegate: SharedPreferences,
        failing: () -> Boolean,
    ): SharedPreferences =
        object : SharedPreferences by delegate {
            override fun edit(): SharedPreferences.Editor {
                val editor = delegate.edit()
                return object : SharedPreferences.Editor by editor {
                    override fun commit(): Boolean = !failing() && editor.commit()
                }
            }
        }
}

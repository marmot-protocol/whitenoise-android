package dev.ipf.whitenoise.android.state

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.IdentityFormatter
import dev.ipf.whitenoise.android.ui.group.transferAdminAuthoredName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Generated names share the identity warm without becoming published names or crossing FFI on Main. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en")
class ProfileDefaultPseudonymsTest {
    private val states = mutableListOf<WhiteNoiseAppState>()
    private val natives = mutableListOf<RecordingNative>()

    /** Every unnamed person title uses the warmed name while predicates for real names remain null. */
    @Test
    fun unnamedReadersSharePseudonymWithoutClaimingPublishedName() =
        runMainThreadTest {
            val native = recordingNative()
            val app = appState(native)
            app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
            app.profiles.publishNostrEntityAccountId(PEER_NPUB, PEER_HEX)

            assertEquals(PSEUDONYM, app.networkDisplayName(PEER_HEX))
            assertEquals(PSEUDONYM, app.displayName(PEER_HEX))
            assertEquals(PSEUDONYM, app.chatMemberTitle(PEER_HEX))
            assertEquals(PSEUDONYM, app.chatMemberTitleCached(PEER_HEX))
            assertEquals(PSEUDONYM, app.accountDisplayNameCached(PEER_HEX))
            assertEquals(PSEUDONYM, app.contactDisplayNameCached(PEER_HEX))
            assertEquals(PSEUDONYM, app.contactDisplayNameCached(ACCOUNT, PEER_HEX))
            assertEquals(PSEUDONYM, app.mentionDisplayName(PEER_NPUB))
            assertEquals(PSEUDONYM, app.mentionSpeechName(PEER_NPUB))
            assertEquals(PSEUDONYM, app.defaultPseudonymOrNull(PEER_HEX))
            assertNull(app.networkDisplayNameOrNull(PEER_HEX))
            assertNull(app.profiles.chatMemberNameCached(PEER_HEX))
            assertNull(app.contactDisplayNameCachedOrNull(PEER_HEX))
            assertNull(app.contactDisplayNameCachedOrNull(ACCOUNT, PEER_HEX))
            assertEquals(IdentityFormatter.short(PEER_NPUB, 10, 8), app.shortNpub(PEER_HEX))
            assertEquals(1, native.pseudonymCalls.get())
        }

    /** Private names win for their account, published names beat notification hints, and hints beat generated names. */
    @Test
    fun nicknamePublishedNameAndNotificationHintKeepTheirPrecedence() =
        runMainThreadTest {
            val app = appState(recordingNative())
            app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
            app.profiles.publishNostrEntityAccountId(PEER_NPUB, PEER_HEX)
            app.profiles.recordNotificationDisplayNameHint(PEER_HEX, "Notification Name")
            assertNamedReaders(app, "Notification Name")
            app.profiles.seedPresentationForTest(PEER_HEX, ProfilePresentation("Published Name", null))
            assertNamedReaders(app, "Published Name")
            app.setContactNickname(PEER_HEX, "Private Name")
            assertEquals("Private Name", app.displayName(PEER_HEX))
            assertEquals("Private Name", app.chatMemberTitle(PEER_HEX))
            assertEquals("Private Name", app.contactDisplayNameCached(ACCOUNT, PEER_HEX))
            assertEquals("Private Name", app.mentionDisplayName(PEER_NPUB))
            assertEquals("Published Name", app.networkDisplayName(PEER_HEX))
            assertEquals("Published Name", app.contactDisplayNameCached(null, PEER_HEX))
            app.setContactNickname(PEER_HEX, "")
            assertEquals("Published Name", app.contactDisplayNameCached(PEER_HEX))
            app.profiles.seedPresentationForTest(PEER_HEX, ProfilePresentation(null, null))
            assertNamedReaders(app, "Notification Name")
        }

    /** Local labels are real names, but a key-shaped local label cannot hide the native fallback. */
    @Test
    fun localAccountLabelsWinUnlessTheyArePublicKeys() =
        runMainThreadTest {
            val named = appState(recordingNative(), accountLabel = "Local Name")
            named.profiles.warmNpubsBlocking(listOf(VIEWER_HEX))
            assertEquals("Local Name", named.networkDisplayName(VIEWER_HEX))
            assertEquals("Local Name", named.accountDisplayNameCached(VIEWER_HEX))
            val keyLabel = appState(recordingNative(), accountLabel = VIEWER_HEX)
            keyLabel.profiles.warmNpubsBlocking(listOf(VIEWER_HEX))
            assertEquals(PSEUDONYM, keyLabel.networkDisplayName(VIEWER_HEX))
            assertEquals(PSEUDONYM, keyLabel.accountDisplayNameCached(VIEWER_HEX))
            assertNull(keyLabel.networkDisplayNameOrNull(VIEWER_HEX))
        }

    /** A missing runtime retains cold blank/Unknown behavior and any already-cached short key. */
    @Test
    fun absentRuntimeRetainsExistingFallbacks() =
        runMainThreadTest {
            val app = appState(null)
            assertNull(app.defaultPseudonymOrNull(PEER_HEX))
            assertNull(app.profiles.readDefaultPseudonymOffMain(PEER_HEX))
            assertEquals("", app.networkDisplayName(PEER_HEX))
            assertEquals(context.getString(R.string.unknown), app.chatMemberTitleCached(PEER_HEX))
            app.profiles.npubs.put(PEER_HEX, PEER_NPUB)
            val short = IdentityFormatter.short(PEER_NPUB, 10, 8)
            assertEquals(short, app.networkDisplayName(PEER_HEX))
            assertEquals(short, app.contactDisplayNameCached(PEER_HEX))
            assertNull(app.profiles.peekDefaultPseudonym(PEER_HEX))
        }

    /** Malformed seeds are rejected before either native identity method can be called. */
    @Test
    fun malformedPseudonymInputsNeverReachNative() =
        runMainThreadTest {
            val native = recordingNative()
            val app = appState(native)
            val invalid = listOf("", " ", "a".repeat(63), "a".repeat(65), "g".repeat(64), "Ａ".repeat(64), PEER_NPUB)
            invalid.forEach { id ->
                assertNull(app.defaultPseudonymOrNull(id))
                assertNull(app.profiles.readDefaultPseudonymOffMain(id))
                assertNull(app.profiles.peekDefaultPseudonym(id))
            }
            app.profiles.warmNpubsBlocking(invalid)
            runCurrent()
            assertEquals(0, native.npubCalls.get())
            assertEquals(0, native.pseudonymCalls.get())
        }

    /** The native seed is canonical and repeated uppercase/whitespace reads cause neither calls nor bumps. */
    @Test
    fun warmedCanonicalAliasesAvoidExtraNativeCallsAndRevisionBumps() =
        runMainThreadTest {
            val native = recordingNative()
            val app = appState(native)
            app.profiles.warmNpubsBlocking(listOf(" ${PEER_HEX.uppercase()} "))
            awaitMainSettled { app.profileAccountRevisionForCompose(PEER_HEX).account > 0 }
            val revision = app.profileAccountRevisionForCompose(PEER_HEX)
            repeat(20) {
                assertEquals(PSEUDONYM, app.defaultPseudonymOrNull(" ${PEER_HEX.uppercase()} "))
                assertEquals(PSEUDONYM, app.profiles.cachedUnnamedTitle(PEER_HEX.uppercase()))
                assertEquals(PSEUDONYM, app.profiles.readDefaultPseudonymOffMain(PEER_HEX.uppercase()))
            }
            app.profiles.warmNpubsBlocking(listOf(PEER_HEX, PEER_HEX.uppercase()))
            runCurrent()
            ShadowLooper.idleMainLooper()
            assertEquals(revision, app.profileAccountRevisionForCompose(PEER_HEX))
            assertEquals(1, native.npubCalls.get())
            assertEquals(1, native.pseudonymCalls.get())
            assertEquals(listOf(PEER_HEX), native.pseudonymSeeds.toList())
        }

    /** Key-only display and resolver APIs do not request a generated name until a name warm is needed. */
    @Test
    fun pureNpubReadersNeverRequestPseudonym() =
        runMainThreadTest {
            val native = recordingNative()
            val app = appState(native)
            assertEquals("", app.npubForDisplay(PEER_HEX))
            assertEquals(PEER_NPUB, app.profiles.resolveNpubForDisplay(PEER_HEX))
            assertEquals(PEER_NPUB, app.npubForDisplay(PEER_HEX))
            assertEquals(IdentityFormatter.short(PEER_NPUB, 10, 8), app.shortNpub(PEER_HEX))
            assertEquals(0, native.pseudonymCalls.get())
            app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
            assertEquals(PSEUDONYM, app.defaultPseudonymOrNull(PEER_HEX))
            assertEquals(1, native.npubCalls.get())
            assertEquals(1, native.pseudonymCalls.get())
        }

    /** Failed native names stay retryable without repeatedly bumping the already-warm key's revision. */
    @Test
    fun failedPseudonymRetriesDoNotCreateRevisionWarmLoop() =
        runMainThreadTest {
            val native = recordingNative(onPseudonym = { error("name unavailable") })
            val app = appState(native)
            app.profiles.resolveNpubForDisplay(PEER_HEX)
            awaitMainSettled { app.profileAccountRevisionForCompose(PEER_HEX).account > 0 }
            val revision = app.profileAccountRevisionForCompose(PEER_HEX)
            repeat(3) { attempt ->
                app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
                runCurrent()
                ShadowLooper.idleMainLooper()
                assertNull(app.profiles.defaultPseudonyms.get(PEER_HEX))
                assertEquals(attempt + 1, native.pseudonymCalls.get())
                assertEquals(revision, app.profileAccountRevisionForCompose(PEER_HEX))
            }
            assertEquals(1, native.npubCalls.get())
        }

    /** A name completing after account cache reset cannot repopulate the new account or bump its revision. */
    @Test
    fun stalePseudonymResultIsDiscardedAfterAccountSwitch() =
        runMainThreadTest {
            val started = CountDownLatch(1)
            val release = CountDownLatch(1)
            val native =
                recordingNative {
                    started.countDown()
                    assertTrue(release.await(5, TimeUnit.SECONDS))
                    PSEUDONYM
                }
            val app = appState(native)
            val warm = async { app.profiles.warmNpubsBlocking(listOf(PEER_HEX)) }
            try {
                runCurrent()
                assertTrue(started.await(5, TimeUnit.SECONDS))
                app.clearCrossAccountCachesForTest()
                val revision = app.profileAccountRevisionForCompose(PEER_HEX)
                release.countDown()
                warm.await()
                runCurrent()
                ShadowLooper.idleMainLooper()
                assertNull(app.profiles.defaultPseudonyms.get(PEER_HEX))
                assertNull(app.profiles.cachedNpub(PEER_HEX))
                assertEquals(revision, app.profileAccountRevisionForCompose(PEER_HEX))
            } finally {
                release.countDown()
            }
        }

    /** A name reader that joins a running key-only flight returns only after that flight cached the generated name. */
    @Test
    fun nameReaderJoiningKeyOnlyFlightWaitsForPseudonym() =
        runMainThreadTest {
            val npubStarted = CountDownLatch(1)
            val releaseNpub = CountDownLatch(1)
            val native =
                recordingNative(onNpub = {
                    npubStarted.countDown()
                    assertTrue(releaseNpub.await(5, TimeUnit.SECONDS))
                })
            val app = appState(native)
            val keyOnly = async { app.profiles.resolveNpubForDisplay(PEER_HEX) }
            try {
                runCurrent()
                assertTrue(npubStarted.await(5, TimeUnit.SECONDS))
                val named =
                    async {
                        app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
                        app.profiles.defaultPseudonyms.get(PEER_HEX)
                    }
                runCurrent()
                releaseNpub.countDown()
                assertEquals(PSEUDONYM, named.await())
                assertEquals(PEER_NPUB, keyOnly.await())
                assertEquals(1, native.npubCalls.get())
                assertEquals(1, native.pseudonymCalls.get())
            } finally {
                releaseNpub.countDown()
            }
        }

    /** Picker real-name flags read the same layers as the shown label, so hints and local labels rank as names. */
    @Test
    fun pickerRealNameFlagsFollowTheReaderThatProducedTheLabel() =
        runMainThreadTest {
            val app = appState(recordingNative(), accountLabel = "Local Name")
            app.profiles.warmNpubsBlocking(listOf(PEER_HEX))
            assertEquals(PSEUDONYM, app.displayName(PEER_HEX))
            assertNull(app.authoredDisplayNameOrNull(PEER_HEX))
            assertNull(app.transferAdminAuthoredName(PEER_HEX))
            app.profiles.recordNotificationDisplayNameHint(PEER_HEX, "Notification Name")
            assertEquals("Notification Name", app.displayName(PEER_HEX))
            assertEquals("Notification Name", app.authoredDisplayNameOrNull(PEER_HEX))
            assertEquals("Notification Name", app.transferAdminAuthoredName(PEER_HEX))
            assertEquals("Local Name", app.displayName(VIEWER_HEX))
            assertEquals("Local Name", app.authoredDisplayNameOrNull(VIEWER_HEX))
            assertEquals("Local Name", app.transferAdminAuthoredName(VIEWER_HEX))
        }

    /** Local profile materialization warms the default pseudonym so pure cache-only readers render it immediately. */
    @Test
    fun localMaterializationWarmsDefaultPseudonymForCachedReaders() =
        runMainThreadTest {
            val native = recordingNative()
            val app = appState(native)
            assertEquals(context.getString(R.string.unknown), app.contactDisplayNameCached(PEER_HEX))
            assertEquals(0, native.npubCalls.get())
            assertEquals(0, native.pseudonymCalls.get())

            app.warmProfilePresentationsBlocking(listOf(PEER_HEX))

            assertEquals(PSEUDONYM, app.contactDisplayNameCached(PEER_HEX))
            assertEquals(PSEUDONYM, app.chatMemberTitleCached(PEER_HEX))
            assertEquals(1, native.npubCalls.get())
            assertEquals(1, native.pseudonymCalls.get())
        }

    /** Confirms the same real-name precedence on the public, contact, roster and mention readers. */
    private fun assertNamedReaders(
        app: WhiteNoiseAppState,
        expected: String,
    ) {
        assertEquals(expected, app.networkDisplayName(PEER_HEX))
        assertEquals(expected, app.networkDisplayNameOrNull(PEER_HEX))
        assertEquals(expected, app.chatMemberTitle(PEER_HEX))
        assertEquals(expected, app.chatMemberTitleCached(PEER_HEX))
        assertEquals(expected, app.accountDisplayNameCached(PEER_HEX))
        assertEquals(expected, app.contactDisplayNameCached(PEER_HEX))
        assertEquals(expected, app.contactDisplayNameCachedOrNull(PEER_HEX))
        assertEquals(expected, app.mentionDisplayName(PEER_NPUB))
    }

    /** Creates an isolated account state with real IO dispatch and inert profile/network readers. */
    private fun appState(
        native: RecordingNative?,
        accountLabel: String = ACCOUNT,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(InMemoryDraftPersistence()),
            accountIdHexResolver = { null },
            accounts = listOf(StateRecords.accountSummary(label = accountLabel, accountIdHex = VIEWER_HEX)),
            activeAccountRef = accountLabel,
            profileReader = { null },
            profileDisplayNameReader = { null },
            profileRefreshRequest = {},
            marmotIoDispatcher = Dispatchers.IO,
            initialMarmotRuntime = native?.let { AppMarmotRuntime("default-pseudonym-test", it.runtime) },
        ).also { states += it }

    /** Registers a strict native fixture whose swallowed thread or unexpected-call errors still fail teardown. */
    private fun recordingNative(
        onNpub: () -> Unit = {},
        onPseudonym: (String) -> String = { PSEUDONYM },
    ): RecordingNative = RecordingNative(onNpub, onPseudonym).also { natives += it }

    /** Restricts native access to identity encoding, pseudonym generation and name reads on a worker thread. */
    private class RecordingNative(
        onNpub: () -> Unit,
        onPseudonym: (String) -> String,
    ) {
        val npubCalls = AtomicInteger()
        val pseudonymCalls = AtomicInteger()
        val violations = AtomicInteger()
        val pseudonymSeeds = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runtime =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { proxy, method, args ->
                when (val name = method.name.substringBefore('-')) {
                    "toString" -> "default-pseudonym-test-runtime"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.firstOrNull()
                    "npub", "defaultProfilePseudonym", "displayName" -> {
                        if (Thread.currentThread() === Looper.getMainLooper().thread) {
                            violations.incrementAndGet()
                            error("Native $name called on Main")
                        }
                        val id = args!![0] as String
                        if (name == "displayName") {
                            // Nickname edits refresh notification sender lines off-main; no published name exists.
                            null
                        } else if (name == "npub") {
                            npubCalls.incrementAndGet()
                            onNpub()
                            PEER_NPUB
                        } else {
                            pseudonymCalls.incrementAndGet()
                            pseudonymSeeds += id
                            onPseudonym(id)
                        }
                    }
                    else -> {
                        violations.incrementAndGet()
                        error("Unexpected native call: $name")
                    }
                }
            } as MarmotInterface
    }

    /** Uses deterministic Main scheduling while waiting for real IO, then joins every owned profile job. */
    private fun runMainThreadTest(block: suspend TestScope.() -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            try {
                block()
            } finally {
                try {
                    withContext(NonCancellable) {
                        states.forEach { state ->
                            state.profileScope.coroutineContext.job
                                .cancelAndJoin()
                            state.mutationsScope.coroutineContext.job
                                .cancelAndJoin()
                            state.notificationScope.coroutineContext.job
                                .cancelAndJoin()
                        }
                    }
                    natives.forEach { assertEquals("No Main or unexpected native calls", 0, it.violations.get()) }
                } finally {
                    states.clear()
                    natives.clear()
                    Dispatchers.resetMain()
                }
            }
        }

    /** Drains posted revision publications until the condition holds, with a bounded real-time timeout. */
    private fun TestScope.awaitMainSettled(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) {
            runCurrent()
            ShadowLooper.idleMainLooper()
            if (!condition()) Thread.sleep(5)
        }
        assertTrue("Main publication did not settle", condition())
    }

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    private companion object {
        const val ACCOUNT = "pseudonym-owner"
        const val PSEUDONYM = "Quiet Otter"
        val VIEWER_HEX = "11".repeat(32)
        val PEER_HEX = "ab".repeat(32)
        const val PEER_NPUB = "npub1424242424242424242424242424242424242424242424242424qamrcaj"
    }
}

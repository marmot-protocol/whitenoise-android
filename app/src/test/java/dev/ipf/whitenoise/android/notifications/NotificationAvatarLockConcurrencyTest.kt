package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Looper
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AppGroupMlsStateFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.GroupDetailsFfi
import dev.ipf.marmotkit.GroupLifecycleStateFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.StateBNoDrafts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.encryptedGroupIdentityLoader
import dev.ipf.whitenoise.android.state.notificationRemoteAvatarFetchAllowed
import dev.ipf.whitenoise.android.state.preWarmProfileAvatar
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.Proxy
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic concurrency proofs for #5394: queued Blossom and HTTPS avatar downloads recheck lock
 * admission after acquiring permits without triggering failure cooldown, deferred profile URLs arriving
 * after locking start no HTTP request, and cached group URL pictures resolve without a bound chat list.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class NotificationAvatarLockConcurrencyTest {
    private lateinit var context: Context
    private val fetchedUrls = CopyOnWriteArrayList<String>()

    /** Grants notification permission, clears caches, and installs deterministic in-process decoding. */
    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        setDeviceLocked(false)
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
    }

    /** Restores device lock state and clears process-wide caches and fetchers. */
    @After
    fun tearDown() {
        setDeviceLocked(false)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
    }

    /** Queued Blossom group download behind a held permit skips remote I/O after locking and retries cleanly. */
    @Test
    fun queuedBlossomGroupDownloadCrossingLockSkipsFetchAndRecoversWhenUnlocked() =
        runBlocking {
            val state = testAppState()
            val groupAEntered = CompletableDeferred<Unit>()
            val releaseGroupA = CompletableDeferred<Unit>()
            val groupBFetches = AtomicInteger(0)

            val first =
                async(Dispatchers.Default) {
                    GroupAvatarImageLoader.load("account-a|group-a|hash-a") {
                        groupAEntered.complete(Unit)
                        releaseGroupA.await()
                        TINY_PNG
                    }
                }
            groupAEntered.await()

            // Start Group B while unlocked so it queues behind Group A's single load permit.
            assertTrue(state.notificationRemoteAvatarFetchAllowed())
            val queued =
                async(Dispatchers.Default) {
                    GroupAvatarImageLoader.load(
                        key = "account-a|group-b|hash-b",
                        allowRemoteFetch = state::notificationRemoteAvatarFetchAllowed,
                    ) {
                        groupBFetches.incrementAndGet()
                        TINY_PNG
                    }
                }
            // Wait until Group B is registered in flight behind Group A's held permit.
            delay(50L)

            setDeviceLocked(true)
            releaseGroupA.complete(Unit)

            assertNotNull(first.await())
            assertNull("queued Group B must abort after lock engages", queued.await())
            assertEquals("zero Blossom downloads for locked Group B", 0, groupBFetches.get())

            // Unlocking immediately retries without failure cooldown.
            setDeviceLocked(false)
            val recovered =
                GroupAvatarImageLoader.load(
                    key = "account-a|group-b|hash-b",
                    allowRemoteFetch = state::notificationRemoteAvatarFetchAllowed,
                ) {
                    groupBFetches.incrementAndGet()
                    TINY_PNG
                }
            assertNotNull("Group B recovers immediately once unlocked", recovered)
            assertEquals(1, groupBFetches.get())
        }

    /** Queued HTTPS notification avatar behind held permits skips HTTP after lock and retries without cooldown. */
    @Test
    fun queuedHttpsAvatarCrossingLockSkipsFetchAndRecoversWithoutFailureCooldown() =
        runBlocking {
            val state = testAppState()
            val hold1Entered = CompletableDeferred<Unit>()
            val hold2Entered = CompletableDeferred<Unit>()
            val releaseHolds = CompletableDeferred<Unit>()
            val queuedFetches = AtomicInteger(0)

            AvatarImageLoader.attachProfileImageFetcher { url, _ ->
                fetchedUrls += url
                when (url) {
                    HOLD_URL_1 -> {
                        hold1Entered.complete(Unit)
                        releaseHolds.await()
                    }
                    HOLD_URL_2 -> {
                        hold2Entered.complete(Unit)
                        releaseHolds.await()
                    }
                    QUEUED_URL -> queuedFetches.incrementAndGet()
                }
                TINY_PNG
            }

            val domain = MediaTrustDomain.publicProfiles(ACCOUNT_REF)
            val holder1 = async(Dispatchers.Default) { AvatarImageLoader.loadBitmap(HOLD_URL_1, domain) }
            val holder2 = async(Dispatchers.Default) { AvatarImageLoader.loadBitmap(HOLD_URL_2, domain) }
            hold1Entered.await()
            hold2Entered.await()

            // Notification lane has 2 permits; QUEUED_URL queues behind them while unlocked.
            val queued =
                async(Dispatchers.Default) {
                    AvatarImageLoader.loadBitmap(
                        url = QUEUED_URL,
                        domain = domain,
                        owner = SENDER_HEX,
                        allowRemoteFetch = state::notificationRemoteAvatarFetchAllowed,
                    )
                }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (!AvatarImageLoader.isInFlightForTest(QUEUED_URL) && System.nanoTime() < deadline) {
                delay(5L)
            }
            assertTrue("QUEUED_URL entered inFlight queue", AvatarImageLoader.isInFlightForTest(QUEUED_URL))

            setDeviceLocked(true)
            releaseHolds.complete(Unit)

            assertNotNull(holder1.await())
            assertNotNull(holder2.await())
            assertNull("queued HTTPS fetch aborted after lock", queued.await())
            assertEquals("zero HTTP requests for QUEUED_URL while locked", 0, queuedFetches.get())

            // Unlocking immediately succeeds (proving lock denial did not enter failure cooldown).
            setDeviceLocked(false)
            val recovered =
                AvatarImageLoader.loadBitmap(
                    url = QUEUED_URL,
                    domain = domain,
                    owner = SENDER_HEX,
                    allowRemoteFetch = state::notificationRemoteAvatarFetchAllowed,
                )
            assertNotNull("unlocked retry succeeds without failure cooldown", recovered)
            assertEquals(1, queuedFetches.get())
        }

    /** A deferred profile URL arriving after the device locks triggers zero remote HTTP avatar fetches. */
    @Test
    fun deferredProfileUrlArrivingAfterLockTriggersZeroHttpRequests() =
        runBlocking {
            val profileRequested = CompletableDeferred<Unit>()
            val releaseProfile = CompletableDeferred<Unit>()
            AvatarImageLoader.attachProfileImageFetcher { url, _ ->
                fetchedUrls += url
                TINY_PNG
            }
            val state =
                testAppState(
                    profileReader = { id ->
                        if (id == DEFERRED_HEX) {
                            profileRequested.complete(Unit)
                            releaseProfile.await()
                            UserProfileMetadataFfi(
                                name = "bob",
                                displayName = "Bob",
                                about = null,
                                picture = DEFERRED_URL,
                                nip05 = null,
                                lud16 = null,
                            )
                        } else {
                            null
                        }
                    },
                )

            // Queue deferred profile pre-warm while unlocked (profile URL not cached yet).
            state.preWarmProfileAvatar(DEFERRED_HEX, MediaTrustDomain.publicProfiles(ACCOUNT_REF))
            profileRequested.await()

            // Lock the device before the deferred profile metadata lands on Main.
            setDeviceLocked(true)
            releaseProfile.complete(Unit)

            val deadline = System.nanoTime() + 2_000_000_000L
            while (state.profiles.cachedAvatarUrl(DEFERRED_HEX) == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10L)
            }
            assertEquals(DEFERRED_URL, state.profiles.cachedAvatarUrl(DEFERRED_HEX))
            shadowOf(Looper.getMainLooper()).idle()
            // Wait for any off-main preWarm coroutine to settle and confirm zero fetches occurred.
            val settleDeadline = System.nanoTime() + 1_000_000_000L
            while (AvatarImageLoader.isInFlightForTest(DEFERRED_URL) && System.nanoTime() < settleDeadline) {
                delay(5L)
            }
            assertFalse("deferred URL must not fetch remotely while locked", DEFERRED_URL in fetchedUrls)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** Cached group URL bitmap resolves while locked even when no chat list is bound to the account. */
    @Test
    fun cachedGroupUrlBitmapResolvesWhileLockedWithoutBoundChatList() =
        runBlocking {
            val cachedGroup = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            AvatarImageLoader.putCached(GROUP_URL, cachedGroup.asImageBitmap())
            AvatarImageLoader.attachProfileImageFetcher { url, _ ->
                fetchedUrls += url
                TINY_PNG
            }

            val groupRecord =
                ShotsFixtures
                    .group(
                        groupIdHex = GROUP_ID,
                        name = "Cached URL Group",
                        admins = emptyList(),
                        nostrGroupIdHex = "33".repeat(32),
                    ).copy(
                        avatarUrl = GROUP_URL,
                        pendingConfirmation = false,
                    )
            val state = testAppState(runtime = groupDetailsRuntime(groupRecord))
            assertNull("no chat list bound to account", state.chatsController)

            setDeviceLocked(true)
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val loader = state.encryptedGroupIdentityLoader(groupUpdate())
            assertNotNull("cached URL group returns a cache-only loader while locked", loader)
            assertSame(cachedGroup, loader?.invoke())
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** Drives Robolectric's KeyguardManager device-lock flag. */
    private fun setDeviceLocked(locked: Boolean) {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setIsDeviceLocked(locked)
    }

    /** Builds a minimal Marmot runtime answering only `groupDetails` for [group]. */
    private fun groupDetailsRuntime(group: AppGroupRecordFfi): AppMarmotRuntime {
        val details =
            GroupDetailsFfi(
                group = group,
                members = emptyList(),
                mlsState =
                    AppGroupMlsStateFfi(
                        groupIdHex = group.groupIdHex,
                        protocolProfile = group.protocolProfile,
                        lifecycleState = GroupLifecycleStateFfi.STABLE,
                        epoch = 0uL,
                        memberCount = 2u,
                        unrecoverable = false,
                        requiredAppComponents = emptyList(),
                        disbandingEnabled = false,
                        disbanding = false,
                        disbandingBlockers = emptyList(),
                        disbandRequest = null,
                    ),
            )
        val proxy =
            Proxy.newProxyInstance(MarmotInterface::class.java.classLoader, arrayOf(MarmotInterface::class.java)) {
                _,
                method,
                _,
                ->
                when (method.name.substringBefore('-')) {
                    "groupDetails" -> details
                    else -> error("unexpected native call: ${method.name}")
                }
            } as MarmotInterface
        return AppMarmotRuntime("test", proxy)
    }

    /** Creates an isolated WhiteNoiseAppState with App Lock off and optional profile reader and runtime. */
    private fun testAppState(
        profileReader: (suspend (String) -> UserProfileMetadataFfi?)? = null,
        runtime: AppMarmotRuntime? = null,
    ): WhiteNoiseAppState {
        val prefs = context.getSharedPreferences("wn-5394-conc-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)),
            activeAccountRef = ACCOUNT_REF,
            profileReader = profileReader,
            profileRefreshRequest = {},
            initialMarmotRuntime = runtime,
            preferences = prefs,
        ).apply {
            runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
        }
    }

    /** Builds a group message notification update for [GROUP_ID]. */
    private fun groupUpdate() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:$ACCOUNT_REF:msg-5394-group",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            accountRef = ACCOUNT_REF,
            accountIdHex = SELF_HEX,
            groupIdHex = GROUP_ID,
            isDm = false,
            messageIdHex = "msg-5394-group",
            sender = NotificationUserFfi(accountIdHex = SENDER_HEX, displayName = "Alice", pictureUrl = null),
            receiver = NotificationUserFfi(accountIdHex = SELF_HEX, displayName = "Bob", pictureUrl = null),
            previewText = "hello group",
            isFromSelf = false,
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val SELF_HEX = "1".repeat(64)
        val SENDER_HEX = "a".repeat(64)
        val DEFERRED_HEX = "c".repeat(64)
        val GROUP_ID = "b".repeat(64)
        const val HOLD_URL_1 = "https://profiles.example/wn-5394-hold-1.png"
        const val HOLD_URL_2 = "https://profiles.example/wn-5394-hold-2.png"
        const val QUEUED_URL = "https://profiles.example/wn-5394-queued.png"
        const val DEFERRED_URL = "https://profiles.example/wn-5394-deferred.png"
        const val GROUP_URL = "https://profiles.example/wn-5394-cached-group.png"
        val TINY_PNG: ByteArray =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
    }
}

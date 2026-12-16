package dev.ipf.whitenoise.android.notifications

import android.app.KeyguardManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.BlockListSnapshotFfi
import dev.ipf.marmotkit.NotificationTriggerFfi
import dev.ipf.marmotkit.NotificationUserFfi
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.PrivateContactAvatarLoader
import dev.ipf.whitenoise.android.functionBody
import dev.ipf.whitenoise.android.mainSource
import dev.ipf.whitenoise.android.media.MediaTrustDomain
import dev.ipf.whitenoise.android.media.sandbox.IsolatedMediaDecoder
import dev.ipf.whitenoise.android.media.sandbox.TestMediaDecodeTransport
import dev.ipf.whitenoise.android.state.AppLockController
import dev.ipf.whitenoise.android.state.AppLockDelay
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ContactPictureChange
import dev.ipf.whitenoise.android.state.ContactPictureStore
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.NotificationAvatarCoordinator
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.StateBNoDrafts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.notificationRemoteAvatarFetchAllowed
import dev.ipf.whitenoise.android.state.preWarmNotificationAvatars
import dev.ipf.whitenoise.android.state.preWarmProfileAvatar
import dev.ipf.whitenoise.android.state.readyNotificationAvatars
import dev.ipf.whitenoise.android.state.restrictNotificationAvatarSource
import dev.ipf.whitenoise.android.state.stateBNotificationUpdate
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Invariant gate for #5394: background and notification remote avatar pre-warming and late resolution
 * gate on `!isNotificationDeviceLocked(context) && appLock.notificationActionsAllowed` (never
 * `appLock.screenVisible` alone), fail closed on cold start and unreadable lock preferences, strip
 * embedded published fallbacks from private contact avatar handles when locked, and keep local/cached
 * imagery working while unlocked sessions continue fetching normally.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class NotificationAvatarLockCoverageTest {
    private lateinit var context: Context
    private val fetchedUrls = CopyOnWriteArrayList<String>()

    /** Clears process-wide avatar caches and installs deterministic in-process decoding and fetch tracking. */
    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        setDeviceLocked(false)
        AvatarImageLoader.clear()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
        IsolatedMediaDecoder.installTestTransport(TestMediaDecodeTransport)
        AvatarImageLoader.attachProfileImageFetcher { url, _ ->
            fetchedUrls += url
            TINY_PNG
        }
    }

    /** Restores keyguard state, process-wide caches, and test fetcher hooks. */
    @After
    fun tearDown() {
        setDeviceLocked(false)
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
        fetchedUrls.clear()
    }

    /** Source invariant: lock policy, AppState wiring, and coordinator gate on device lock and App Lock. */
    @Test
    fun notificationAvatarPolicyAndCoordinatorGateOnDeviceAndAppLock() {
        val policy = mainSource("state/NotificationAvatarLockPolicy.kt")
        assertTrue("checks device lock", "isNotificationDeviceLocked(appContext)" in policy)
        assertTrue("checks App Lock notification admission", "appLock.notificationActionsAllowed" in policy)
        assertTrue("fails closed on read failure", ".getOrDefault(false)" in policy)

        val appState = mainSource("state/AppState.kt")
        assertTrue(
            "NotificationAvatarCoordinator uses the combined lock gate, never appLock.screenVisible",
            "remoteAvatarFetchLocked = { !notificationRemoteAvatarFetchAllowed() }" in appState,
        )
        assertTrue(
            "LocalNotificationPresenter is constructed through the lock-gated factory",
            "localNotificationPresenter = newLocalNotificationPresenter()" in appState,
        )

        val coordinator = mainSource("state/NotificationFirstPostResolution.kt")
        val preWarm = coordinator.functionBody("preWarm")
        val preWarmHelper = coordinator.functionBody("preWarmIfUnlocked")
        assertTrue(
            "preWarm short-circuits when locked",
            "if (target == null || !target.preWarmRemoteImages) return" in preWarm,
        )
        assertTrue(
            "preWarm rechecks lock before network admission",
            "allowPreWarm = { !remoteAvatarFetchLocked() }" in preWarmHelper,
        )
    }

    /** Source invariant: late loaders, presenter enrichment, chat-list and profile pre-warm gate on lock. */
    @Test
    fun notificationAvatarLateLoadersAndPreWarmGateOnDeviceAndAppLock() {
        val content = mainSource("state/AppStateNotificationContent.kt")
        val lateLoader =
            content
                .substringAfter("private fun WhiteNoiseAppState.latePictureLoader(")
                .substringBefore("\n\n")
        assertTrue(
            "latePictureLoader gates on notificationRemoteAvatarFetchAllowed",
            "!notificationRemoteAvatarFetchAllowed()" in lateLoader,
        )
        val encrypted = content.functionBody("encryptedGroupIdentityLoader")
        assertTrue(
            "encryptedGroupIdentityLoader checks combined lock gate",
            "!notificationRemoteAvatarFetchAllowed()" in encrypted,
        )
        assertTrue(
            "encryptedGroupIdentityLoader peeks cached bitmap when locked",
            "GroupAvatarImageLoader.peek(key)" in encrypted,
        )

        val presenterEnrichment = mainSource("notifications/LocalNotificationPresenterEnrichment.kt")
        val resolveBitmap = presenterEnrichment.functionBody("resolveNotificationAvatarBitmap")
        assertTrue("presenter checks allowRemoteAvatarFetch", "allowRemoteAvatarFetch()" in resolveBitmap)
        assertTrue(
            "presenter restricts private fallback URLs when locked",
            "restrictNotificationAvatarSource(" in resolveBitmap,
        )

        val projection = mainSource("state/ChatsControllerProjection.kt").functionBody("preWarmNotificationAvatars")
        assertTrue(
            "chat-list pre-warm checks combined lock gate",
            "notificationRemoteAvatarFetchAllowed()" in projection,
        )

        val profileHost = mainSource("state/AppProfilePresentationHost.kt")
        assertTrue(
            "deferred profile pre-warm checks combined lock gate",
            "!state.notificationRemoteAvatarFetchAllowed()" in profileHost,
        )
    }

    /** Cold-start process with App Lock enabled (before UI mounts) blocks all remote avatar pre-warming. */
    @Test
    fun coldStartWithAppLockEnabledBlocksRemotePreWarmBeforeUiMounts() =
        runBlocking {
            val prefs = freshPrefs(requireUnlock = true, delay = AppLockDelay.FifteenMinutes)
            val state = testAppState(prefs)
            assertFalse("UI never mounted so screenVisible is false", state.appLock.screenVisible)
            assertTrue("persisted App Lock state is loaded on cold start", state.appLock.required)
            assertFalse(
                "cold-start App Lock blocks remote avatar fetches",
                state.notificationRemoteAvatarFetchAllowed(),
            )

            val warmed = state.notificationAvatarCoordinator.preWarm(messageUpdate(), engineMuted = false)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)

            val controller = ChatsController(state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
            try {
                controller.preWarmNotificationAvatars(acceptedChatItem())
                state.preWarmProfileAvatar(SENDER_HEX, MediaTrustDomain.publicProfiles(ACCOUNT_REF))
                delay(150L)
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** Backgrounding with App Lock enabled immediately blocks remote pre-warming even though screenVisible is false. */
    @Test
    fun backgroundedWithAppLockEnabledBlocksRemotePreWarm() =
        runBlocking {
            val prefs = freshPrefs(requireUnlock = true, delay = AppLockDelay.Immediately)
            val state = testAppState(prefs)
            state.appLock.markUnlockSucceeded(nowMillis = 10_000L, nowElapsedRealtime = 10_000L)
            state.appLock.onAppBackgrounded(nowMillis = 11_000L, nowElapsedRealtime = 11_000L)

            assertFalse(state.appLock.screenVisible)
            assertFalse(state.appLock.notificationActionsAllowed)
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val warmed = state.notificationAvatarCoordinator.preWarm(messageUpdate(), engineMuted = false)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)
            delay(150L)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** A locked device blocks remote avatar pre-warming and presenter fetches even when App Lock is off. */
    @Test
    fun deviceLockedBlocksRemoteAvatarFetchesEvenWhenAppLockIsOff() =
        runBlocking {
            val prefs = freshPrefs(requireUnlock = false)
            val state = testAppState(prefs)
            assertFalse(state.appLock.required)
            assertTrue(state.appLock.notificationActionsAllowed)

            setDeviceLocked(true)
            assertTrue(isNotificationDeviceLocked(context))
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            var coordinatorReads = 0
            val coordinator =
                NotificationAvatarCoordinator(
                    remoteAvatarFetchLocked = { !state.notificationRemoteAvatarFetchAllowed() },
                    shouldPost = { _, _ -> true },
                    canPost = { true },
                    senderAvatarUrl = {
                        coordinatorReads += 1
                        SENDER_URL
                    },
                    groupAvatarUrl = {
                        coordinatorReads += 1
                        GROUP_URL
                    },
                )
            val warmed = coordinator.preWarm(messageUpdate(), engineMuted = false)
            assertEquals(0, coordinatorReads)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)

            val resolved =
                state.localNotificationPresenter.resolveAvatars(
                    NotificationIdentityPictureSources(
                        conversationBitmap = null,
                        conversationUrl = GROUP_URL,
                        senderBitmap = null,
                        senderUrl = SENDER_URL,
                        conversationDomain = MediaTrustDomain.Unique,
                        senderDomain = MediaTrustDomain.publicProfiles(ACCOUNT_REF),
                    ),
                    messageUpdate(),
                )
            assertNull(resolved.first)
            assertNull(resolved.second)

            val controller = ChatsController(state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
            try {
                controller.preWarmNotificationAvatars(acceptedChatItem())
                state.preWarmProfileAvatar(SENDER_HEX, MediaTrustDomain.publicProfiles(ACCOUNT_REF))
                delay(150L)
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** Unreadable App Lock preferences fail closed instead of allowing remote avatar fetches. */
    @Test
    fun unreadableAppLockPreferencesFailClosed() {
        val throwingPrefs = ThrowingSharedPreferences(freshPrefs(requireUnlock = false))
        val state = testAppState(throwingPrefs)
        assertTrue("unreadable App Lock pref defaults to required", state.appLock.required)
        assertFalse("unreadable App Lock pref blocks notification actions", state.appLock.notificationActionsAllowed)
        assertFalse(
            "unreadable App Lock pref blocks remote avatar fetches",
            state.notificationRemoteAvatarFetchAllowed(),
        )
    }

    /** Private contact avatar handles strip embedded published HTTP(S) fallbacks when locked. */
    @Test
    fun lockedPrivateContactAvatarStripsEmbeddedPublishedFallbackAndUsesLocalFile() =
        runBlocking {
            val root = File(context.cacheDir, "wn-5394-private-${UUID.randomUUID()}").apply { mkdirs() }
            try {
                val storePrefs = context.getSharedPreferences("priv-${UUID.randomUUID()}", Context.MODE_PRIVATE)
                val store = ContactPictureStore(storePrefs, root)
                PrivateContactAvatarLoader.attach(store) { ACCOUNT_REF }
                val saved =
                    store.save(
                        account = ACCOUNT_REF,
                        contact = SENDER_HEX,
                        nickname = "Alice",
                        notes = "",
                        change = ContactPictureChange.Replace(TINY_PNG),
                    ) { true }
                assertTrue(saved)
                val reference = requireNotNull(store.reference(ACCOUNT_REF, SENDER_HEX))
                val handleWithFallback = PrivateContactAvatarLoader.source(reference, SENDER_URL)

                val stripped = restrictNotificationAvatarSource(handleWithFallback, remoteFetchAllowed = false)
                assertNotNull(stripped)
                assertTrue(PrivateContactAvatarLoader.isPrivate(stripped))
                assertNull(restrictNotificationAvatarSource(SENDER_URL, remoteFetchAllowed = false))
                assertEquals(SENDER_URL, restrictNotificationAvatarSource(SENDER_URL, remoteFetchAllowed = true))

                // Present local file resolves while locked without any remote fetch.
                setDeviceLocked(true)
                val presenter = LocalNotificationPresenter(context)
                val localResolved =
                    presenter.resolveAvatars(
                        NotificationIdentityPictureSources(
                            conversationBitmap = null,
                            conversationUrl = null,
                            senderBitmap = null,
                            senderUrl = handleWithFallback,
                            senderDomain = MediaTrustDomain.publicProfiles(ACCOUNT_REF),
                        ),
                        messageUpdate(),
                    )
                assertNotNull("local private contact picture still resolves while locked", localResolved.second)
                assertEquals(emptyList<String>(), fetchedUrls.toList())

                // Deleting the local file must NOT fall back to the embedded remote published HTTPS URL while locked.
                AvatarImageLoader.clear()
                assertTrue(root.resolve(reference.owner).resolve(reference.fileName).delete())
                val missingLocalResolved =
                    presenter.resolveAvatars(
                        NotificationIdentityPictureSources(
                            conversationBitmap = null,
                            conversationUrl = null,
                            senderBitmap = null,
                            senderUrl = handleWithFallback,
                            senderDomain = MediaTrustDomain.publicProfiles(ACCOUNT_REF),
                        ),
                        messageUpdate(),
                    )
                assertNull(
                    "missing private file falls back to monogram, never remote HTTP",
                    missingLocalResolved.second,
                )
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                root.deleteRecursively()
            }
        }

    /** Already-cached local avatars still resolve while device-locked or backgrounded with App Lock enabled. */
    @Test
    fun alreadyCachedAvatarsStillResolveWhenLocked() =
        runBlocking {
            val cachedSender = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            val cachedGroup = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            AvatarImageLoader.putCached(SENDER_URL, cachedSender.asImageBitmap())
            AvatarImageLoader.putCached(GROUP_URL, cachedGroup.asImageBitmap())

            val prefs = freshPrefs(requireUnlock = true, delay = AppLockDelay.Immediately)
            val state = testAppState(prefs)
            setDeviceLocked(true)
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val ready = state.readyNotificationAvatars(messageUpdate())
            assertSame(cachedSender, ready.senderAvatarBitmap)

            val resolved =
                state.localNotificationPresenter.resolveAvatars(
                    NotificationIdentityPictureSources(
                        conversationBitmap = null,
                        conversationUrl = GROUP_URL,
                        senderBitmap = null,
                        senderUrl = SENDER_URL,
                        conversationDomain = MediaTrustDomain.Unique,
                        senderDomain = MediaTrustDomain.publicProfiles(ACCOUNT_REF),
                    ),
                    messageUpdate(),
                )
            assertSame(cachedGroup, resolved.first)
            assertSame(cachedSender, resolved.second)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** Unlocked device with App Lock off continues pre-warming and loading remote avatars normally. */
    @Test
    fun unlockedDeviceWithAppLockOffAllowsRemoteAvatarFetches() =
        runBlocking {
            val prefs = freshPrefs(requireUnlock = false)
            val state = testAppState(prefs)
            setDeviceLocked(false)
            assertTrue(state.notificationRemoteAvatarFetchAllowed())

            val coordinator =
                NotificationAvatarCoordinator(
                    remoteAvatarFetchLocked = { !state.notificationRemoteAvatarFetchAllowed() },
                    shouldPost = { _, _ -> true },
                    canPost = { true },
                    senderAvatarUrl = { SENDER_URL },
                    groupAvatarUrl = { GROUP_URL },
                )
            val warmed = coordinator.preWarm(messageUpdate(), engineMuted = false)
            assertEquals(SENDER_URL, warmed.senderAvatarUrl)
            assertEquals(GROUP_URL, warmed.groupAvatarUrl)

            val deadline = System.nanoTime() + 5_000_000_000L
            while ((SENDER_URL !in fetchedUrls || GROUP_URL !in fetchedUrls) && System.nanoTime() < deadline) {
                delay(10L)
            }
            assertTrue("sender avatar fetched when unlocked", SENDER_URL in fetchedUrls)
            assertTrue("group avatar fetched when unlocked", GROUP_URL in fetchedUrls)
        }

    /** Drives Robolectric's KeyguardManager device-lock flag. */
    private fun setDeviceLocked(locked: Boolean) {
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        shadowOf(keyguard).setIsDeviceLocked(locked)
    }

    /** Creates an isolated SharedPreferences instance seeded with the requested App Lock settings. */
    private fun freshPrefs(
        requireUnlock: Boolean,
        delay: AppLockDelay = AppLockDelay.Immediately,
    ): SharedPreferences =
        context.getSharedPreferences("wn-5394-${UUID.randomUUID()}", Context.MODE_PRIVATE).apply {
            edit()
                .putBoolean(AppLockController.REQUIRE_APP_UNLOCK_KEY, requireUnlock)
                .putString(AppLockController.APP_LOCK_DELAY_KEY, delay.preferenceValue)
                .commit()
        }

    /** Creates an isolated WhiteNoiseAppState with one signed-in account, empty block list, and seeded profile. */
    private fun testAppState(prefs: SharedPreferences): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)),
            activeAccountRef = ACCOUNT_REF,
            preferences = prefs,
        ).apply {
            runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
            profiles.seedPresentationForTest(
                SENDER_HEX,
                ProfilePresentation(displayName = "Alice", avatarUrl = SENDER_URL),
            )
        }

    /** Builds a group message notification update carrying a remote sender avatar URL. */
    private fun messageUpdate() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:$ACCOUNT_REF:msg-5394",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            accountRef = ACCOUNT_REF,
            accountIdHex = SELF_HEX,
            groupIdHex = GROUP_ID,
            isDm = false,
            messageIdHex = "msg-5394",
            sender = NotificationUserFfi(accountIdHex = SENDER_HEX, displayName = "Alice", pictureUrl = SENDER_URL),
            receiver = NotificationUserFfi(accountIdHex = SELF_HEX, displayName = "Bob", pictureUrl = null),
            previewText = "hello",
            isFromSelf = false,
        )

    /** Builds an accepted chat-list item with a remote group URL and sender peer. */
    private fun acceptedChatItem(): ChatListItem =
        ChatListItem(
            group =
                ShotsFixtures
                    .group(
                        groupIdHex = GROUP_ID,
                        name = "Team",
                        admins = emptyList(),
                        nostrGroupIdHex = "22".repeat(32),
                    ).copy(
                        avatarUrl = GROUP_URL,
                        pendingConfirmation = false,
                    ),
            latest = null,
            otherMemberAccount = SENDER_HEX,
            memberCount = 2,
            memberSnapshot = null,
        )

    /** SharedPreferences wrapper whose App Lock reads throw to test fail-closed lock initialization. */
    private class ThrowingSharedPreferences(
        private val delegate: SharedPreferences,
    ) : SharedPreferences by delegate {
        /** Simulates a corrupted or unreadable App Lock boolean preference value. */
        override fun getBoolean(
            key: String?,
            defValue: Boolean,
        ): Boolean =
            if (key == AppLockController.REQUIRE_APP_UNLOCK_KEY) {
                throw ClassCastException("simulated unreadable lock preference")
            } else {
                delegate.getBoolean(key, defValue)
            }

        /** Simulates a corrupted or unreadable App Lock delay preference value. */
        override fun getString(
            key: String?,
            defValue: String?,
        ): String? =
            if (key == AppLockController.APP_LOCK_DELAY_KEY) {
                throw ClassCastException("simulated unreadable delay preference")
            } else {
                delegate.getString(key, defValue)
            }
    }

    private companion object {
        const val ACCOUNT_REF = "account-a"
        val SELF_HEX = "1".repeat(64)
        val SENDER_HEX = "a".repeat(64)
        val GROUP_ID = "b".repeat(64)
        const val SENDER_URL = "https://profiles.example/wn-5394-alice.png"
        const val GROUP_URL = "https://profiles.example/wn-5394-group.png"
        val TINY_PNG: ByteArray =
            Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=",
            )
    }
}

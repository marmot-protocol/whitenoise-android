package dev.ipf.whitenoise.android.notifications

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.ContextWrapper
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
import dev.ipf.whitenoise.android.state.ProfilePresentation
import dev.ipf.whitenoise.android.state.StateBNoDrafts
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.isNotificationDeviceLockedOrUnavailable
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Invariant gate for #5394: background and notification remote avatar pre-warming and late resolution
 * gate on `!isNotificationDeviceLocked(context) && appLock.notificationActionsAllowed` (failing closed
 * on cold start, missing KeyguardManager, and unreadable lock preferences, never on `appLock.screenVisible`
 * alone), enforce live lock checks after permit acquisition without entering failure cooldown, avoid
 * per-row Main-thread KeyguardManager Binder fan-out, strip embedded published fallbacks from private
 * contact avatar handles when locked, and keep local/cached imagery working while unlocked sessions fetch
 * normally. Permit-queueing concurrency proofs live in [NotificationAvatarLockConcurrencyTest].
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
class NotificationAvatarLockCoverageTest {
    private lateinit var context: Context
    private val fetchedUrls = CopyOnWriteArrayList<String>()

    /** Grants notification permission, clears avatar caches, and installs deterministic decoding/fetching. */
    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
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

    /** Source invariant: lock policy, AppLockController, AppState wiring, and coordinator gate on lock. */
    @Test
    fun notificationAvatarPolicyAndCoordinatorGateOnDeviceAndAppLock() {
        val policy = mainSource("state/NotificationAvatarLockPolicy.kt")
        assertTrue("checks missing keyguard fails closed", "keyguard == null || isNotificationDeviceLocked(" in policy)
        assertTrue(
            "re-reads App Lock notification admission after keyguard check",
            "appLockAllowsNotifications = appLock.notificationActionsAllowed" in policy,
        )
        assertTrue("fails closed on read failure", ".getOrDefault(false)" in policy)
        assertTrue(
            "the late refresh tells the coordinator whether MDK stores the sender's picture (#6081)",
            "preWarmNotificationPictures(update, firstPost.engineMuted, storedSender.held)" in
                mainSource("state/AppStateNotificationContent.kt").functionBody("prepareLateNotificationIdentity") &&
                "preWarm(update, engineMuted, senderStored, notificationPicturePermission(update))" in
                mainSource("state/NotificationPictureHold.kt"),
        )

        val appLock = mainSource("state/AppLockController.kt").functionBody("isNotificationActionsAllowedAt")
        assertTrue(
            "re-checks screenVisible and evaluationPending coherently",
            "&& !screenVisible && !evaluationPending" in appLock,
        )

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
            "preWarm rechecks lock and chat before and after permit admission",
            "allowRemoteFetch = { !remoteAvatarFetchLocked() && mayRequest() }" in preWarmHelper,
        )
    }

    /** Source invariant: final I/O permit boundaries and cached group fallback gate on lock. */
    @Test
    fun notificationAvatarPermitBoundariesGateOnDeviceAndAppLock() {
        val skipsFetch = mainSource("core/AvatarImageLoader.kt").functionBody("skipsFetch")
        assertTrue(
            "AvatarImageLoader asks every caller again inside skipsFetch after permit acquisition",
            "request.callers.allRefuse(lock)" in skipsFetch,
        )

        val groupLoader = mainSource("core/GroupAvatarImageLoader.kt")
        assertTrue(
            "GroupAvatarImageLoader asks its callers before and after acquiring loadPermits",
            "allowRemoteFetch?.invoke() == false" in groupLoader.functionBody("load") &&
                "!mayStart()" in groupLoader.functionBody("fetchAndDecodeGroupAvatar"),
        )

        val content = mainSource("state/AppStateNotificationContent.kt")
        val lateLoader = content.functionBody("latePictureLoader")
        val hold = mainSource("state/NotificationPictureHold.kt")
        assertTrue(
            "the gate holds a picture for a lock and for a chat that withholds it",
            "notificationRemoteAvatarFetchAllowed() &&" in hold &&
                "notificationRowAllowsPictures(update)) &&" in hold &&
                "runtime.chatListRow(update.accountRef, update.groupIdHex)" in hold &&
                "!original.isWithheld()" in hold &&
                "conversationControllers.newestMatching(account, group)" in hold,
        )
        val encrypted = content.functionBody("encryptedGroupIdentityLoader")
        assertTrue("peeks cached group URL bitmap", "::cachedGroupUrlNotificationBitmap" in encrypted)
        listOf(lateLoader, encrypted).forEach { loader ->
            assertTrue("captures the chat gate", "val mayRequest = notificationPicturePermission(update" in loader)
            assertTrue("passes it into the loader", "allowRemoteFetch = mayRequest" in loader)
        }
        val screen = mainSource("ui/common/GroupAvatar.kt").functionBody("rememberEncryptedGroupAvatar")
        assertTrue("shared download gate", listOf(screen, encrypted).all { "downloadGroupPicture(" in it })
        val transfer = mainSource("state/GroupPictureDownload.kt").substringAfter("marmotTransfer {", "")
        val recheck = transfer.indexOf("if (mayStart())")
        assertTrue(
            "asks again inside marmotTransfer immediately before downloadGroupBlossomImage",
            transfer.indexOf("pictureRow(account, groupId)") in 0 until recheck &&
                recheck in 0 until transfer.indexOf("downloadGroupBlossomImage("),
        )
    }

    /** Source invariant: presenter, chat-list warming, and profile pre-warm obey lock without Binder fan-out. */
    @Test
    fun notificationAvatarPresenterAndPreWarmAvoidMainThreadBinderFanOut() {
        val resolveBitmap =
            mainSource("notifications/LocalNotificationPresenterEnrichment.kt")
                .functionBody("resolveNotificationAvatarBitmap")
        assertTrue(
            "presenter passes lock gate into loadBitmap",
            "allowRemoteFetch = allowRemoteAvatarFetch" in resolveBitmap,
        )
        assertTrue("presenter restricts private fallbacks", "restrictNotificationAvatarSource(" in resolveBitmap)

        val warmMedia = mainSource("state/ChatListPhotoThumbnailWarm.kt").functionBody("warmVisibleChatListMedia")
        assertTrue("warmVisibleChatListMedia checks lock once", "notificationRemoteAvatarFetchAllowed()" in warmMedia)
        assertTrue("warmVisibleChatListMedia passes lockChecked = true", "lockChecked = true" in warmMedia)

        val warmAgain =
            mainSource("state/ChatListStoredPictureWarm.kt").functionBody("warmStoredPicturesOfCurrentChats")
        assertTrue("later warm triggers check lock", "!notificationRemoteAvatarFetchAllowed()) return" in warmAgain)

        val profileHost = mainSource("state/AppProfilePresentationHost.kt")
        assertTrue(
            "Main-thread profile pre-warm gate uses cheap App Lock check without Binder fan-out",
            "!state.appLock.notificationActionsAllowed" in profileHost,
        )
        assertTrue(
            "Off-main profile pre-warm gate uses authoritative notificationRemoteAvatarFetchAllowed",
            "fun isRemoteAvatarFetchAllowed(): Boolean = state.notificationRemoteAvatarFetchAllowed()" in profileHost,
        )
    }

    /** Positive control: the real WhiteNoiseAppState.notificationAvatarCoordinator fetches when unlocked. */
    @Test
    fun realCoordinatorPositiveControlFetchesWhenUnlockedAndAppLockOff() =
        runBlocking {
            val state = testAppState(freshPrefs(requireUnlock = false))
            assertTrue(
                "POST_NOTIFICATIONS must be granted so canPostNotifications passes",
                state.localNotificationPresenter.canPostNotifications(),
            )
            assertTrue(state.notificationRemoteAvatarFetchAllowed())

            val warmed = state.notificationAvatarCoordinator.preWarm(dmUpdate(), engineMuted = false)
            assertEquals(SENDER_URL, warmed.senderAvatarUrl)
            awaitFetched(SENDER_URL)
            assertTrue("real coordinator fetched sender avatar when unlocked", SENDER_URL in fetchedUrls)
        }

    /** #6081: with MDK's copy stored, the real coordinator resolves the sender's address but never contacts it. */
    @Test
    fun storedSenderPictureIsNeverDownloadedByWebAddress() =
        runBlocking {
            val state = testAppState(freshPrefs(requireUnlock = false))
            assertTrue(state.notificationRemoteAvatarFetchAllowed())

            val warmed =
                state.notificationAvatarCoordinator.preWarm(dmUpdate(), engineMuted = false, senderStored = true)
            delay(150L)
            assertEquals("a failed read must not trigger a URL fetch", null, warmed.senderAvatarUrl)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** Cold-start process with App Lock enabled (before UI mounts) blocks all remote avatar pre-warming. */
    @Test
    fun coldStartWithAppLockEnabledBlocksRemotePreWarmBeforeUiMounts() =
        runBlocking {
            val state = testAppState(freshPrefs(requireUnlock = true, delay = AppLockDelay.FifteenMinutes))
            assertTrue(state.localNotificationPresenter.canPostNotifications())
            assertFalse("UI never mounted so screenVisible is false", state.appLock.screenVisible)
            assertTrue("persisted App Lock state is loaded on cold start", state.appLock.required)
            assertFalse(
                "cold-start App Lock blocks remote avatar fetches",
                state.notificationRemoteAvatarFetchAllowed(),
            )

            val warmed = state.notificationAvatarCoordinator.preWarm(dmUpdate(), engineMuted = false)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)

            val controller = ChatsController(state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
            try {
                controller.preWarmNotificationAvatars(acceptedChatItem())
                state.preWarmProfileAvatar(SENDER_HEX, MediaTrustDomain.publicProfiles(ACCOUNT_REF))
                assertFalse("no pre-warm queued while locked", AvatarImageLoader.isInFlightForTest(SENDER_URL))
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** Backgrounding with App Lock enabled immediately blocks remote pre-warming even though screenVisible is false. */
    @Test
    fun backgroundedWithAppLockEnabledBlocksRemotePreWarm() =
        runBlocking {
            val state = testAppState(freshPrefs(requireUnlock = true, delay = AppLockDelay.Immediately))
            assertTrue(state.localNotificationPresenter.canPostNotifications())
            state.appLock.markUnlockSucceeded(nowMillis = 10_000L, nowElapsedRealtime = 10_000L)
            state.appLock.onAppBackgrounded(nowMillis = 11_000L, nowElapsedRealtime = 11_000L)

            assertFalse(state.appLock.screenVisible)
            assertFalse(state.appLock.notificationActionsAllowed)
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val warmed = state.notificationAvatarCoordinator.preWarm(dmUpdate(), engineMuted = false)
            assertNull(warmed.senderAvatarUrl)
            assertNull(warmed.groupAvatarUrl)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** A locked device blocks remote avatar pre-warming and presenter fetches even when App Lock is off. */
    @Test
    fun deviceLockedBlocksRemoteAvatarFetchesEvenWhenAppLockIsOff() =
        runBlocking {
            val state = testAppState(freshPrefs(requireUnlock = false))
            assertTrue(state.localNotificationPresenter.canPostNotifications())
            assertFalse(state.appLock.required)
            assertTrue(state.appLock.notificationActionsAllowed)

            setDeviceLocked(true)
            assertTrue(isNotificationDeviceLocked(context))
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val warmed = state.notificationAvatarCoordinator.preWarm(dmUpdate(), engineMuted = false)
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
                    dmUpdate(),
                )
            assertNull(resolved.first)
            assertNull(resolved.second)

            val controller = ChatsController(state, ACCOUNT_REF, memberSnapshotLoader = { _, _ -> emptyList() })
            try {
                controller.preWarmNotificationAvatars(acceptedChatItem())
                state.preWarmProfileAvatar(SENDER_HEX, MediaTrustDomain.publicProfiles(ACCOUNT_REF))
                assertEquals(emptyList<String>(), fetchedUrls.toList())
            } finally {
                controller.onCleared()
            }
        }

    /** Missing or unavailable KeyguardManager fails closed instead of assuming the device is unlocked. */
    @Test
    fun nullKeyguardManagerFailsClosed() {
        val nullKeyguardContext =
            object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this

                override fun getSystemService(name: String): Any? =
                    when (name) {
                        Context.KEYGUARD_SERVICE -> null
                        else -> super.getSystemService(name)
                    }
            }
        assertTrue(isNotificationDeviceLockedOrUnavailable(nullKeyguardContext))
        val state = testAppState(freshPrefs(requireUnlock = false), contextOverride = nullKeyguardContext)
        assertFalse(state.notificationRemoteAvatarFetchAllowed())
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
                        dmUpdate(),
                    )
                assertNotNull("local private contact picture still resolves while locked", localResolved.second)
                assertEquals(emptyList<String>(), fetchedUrls.toList())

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
                        dmUpdate(),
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

            val state = testAppState(freshPrefs(requireUnlock = true, delay = AppLockDelay.Immediately))
            setDeviceLocked(true)
            assertFalse(state.notificationRemoteAvatarFetchAllowed())

            val ready = state.readyNotificationAvatars(dmUpdate(), acceptedChatItem())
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
                    dmUpdate(),
                )
            assertSame(cachedGroup, resolved.first)
            assertSame(cachedSender, resolved.second)
            assertEquals(emptyList<String>(), fetchedUrls.toList())
        }

    /** Waits deterministically up to a bounded deadline for [url] to be recorded by the test fetcher. */
    private suspend fun awaitFetched(url: String) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (url !in fetchedUrls && System.nanoTime() < deadline) {
            delay(10L)
        }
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
    private fun testAppState(
        prefs: SharedPreferences,
        contextOverride: Context = context,
    ): WhiteNoiseAppState =
        WhiteNoiseAppState(
            context = contextOverride,
            draftStore = DraftStore(StateBNoDrafts),
            accountIdHexResolver = { null },
            accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, SELF_HEX)),
            activeAccountRef = ACCOUNT_REF,
            preferences = prefs,
            profileReader = { null },
        ).apply {
            runtimeMirrors.blocks.install(BlockListSnapshotFfi(0uL, emptyList()), accountRef = ACCOUNT_REF)
            profiles.seedPresentationForTest(
                SENDER_HEX,
                ProfilePresentation(displayName = "Alice", avatarUrl = SENDER_URL),
            )
        }

    /** Builds a direct-message notification update carrying a remote sender avatar URL. */
    private fun dmUpdate() =
        stateBNotificationUpdate().copy(
            notificationKey = "message:$ACCOUNT_REF:msg-5394",
            trigger = NotificationTriggerFfi.NEW_MESSAGE,
            accountRef = ACCOUNT_REF,
            accountIdHex = SELF_HEX,
            groupIdHex = GROUP_ID,
            isDm = true,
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

package dev.ipf.whitenoise.android.state

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.text.input.TextFieldValue
import dev.ipf.marmotkit.AppGroupHydrationQuarantineReasonFfi
import dev.ipf.marmotkit.AppQuarantinedGroupFfi
import dev.ipf.marmotkit.AttachmentDeclaredMatchFfi
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentKindFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentOpenClassFfi
import dev.ipf.marmotkit.AttachmentVerificationFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.marmotkit.RelayFailureFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.audio.VoiceDraftStore
import dev.ipf.whitenoise.android.audio.VoiceNoteKey
import dev.ipf.whitenoise.android.audio.minimalCleanM4aBytes
import dev.ipf.whitenoise.android.media.AttachmentHandoffRegistry
import dev.ipf.whitenoise.android.media.MediaCacheDirs
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.notifications.CONVERSATION_CHANNEL_OWNERS_PREFS
import dev.ipf.whitenoise.android.notifications.NotificationChannelSpec
import dev.ipf.whitenoise.android.notifications.conversationShortcutId
import dev.ipf.whitenoise.android.notifications.sha256Hex
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Native acknowledgement loss must never masquerade as durable local sign-out. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36])
internal class AccountSignOutFailureTest : ExternalSignerSignOutFixture() {
    /** Unknown durable status retains the session instead of guessing that cleanup committed. */
    @Test
    fun thrownReplyAndFailedStatusReadKeepTheActiveAccount() =
        runMainLooperTest {
            signOutFailure = IllegalStateException("synthetic reply failure")
            listAccountsFailure = IllegalStateException("synthetic read failure")
            val state = appState()
            markReady(state)
            assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())
            assertEquals(accountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertFalse(state.accounts.single().signedOut)
            assertEquals(1, listAccountsCalls.get())
            assertFalse(nativePushEnabled)
            assertColdBootstrap(nativeAccounts(), accountRef)
        }

    /** Losing a reply after native commit still retires the local account and preserves a signed-in successor. */
    @Test
    fun thrownReplyAfterNativeCommitCompletesLocalSignOutAndSelectsSuccessor() =
        runMainLooperTest {
            signOutFailure = IllegalStateException("synthetic lost reply")
            persistSignedOutBeforePartialFailure = true
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            val state = appState(profileReader = { null })
            assertEquals(SignOutCompletion.RelayCleanupIncomplete, state.signOutActiveAccount())
            assertEquals(otherAccountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertTrue(state.accounts.first { it.label == accountRef }.signedOut)
        }

    /** With another signed-in account, the root never renders the signed-out welcome between the two sessions. */
    @Test
    fun signOutWithSignedInSuccessorNeverRendersSignedOutWelcome() =
        runBlocking {
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "dd".repeat(32)))
            val state = appState(profileReader = { null })
            markReady(state)
            val welcomeRendered = welcomeRenderedDuringUiSignOut(state)
            assertFalse(welcomeRendered)
            assertEquals(otherAccountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertFalse(state.signOutHandoverPending())
        }

    /** Signing out the last account still lands on the welcome screen. */
    @Test
    fun lastAccountSignOutStillRendersWelcome() =
        runBlocking {
            val state = appState()
            markReady(state)
            val welcomeRendered = welcomeRenderedDuringUiSignOut(state)
            assertTrue(welcomeRendered)
            assertNull(state.activeAccountRef)
            assertEquals(AppPhase.Onboarding, state.phase)
            assertFalse(state.signOutHandoverPending())
        }

    /** The default UI path shows failure while startup sees the same still-signed-in native account. */
    @Test
    fun defaultUiSignOutFailureIsHonestAcrossColdBootstrap() =
        runMainLooperTest {
            signOutFailure = IllegalStateException("synthetic native rejection")
            val state = appState()
            markReady(state)
            context
                .getSharedPreferences("whitenoise", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString("active_account", accountRef)
                .commit()
            dev.ipf.whitenoise.android.ui.settings
                .signOutActiveAccount(state, deleteKeyPackages = true)
            awaitUiSignOut(state)
            assertEquals(AppText.Resource(R.string.toast_couldnt_sign_out), state.toast?.title)
            assertNull(state.transientNotice)
            assertEquals(accountRef, state.activeAccountRef)
            assertEquals(AppPhase.Ready, state.phase)
            assertEquals(
                accountRef,
                context
                    .getSharedPreferences("whitenoise", android.content.Context.MODE_PRIVATE)
                    .getString("active_account", null),
            )
            assertColdBootstrap(nativeAccounts(), accountRef)
        }

    /** Confirmed native commit with a lost reply stays signed out on restart and reports unknown relay cleanup. */
    @Test
    fun confirmedNativeSignOutSurvivesLostReplyAndColdBootstrap() =
        runMainLooperTest {
            signOutFailure = IllegalStateException("synthetic lost reply")
            persistSignedOutBeforePartialFailure = true
            val state = appState()
            markReady(state)
            dev.ipf.whitenoise.android.ui.settings
                .signOutActiveAccount(state, deleteKeyPackages = true)
            awaitUiSignOut(state)
            assertEquals(AppText.Resource(R.string.toast_signed_out_relay_cleanup_incomplete), state.toast?.title)
            assertNull(state.activeAccountRef)
            assertEquals(AppPhase.Onboarding, state.phase)
            assertTrue(state.accounts.single().signedOut)
            assertColdBootstrap(nativeAccounts(), null)
        }

    /** Confirmed native sign-out with unfinished local cleanup reports signed out, not a failed sign-out (#3626). */
    @Test
    fun partialReplyAfterConfirmedSignOutReportsSignedOutWithLocalCleanupIncomplete() =
        runMainLooperTest {
            signOutOutcome =
                signOutOutcome.copy(
                    localCleanup = dev.ipf.marmotkit.LocalCleanupReportFfi(false, "account worker still active"),
                )
            persistSignedOutBeforePartialFailure = true
            val state = appState()
            markReady(state)
            dev.ipf.whitenoise.android.ui.settings
                .signOutActiveAccount(state, deleteKeyPackages = true)
            awaitUiSignOut(state)
            assertEquals(AppText.Resource(R.string.toast_signed_out_local_cleanup_incomplete), state.toast?.title)
            assertNull(state.activeAccountRef)
            assertEquals(AppPhase.Onboarding, state.phase)
            assertTrue(state.accounts.single().signedOut)
            assertColdBootstrap(nativeAccounts(), null)
        }

    /** Ordinary relay failures remain best-effort cleanup after a successful native local commit. */
    @Test
    fun typedRelayFailureStillCompletesLocalSignOut() =
        runMainLooperTest {
            signOutOutcome = signOutOutcome.copy(keyPackageFailures = listOf(RelayFailureFfi("", "unavailable")))
            val state = appState()
            assertEquals(SignOutCompletion.RelayCleanupIncomplete, state.signOutActiveAccount())
            assertNull(state.activeAccountRef)
            assertEquals(AppPhase.Onboarding, state.phase)
            assertTrue(state.accounts.single().signedOut)
        }

    /** Transient chat-list and quarantined-group read errors are retried before native sign-out revocation. */
    @Test
    fun captureAccountKnownGroupIdsRetriesTransientNativeReadsAndSavesOwners() =
        runBlocking {
            val chatGroup = "aa".repeat(16)
            val quarantinedGroup = "bb".repeat(16)
            val chatAttempts = AtomicInteger(0)
            val quarantinedAttempts = AtomicInteger(0)
            chatListReply = {
                if (chatAttempts.incrementAndGet() == 1) error("transient chatList lock")
                listOf(chatRow(chatGroup))
            }
            quarantinedGroupsReply = {
                if (quarantinedAttempts.incrementAndGet() == 1) error("transient quarantinedGroups lock")
                listOf(
                    AppQuarantinedGroupFfi(quarantinedGroup, AppGroupHydrationQuarantineReasonFfi.OPEN_MLS_LOAD_FAILED),
                )
            }
            val ownerPrefs = context.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
            ownerPrefs.edit().clear().commit()
            val state = appState()
            val captured = checkNotNull(state.captureAccountKnownGroupIds(accountRef))
            assertEquals(2, chatAttempts.get())
            assertEquals(2, quarantinedAttempts.get())
            assertTrue(chatGroup in captured)
            assertTrue(quarantinedGroup in captured)
            val stored = ownerPrefs.getStringSet(sha256Hex(accountRef), emptySet()).orEmpty()
            assertTrue(checkNotNull(conversationShortcutId(accountRef, chatGroup)) in stored)
            assertTrue(checkNotNull(conversationShortcutId(accountRef, quarantinedGroup)) in stored)
        }

    /** Permanent inventory read errors still capture mounted chats and never trap sign-out on a degraded store. */
    @Test
    fun permanentInventoryReadFailureUsesMountedChatsWithoutBlockingSignOut() =
        runMainLooperTest {
            val mountedGroup = "cc".repeat(16)
            val chatAttempts = AtomicInteger(0)
            chatListReply = {
                chatAttempts.incrementAndGet()
                error("corrupted chat table")
            }
            quarantinedGroupsReply = { error("corrupted quarantine table") }
            val state = appState()
            val controller = ChatsController(state, accountRef) { _, _ -> emptyList() }
            try {
                state.attachChatsController(controller)
                controller.setChatListVisible(false)
                controller.applyChatListRow(chatRow(mountedGroup))
                controller.setChatListVisible(true)
                val captured = checkNotNull(state.captureAccountKnownGroupIds(accountRef))
                assertEquals(3, chatAttempts.get())
                assertTrue(mountedGroup in captured)
                assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
            } finally {
                controller.onCleared()
            }
        }

    /** Multi-account sign-out and wipe abort before native revocation if reads fail with an unowned :conv: channel. */
    @Test
    fun multiAccountSignOutAndWipeAbortBeforeRevocationWhenInventoryFailsWithUnownedChannel() =
        runMainLooperTest {
            val unmountedGroup = "dd".repeat(16)
            val shortcutId = checkNotNull(conversationShortcutId(accountRef, unmountedGroup))
            val channelId = "${NotificationChannelSpec.GROUP_MESSAGES.id}:conv:$shortcutId"
            val manager = checkNotNull(context.getSystemService(NotificationManager::class.java))
            val ownerPrefs = context.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
            ownerPrefs.edit().clear().commit()
            manager.createNotificationChannel(
                NotificationChannel(channelId, "Secret Upgrade Chat", NotificationManager.IMPORTANCE_DEFAULT),
            )
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "ee".repeat(32)))
            chatListReply = { error("corrupted chat table") }
            quarantinedGroupsReply = { error("corrupted quarantine table") }
            val state = appState(profileReader = { null })
            try {
                assertEquals(SignOutCompletion.AccountCleanupIncomplete, state.signOutActiveAccount())
                assertEquals(0, signOutCalls.get())
                assertEquals(0, nativeDisableCalls.get())
                assertEquals(accountRef, state.activeAccountRef)
                assertNull(state.signOutAndWipeActiveAccount())
                assertEquals(0, wipeCalls.get())
                assertEquals(accountRef, state.activeAccountRef)
                chatListReply = { listOf(chatRow(unmountedGroup)) }
                quarantinedGroupsReply = { emptyList() }
                assertEquals(SignOutCompletion.Complete, state.signOutActiveAccount())
                assertNull(manager.getNotificationChannel(channelId))
            } finally {
                manager.deleteNotificationChannel(channelId)
                ownerPrefs.edit().clear().commit()
            }
        }

    /** Owner-record persistence retries transient failures and aborts sign-out and wipe before native revocation. */
    @Test
    fun ownerRecordSaveRetriesAndAbortsSignOutAndWipeBeforeNativeRevocationWhenUnsaved() =
        runMainLooperTest {
            val groupHex = "ef".repeat(16)
            val ownerPrefs = context.getSharedPreferences(CONVERSATION_CHANNEL_OWNERS_PREFS, Context.MODE_PRIVATE)
            ownerPrefs.edit().clear().commit()
            chatListReply = { listOf(chatRow(groupHex)) }
            quarantinedGroupsReply = { emptyList() }
            try {
                val transientAttempts = AtomicInteger(0)
                val recoveringState =
                    appState(ownerContext = ownerSaveFailureContext { transientAttempts.incrementAndGet() <= 2 })
                val captured = checkNotNull(recoveringState.captureAccountKnownGroupIds(accountRef))
                assertEquals(3, transientAttempts.get())
                assertTrue(groupHex in captured)
                ownerPrefs.edit().clear().commit()
                val persistentAttempts = AtomicInteger(0)
                val failingState =
                    appState(
                        ownerContext =
                            ownerSaveFailureContext {
                                persistentAttempts.incrementAndGet()
                                true
                            },
                    )
                assertEquals(SignOutCompletion.AccountCleanupIncomplete, failingState.signOutActiveAccount())
                assertEquals(3, persistentAttempts.get())
                assertEquals(0, signOutCalls.get())
                assertEquals(0, nativeDisableCalls.get())
                assertEquals(accountRef, failingState.activeAccountRef)
                assertNull(failingState.signOutAndWipeActiveAccount())
                assertEquals(6, persistentAttempts.get())
                assertEquals(0, wipeCalls.get())
                assertEquals(accountRef, failingState.activeAccountRef)
            } finally {
                ownerPrefs.edit().clear().commit()
            }
        }

    /** Plain sign-out reports local cleanup incomplete when session media deletion fails, while keeping drafts. */
    @Test
    fun failedSessionMediaDeletionDuringPlainSignOutReportsLocalCleanupIncomplete() =
        runMainLooperTest {
            val state = appState()
            markReady(state)
            val groupHex = "ab".repeat(16)
            state.draftStore.set(accountRef, groupHex, TextFieldValue("keep this text draft"))
            (context.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication)
                ?.awaitStartupPlaybackSweepForTests()
            val voiceCacheDir = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
            val cachedAudio = File(voiceCacheDir, "decrypted.m4a").apply { writeText("plaintext") }
            assertTrue(voiceCacheDir.setWritable(false))
            val completion =
                try {
                    state.signOutActiveAccount()
                } finally {
                    assertTrue(voiceCacheDir.setWritable(true))
                }
            assertEquals(SignOutCompletion.SignedOutLocalCleanupIncomplete, completion)
            assertNull(state.activeAccountRef)
            assertTrue(state.accounts.single().signedOut)
            assertEquals("keep this text draft", state.draftStore.get(accountRef, groupHex))
            assertTrue("blocked session media remained on disk", cachedAudio.isFile)
            assertTrue("a subsequent cleanup succeeds once writable", state.wipeSignedOutMedia(accountRef))
            assertFalse(cachedAudio.exists())
        }

    /** Failed handoff lease retirement during sign-out still wipes decrypted session media on disk. */
    @Test
    fun failedHandoffRetirementDuringPlainSignOutStillWipesDecryptedMedia() =
        runBlocking {
            val state = appState()
            markReady(state)
            (context.applicationContext as? dev.ipf.whitenoise.android.WhiteNoiseApplication)
                ?.awaitStartupPlaybackSweepForTests()
            val accountsRoot = attachmentHandoffAccountsRoot(context).apply { mkdirs() }
            val lease = "0123456789abcdef0123456789abcdef"
            val handoffFile =
                File(accountsRoot, "acct1/handoff/$lease/note.pdf").apply {
                    parentFile?.mkdirs()
                    writeText("pdf")
                }
            val coordinator = failingReleaseHandoffCoordinator(accountsRoot, lease, handoffFile)
            state.installAttachmentHandoffsForTesting(coordinator)
            try {
                val handle =
                    coordinator.acquireMessageHandoff(
                        MessageHandoffRequest(
                            accountRef = accountRef,
                            groupIdHex = "ab".repeat(16),
                            target = NativeAttachmentTarget("aa".repeat(32), "aa".repeat(32), 0),
                        ),
                    )!!
                handle.markDispatched()

                val voiceCacheDir = File(context.cacheDir, MediaCacheDirs.VOICE).apply { mkdirs() }
                val cachedAudio = File(voiceCacheDir, "decrypted-signout.m4a").apply { writeText("plaintext") }

                val cleaned = state.wipeSignedOutMedia(accountRef)
                assertFalse("failed handoff release must report incomplete cleanup", cleaned)
                assertFalse("decrypted media must still be wiped even when handoff release fails", cachedAudio.exists())
            } finally {
                accountsRoot.deleteRecursively()
            }
        }

    /** Builds a Robolectric-safe handoff coordinator whose native lease release always fails with Io. */
    private fun failingReleaseHandoffCoordinator(
        accountsRoot: File,
        lease: String,
        handoffFile: File,
    ): AttachmentHandoffCoordinator =
        AttachmentHandoffCoordinator(
            authority = attachmentHandoffAuthority(context),
            gateway =
                object : AttachmentHandoffGateway {
                    /** Returns a synthetic confined handoff record for [handoffFile]. */
                    override suspend fun openMessageHandoff(
                        accountRef: String,
                        groupIdHex: String,
                        target: AttachmentLocalTargetFfi,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi =
                        AttachmentHandoffFfi(
                            lease = lease,
                            path = handoffFile.absolutePath,
                            byteCount = handoffFile.length().toULong(),
                            mediaType = "application/pdf",
                            fileName = "note.pdf",
                            verification =
                                AttachmentVerificationFfi(
                                    kind = AttachmentKindFfi.PDF,
                                    declaredMatch = AttachmentDeclaredMatchFfi.MATCHES,
                                    declaredMediaType = "application/pdf",
                                    openClass = AttachmentOpenClassFfi.DOCUMENT,
                                    fileName = "note.pdf",
                                ),
                        )

                    /** Unused in sign-out media wipe tests. */
                    override suspend fun openDraftHandoff(
                        accountRef: String,
                        revision: MessageDraftRevisionFfi,
                        attachmentId: String,
                        control: HandoffTransferControl,
                    ): AttachmentHandoffFfi? = null

                    /** Simulates a persistent native Io failure during handoff release. */
                    override suspend fun releaseHandoff(lease: String) = throw MarmotKitException.Io("busy")
                },
            revokeGrant = {},
            allowedRoot = { accountsRoot },
            registry = AttachmentHandoffRegistry(),
            newControl = ::noopHandoffTransferControl,
            releaseRetryDelaysMs = listOf(1L),
        )

    /** Builds a no-op Robolectric-safe transfer control. */
    private fun noopHandoffTransferControl(): HandoffTransferControl =
        object : HandoffTransferControl {
            override fun cancel() = Unit

            override fun isCancelled(): Boolean = false

            override fun processedBytes(): ULong = 0uL

            override fun close() = Unit
        }

    /** Failed voice-draft deletion during plain sign-out reports incomplete cleanup and retries across restart. */
    @Test
    fun failedVoiceDraftDeletionDuringPlainSignOutRetriesAcrossRestartWithoutTouchingOtherAccounts(): Unit =
        runMainLooperTest {
            val store = VoiceDraftStore(context.noBackupFilesDir.resolve("voice-drafts"))
            val groupHex = "cd".repeat(16)
            val departingFile = saveVoiceTake(store, accountRef, groupHex)
            val otherFile = saveVoiceTake(store, otherAccountRef, groupHex)
            additionalAccounts =
                listOf(externalSignerAccount().copy(label = otherAccountRef, accountIdHex = "ee".repeat(32)))
            val state = appState(profileReader = { null })
            markReady(state)
            val departingDir = checkNotNull(departingFile.parentFile)
            assertTrue(departingDir.setWritable(false))
            val (completion, recorded) =
                try {
                    // Sign-out's refresh queued a retry: retire it, and let the read wait for one already running.
                    val outcome = state.signOutActiveAccount().also { state.accountListLifetime.advance() }
                    outcome to state.readAccountWipeCleanup { pendingFor(accountRef) }
                } finally {
                    assertTrue(departingDir.setWritable(true))
                }
            assertEquals(SignOutCompletion.SignedOutLocalCleanupIncomplete, completion)
            assertTrue(departingFile.isFile)
            assertNotNull("sign-out must persist a voice-only retry obligation", recorded)
            assertTrue(recorded?.voiceOnly == true)
            assertTrue(recorded?.removed == true)
            assertNull(recorded?.shareAccount)

            // Recreate app state to simulate process restart with the departing account signed out.
            val recreated = appState(profileReader = { null })
            val restartedAccounts = nativeAccounts()
            recreated.scheduleAccountResidueReconciliation(
                restartedAccounts,
                recreated.accountListLifetime.advance(),
            )
            withTimeout(10_000L) { while (departingFile.exists()) delay(10L) }
            assertNull(recreated.readAccountWipeCleanup { pendingFor(accountRef) })
            assertTrue("another account's voice take must survive the retry", otherFile.isFile)

            // A later session's recording for the same account must never be touched after cleanup finished.
            val laterSessionTake = saveVoiceTake(store, accountRef, groupHex)
            recreated.scheduleAccountResidueReconciliation(
                restartedAccounts,
                recreated.accountListLifetime.advance(),
            )
            delay(50L)
            assertTrue("completed retry must not delete a later session's voice take", laterSessionTake.isFile)
            assertTrue(store.purgeAccount(accountRef))
            assertTrue(store.purgeAccount(otherAccountRef))
        }

    private fun saveVoiceTake(
        store: VoiceDraftStore,
        account: String,
        groupHex: String,
    ): File {
        val key = VoiceNoteKey(account, groupHex)
        val capture =
            store.recordingDirectory(key).resolve("voice-fixture.m4a").apply { writeBytes(minimalCleanM4aBytes()) }
        return checkNotNull(store.commit(key, capture, 2_000L, stopReason = null)).file
    }

    /** Fails only owner-store commits while keeping every other preference namespace operational. */
    private fun ownerSaveFailureContext(shouldFail: () -> Boolean): Context =
        object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this

            override fun getSharedPreferences(
                name: String,
                mode: Int,
            ): SharedPreferences {
                val original = super.getSharedPreferences(name, mode)
                if (name != CONVERSATION_CHANNEL_OWNERS_PREFS) return original
                return object : SharedPreferences by original {
                    override fun edit(): SharedPreferences.Editor {
                        val editor = original.edit()
                        return object : SharedPreferences.Editor by editor {
                            override fun putStringSet(
                                key: String?,
                                values: MutableSet<String>?,
                            ): SharedPreferences.Editor = apply { editor.putStringSet(key, values) }

                            override fun commit(): Boolean = if (shouldFail()) false else editor.commit()
                        }
                    }
                }
            }
        }

    /** Pump the actual app-owned UI mutation rather than substituting a direct completion mapper. */
    private suspend fun awaitUiSignOut(state: WhiteNoiseAppState) {
        withTimeout(10_000L) {
            while (state.signOutInProgress) {
                shadowOf(android.os.Looper.getMainLooper()).idle()
                delay(1L)
            }
        }
    }

    /** Runs the Settings sign-out and reports whether any state write left the root on the onboarding welcome. */
    private suspend fun welcomeRenderedDuringUiSignOut(state: WhiteNoiseAppState): Boolean {
        val rendered = AtomicBoolean(false)
        val observer =
            Snapshot.registerGlobalWriteObserver {
                if (state.phase == AppPhase.Onboarding && !state.signOutHandoverPending()) rendered.set(true)
            }
        try {
            dev.ipf.whitenoise.android.ui.settings
                .signOutActiveAccount(state, deleteKeyPackages = true)
            awaitUiSignOut(state)
        } finally {
            observer.dispose()
        }
        return rendered.get()
    }

    /** Read the fake's durable native state independently of Android's post-operation account cache. */
    private fun nativeAccounts() = listOf(externalSignerAccount(signedOut = engineSignedOut)) + additionalAccounts

    /** A fresh runtime consumes the durable native snapshot and the saved host selection without reactivation. */
    private suspend fun assertColdBootstrap(
        accounts: List<dev.ipf.marmotkit.AccountSummaryFfi>,
        expectedRef: String?,
    ) {
        val fixture =
            NotificationBootstrapTestFixture(
                context = context,
                accounts = accounts,
                initialActiveAccountRef = null,
                emitStartupNotification = false,
            )
        try {
            fixture.bootstrap()
            assertEquals(expectedRef, fixture.appState.activeAccountRef)
            assertEquals(if (expectedRef == null) AppPhase.Onboarding else AppPhase.Ready, fixture.appState.phase)
            assertTrue(fixture.signInRequests.isEmpty())
        } finally {
            fixture.close()
        }
    }
}

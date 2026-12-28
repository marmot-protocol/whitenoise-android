package dev.ipf.whitenoise.android.ui.conversation.media

import android.content.Context
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AttachmentHandoffFfi
import dev.ipf.marmotkit.AttachmentLocalTargetFfi
import dev.ipf.marmotkit.AttachmentPageReadFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.MediaAttachmentOutcomeFfi
import dev.ipf.marmotkit.MessageDraftRevisionFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.attachmentHandoffAccountsRoot
import dev.ipf.whitenoise.android.media.attachmentHandoffAuthority
import dev.ipf.whitenoise.android.state.AppMarmotRuntime
import dev.ipf.whitenoise.android.state.AppText
import dev.ipf.whitenoise.android.state.AttachmentDownloadIntentStore
import dev.ipf.whitenoise.android.state.AttachmentHandoffCoordinator
import dev.ipf.whitenoise.android.state.AttachmentHandoffGateway
import dev.ipf.whitenoise.android.state.AttachmentInstallerHandoffRequest
import dev.ipf.whitenoise.android.state.HandoffTransferControl
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.qualifiedRequest
import dev.ipf.whitenoise.android.state.MediaDownloadIntegrationFixture.Companion.reference
import dev.ipf.whitenoise.android.state.VolatileAttachmentInstallerHandoffRecordStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.installAttachmentHandoffsForTesting
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.appString
import dev.ipf.whitenoise.android.ui.conversation.messages.ConversationMsgMediaFixtures.groupController
import dev.ipf.whitenoise.android.ui.conversation.share.ReceivedContactActions
import dev.ipf.whitenoise.android.ui.conversation.share.SharedContact
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/**
 * A downloaded attachment that MDK cannot copy out for another app, because the disk is full, asks the user to free
 * space. The composables are the production ones over a real controller; only the native boundary is replaced, and it
 * refuses every handoff copy with [MarmotKitException.StorageFull].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h800dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AttachmentStorageFullTest {
    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var fixture: MediaDownloadIntegrationFixture

    /** Retains one downloaded attachment and makes every handoff copy of it run out of space. */
    @Before
    fun setUp() {
        fixture = MediaDownloadIntegrationFixture()
        fixture.markConversationVisible()
        fixture.retainNatively(0, byteArrayOf(5, 6, 7, 8))
        fixture.state.installAttachmentHandoffsForTesting(fullDiskHandoffs())
    }

    /** Closes the fixture's caches and scopes. */
    @After
    fun tearDown() {
        fixture.close()
    }

    /** Opening a downloaded file ends at once with the storage reason, and the tap is not left pending. */
    @Test
    fun openingADownloadedFileAsksForSpace() {
        val controller = fixture.groupController()
        composeRule.setContent {
            WhiteNoiseTheme {
                MediaFileBubble(
                    messageIdHex = qualifiedRequest(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = reference(0).copy(mediaType = "application/zip", fileName = "bundle.zip"),
                    controller = controller,
                    appState = fixture.state,
                    senderKey = "sender",
                    senderDisplayName = "Sender",
                    mine = false,
                )
            }
        }
        val card = fileAttachmentCardTestTag(qualifiedRequest(0).messageIdHex, 0)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.onAllNodes(hasTestTag(card) and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag(card).performClick()

        awaitStorageNotice()
        val request = checkNotNull(controller.attachmentOpenRequest(qualifiedRequest(0).messageIdHex, 0))
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.runOnIdle { !fixture.state.attachmentOpens.hasIntent(request) }
        }
        assertTrue("an open of a downloaded file fetched it again", fixture.calls.isEmpty())
    }

    /** A contact card shows the storage reason under its own actions instead of "couldn't load". */
    @Test
    fun viewingADownloadedContactAsksForSpace() {
        val controller = fixture.groupController()
        composeRule.setContent {
            WhiteNoiseTheme {
                ReceivedContactActions(
                    contact = SharedContact(name = "Ada", phone = "+15550100", email = null),
                    messageIdHex = qualifiedRequest(0).messageIdHex,
                    attachmentIndex = 0,
                    reference = reference(0).copy(mediaType = "text/vcard", fileName = "ada.vcf"),
                    mine = false,
                    controller = controller,
                    appState = fixture.state,
                )
            }
        }
        composeRule.onNodeWithText(appString(R.string.contact_view_short)).performClick()

        val storageFull = appString(R.string.error_storage_full)
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.onAllNodesWithText(storageFull).fetchSemanticsNodes().isNotEmpty()
        }
    }

    /** Installing a downloaded APK consumes the pending request and names the full disk. */
    @Test
    fun installingADownloadedApkAsksForSpace() {
        keepInstallerRequestsInMemory()
        listApkInHistory()
        var notPersisted = false
        composeRule.setContent { WhiteNoiseTheme { attachmentInstallerHandoffEffect(fixture.state) } }
        composeRule.runOnIdle {
            fixture.state.attachmentInstallerHandoffs.request(
                // As the file card asks for it: the message is known, its source message is not.
                AttachmentInstallerHandoffRequest(qualifiedRequest(0).copy(sourceMessageIdHex = null), 1uL),
                onPersistenceFailure = { notPersisted = true },
            )
        }

        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.runOnIdle { notPersisted || fixture.state.toast != null }
        }
        assertFalse("the installer request was not persisted", notPersisted)
        awaitStorageNotice()
        composeRule.waitUntil(WAIT_MILLIS) {
            composeRule.runOnIdle { fixture.state.attachmentInstallerHandoffs.pending() == null }
        }
    }

    /** Waits for the failure notice, then checks that it names the full disk. */
    private fun awaitStorageNotice() {
        composeRule.waitUntil(WAIT_MILLIS) { composeRule.runOnIdle { fixture.state.toast != null } }
        composeRule.runOnIdle {
            assertEquals(AppText.Resource(R.string.media_couldnt_open), fixture.state.toast?.title)
            assertEquals(AppText.Resource(R.string.error_storage_full), fixture.state.toast?.detail)
        }
    }

    /** Replaces the encrypted request record, which needs the AndroidKeyStore that Robolectric does not have. */
    private fun keepInstallerRequestsInMemory() {
        AttachmentDownloadIntentStore::class.java
            .getDeclaredField("installerHandoffRecords")
            .apply { isAccessible = true }
            .set(fixture.state.attachmentDownloadIntents, VolatileAttachmentInstallerHandoffRecordStore())
    }

    /** Lists the fixture's first attachment as an APK, which the fixture itself only lists as an image. */
    private fun listApkInHistory() {
        val field = WhiteNoiseAppState::class.java.getDeclaredField("marmotRuntime").apply { isAccessible = true }
        val runtime = field.get(fixture.state) as AppMarmotRuntime
        val native =
            Proxy.newProxyInstance(
                MarmotInterface::class.java.classLoader,
                arrayOf(MarmotInterface::class.java),
            ) { _, method, args ->
                val result =
                    try {
                        method.invoke(runtime.marmot, *args.orEmpty())
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                if (result is AttachmentPageReadFfi.Page) result.withApk() else result
            } as MarmotInterface
        field.set(fixture.state, runtime.copy(marmot = native))
    }

    /** Copies the page with its first entry's reference named and typed as an Android package. */
    private fun AttachmentPageReadFfi.Page.withApk(): AttachmentPageReadFfi {
        val apk = reference(0).copy(mediaType = ANDROID_PACKAGE_MIME, fileName = "release.apk")
        val first = page.entries.first().copy(attachment = MediaAttachmentOutcomeFfi.Accepted(0u, apk))
        return AttachmentPageReadFfi.Page(page.copy(entries = listOf(first) + page.entries.drop(1)))
    }

    /** Builds a coordinator whose native copy always runs out of space. */
    private fun fullDiskHandoffs(): AttachmentHandoffCoordinator {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return AttachmentHandoffCoordinator(
            authority = attachmentHandoffAuthority(context),
            gateway = FullDiskGateway,
            revokeGrant = {},
            allowedRoot = { attachmentHandoffAccountsRoot(context) },
            newControl = { InertControl },
        )
    }

    /** Refuses every copy as MDK does when the file does not fit beside its storage reserve. */
    private object FullDiskGateway : AttachmentHandoffGateway {
        /** Reports the full disk. */
        override suspend fun openMessageHandoff(
            accountRef: String,
            groupIdHex: String,
            target: AttachmentLocalTargetFfi,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = throw MarmotKitException.StorageFull("synthetic native reserve")

        /** Unused: these tests open received attachments only. */
        override suspend fun openDraftHandoff(
            accountRef: String,
            revision: MessageDraftRevisionFfi,
            attachmentId: String,
            control: HandoffTransferControl,
        ): AttachmentHandoffFfi? = null

        /** Nothing was leased, so nothing is released. */
        override suspend fun releaseHandoff(lease: String) = Unit
    }

    /** A transfer control for copies that never start. */
    private object InertControl : HandoffTransferControl {
        /** Nothing to cancel. */
        override fun cancel() = Unit

        /** Never cancelled. */
        override fun isCancelled(): Boolean = false

        /** No bytes are copied. */
        override fun processedBytes(): ULong = 0uL

        /** Holds nothing. */
        override fun close() = Unit
    }

    private companion object {
        const val WAIT_MILLIS = 10_000L
    }
}

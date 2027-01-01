package dev.ipf.whitenoise.android.ui.conversation.messages

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarkdownAutolinkKindFfi
import dev.ipf.marmotkit.MarkdownBlockFfi
import dev.ipf.marmotkit.MarkdownDocumentFfi
import dev.ipf.marmotkit.MarkdownLinkDestinationKindFfi
import dev.ipf.whitenoise.android.media.PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME
import dev.ipf.whitenoise.android.state.MediaAutoDownloadNetwork
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.autolinkFixture
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import dev.ipf.whitenoise.android.ui.share.testAccount
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/**
 * A linked JPEG already decoded in memory is drawn in the bubble's first frame. The lifecycle is held below
 * STARTED, so the loading effect never runs and only the first composition can supply the preview.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PublicJpegMessagePreviewsFirstFrameTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val account = testAccount("alice", "aa".repeat(32))
    private val other = testAccount("bob", "bb".repeat(32))
    private val notStarted = CreatedLifecycleOwner()

    @Before
    fun clearConsent() {
        ApplicationProvider
            .getApplicationContext<Context>()
            .getSharedPreferences(PUBLIC_JPEG_PREVIEWS_PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @Test
    fun cachedPreviewIsComposedWithoutWaitingForTheLoader() {
        val appState = previewState(consent = true)
        val url = cachePreview(appState)
        show(appState, url)
        composeRule.onNodeWithTag(PREVIEW_TAG).assertExists()
    }

    /** The same visible row must resume on saver exit even when the Wi-Fi connection never changed. */
    @Test
    fun turningOffBatterySaverRestoresTheMountedPreview() {
        val appState = previewState(consent = true)
        val url = cachePreview(appState)
        appState.network.systemSaverRestrictedSnapshot = true
        notStarted.start()
        show(appState, url)
        composeRule.onNodeWithTag(PREVIEW_TAG).assertDoesNotExist()
        composeRule.runOnIdle { appState.network.systemSaverRestrictedSnapshot = false }
        composeRule.onNodeWithTag(PREVIEW_TAG).assertExists()
        composeRule.runOnIdle { appState.network.systemSaverRestrictedSnapshot = true }
        composeRule.onNodeWithTag(PREVIEW_TAG).assertExists()
    }

    @Test
    fun cachedPreviewStaysHiddenWithoutConsent() {
        val appState = previewState(consent = false)
        val url = cachePreview(appState)
        show(appState, url)
        composeRule.onNodeWithTag(PREVIEW_TAG).assertDoesNotExist()
    }

    @Test
    fun cachedPreviewStaysHiddenOffAnAllowedNetwork() {
        val appState = previewState(consent = true, network = false)
        val url = cachePreview(appState)
        show(appState, url)
        composeRule.onNodeWithTag(PREVIEW_TAG).assertDoesNotExist()
    }

    @Test
    fun cachedPreviewStaysHiddenForAnAccountThatIsNotActive() {
        val appState = previewState(consent = true, activeAccount = other)
        val url = cachePreview(appState)
        show(appState, url)
        composeRule.onNodeWithTag(PREVIEW_TAG).assertDoesNotExist()
    }

    private fun show(
        appState: WhiteNoiseAppState,
        url: String,
    ) {
        val document =
            MarkdownDocumentFfi(
                listOf(
                    MarkdownBlockFfi.Paragraph(
                        listOf(
                            autolinkFixture(
                                url,
                                MarkdownAutolinkKindFfi.URI,
                                MarkdownLinkDestinationKindFfi.WEB,
                            ),
                        ),
                    ),
                ),
                false,
                byteArrayOf(0),
            )
        composeRule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides notStarted) {
                PublicJpegMessagePreviews(appState, account.label, "msg", document, senderPubkeyHex = "ab".repeat(32))
            }
        }
    }

    /** The account, with [activeAccount] active, on validated unmetered Wi-Fi when [network], with consent as given. */
    private fun previewState(
        consent: Boolean,
        network: Boolean = true,
        activeAccount: AccountSummaryFfi = account,
    ): WhiteNoiseAppState {
        val appState = emptyAppState(accounts = listOf(account, other), activeAccountRef = activeAccount.label)

        if (network) {
            appState.network.hasActiveNetworkSnapshot = true
            appState.network.activeNetworkTypesSnapshot = setOf(MediaAutoDownloadNetwork.WiFi)
            appState.network.validatedInternetNetworks.update(1L, available = true)
        }
        assertEquals(network, appState.publicJpegPreviewNetworkAllowed())
        if (consent) {
            assertTrue(runBlocking { appState.publicJpegPreviewPreferences.setEnabled(account.accountIdHex, true) })
        }
        return appState
    }

    private fun cachePreview(appState: WhiteNoiseAppState): String {
        val output = ByteArrayOutputStream()
        assertTrue(Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 80, output))
        val bytes = output.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val url = "https://images.example/$hash.jpg"
        val owner = "${appState.runtimeGeneration}:${account.accountIdHex}"
        assertNotNull(runBlocking { appState.publicJpegPreviewLoader.load(owner, url, { true }) { _, _ -> bytes } })
        return url
    }

    private class CreatedLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry.createUnsafe(this).apply { currentState = Lifecycle.State.CREATED }
        override val lifecycle: Lifecycle get() = registry

        /** Start the lifecycle collector without recreating the message row. */
        fun start() {
            registry.currentState = Lifecycle.State.STARTED
        }
    }

    private companion object {
        const val PREVIEW_TAG = "message-public-jpeg-preview"
    }
}

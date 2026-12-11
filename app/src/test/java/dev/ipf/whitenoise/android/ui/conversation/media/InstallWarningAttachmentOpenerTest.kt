package dev.ipf.whitenoise.android.ui.conversation.media

import android.os.Looper
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.ui.common.LocalSystemAnimationsEnabled
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * Shared Media and the attachment library open files through [rememberInstallWarningAttachmentOpener]: an Android
 * package reaches the installer checks only after the reader confirms the install warning, and other files open
 * without it. The file here is not a valid package, so reaching the real opener shows up as `InvalidPackage`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-w360dp-h780dp-mdpi")
class InstallWarningAttachmentOpenerTest {
    @get:Rule val composeRule = createComposeRule()

    @get:Rule val folder = TemporaryFolder()

    @Test fun cancellingTheWarningNeverReachesTheInstallerChecks() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val result = open("wallet.apk", "application/octet-stream")
        composeRule.onNodeWithText("This file is an Android app.", substring = true).assertExists()
        assertFalse(result.isCompleted)

        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).performClick()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(result))
    }

    @Test fun continuingHandsThePackageToTheInstallerChecks() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val result = open("photo.png", "application/vnd.android.package-archive")
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).performClick()
        assertEquals(OpenAttachmentResult.InvalidPackage, await(result))
    }

    @Test fun theWarningNamesTheSenderWhenTheCallerKnowsIt() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        open("wallet.apk", "application/vnd.android.package-archive", sender = "Alice")
        composeRule.onNodeWithText("Alice sent this Android app.", substring = true).assertExists()
    }

    @Test fun aSecondPackageOpenDeclinesTheUnansweredFirst() {
        assumeTrue(BuildConfig.SELF_UPDATE_ENABLED)
        val first = open("first.apk", "application/vnd.android.package-archive")
        val second = start("second.apk", "application/vnd.android.package-archive")
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(first))
        assertFalse(second.isCompleted)

        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).performClick()
        assertEquals(OpenAttachmentResult.DestinationNotVisible, await(second))
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CANCEL_TAG).assertDoesNotExist()
    }

    @Test fun ordinaryFilesOpenWithoutTheWarning() {
        val result = open("notes.txt", "text/plain")
        await(result)
        composeRule.onNodeWithTag(RECEIVED_APK_INSTALL_CONFIRM_TAG).assertDoesNotExist()
    }

    private lateinit var opener: AttachmentOpener

    // Unconfined: the opener resumes right where the dialog answers it, with no dependence on which
    // dispatcher other tests in the same JVM left behind.
    private val scope = CoroutineScope(Dispatchers.Unconfined)

    private fun open(
        fileName: String,
        mediaType: String,
        sender: String? = null,
    ): Deferred<OpenAttachmentResult> {
        composeRule.setContent {
            WhiteNoiseTheme {
                // Without motion the dialog accepts a tap and answers at once, whatever animation state earlier tests
                // in this JVM left behind.
                CompositionLocalProvider(LocalSystemAnimationsEnabled provides false) {
                    opener = rememberInstallWarningAttachmentOpener(sender)
                }
            }
        }
        composeRule.waitForIdle()
        return start(fileName, mediaType)
    }

    private fun start(
        fileName: String,
        mediaType: String,
    ): Deferred<OpenAttachmentResult> {
        val source = folder.newFile().apply { writeText("not a package") }
        val result = scope.async { opener(source, mediaType, fileName, null, null) }
        composeRule.waitForIdle()
        return result
    }

    private fun await(result: Deferred<OpenAttachmentResult>): OpenAttachmentResult {
        composeRule.waitUntil(timeoutMillis = 5_000) {
            shadowOf(Looper.getMainLooper()).idle()
            result.isCompleted
        }
        return runBlocking { result.await() }
    }
}

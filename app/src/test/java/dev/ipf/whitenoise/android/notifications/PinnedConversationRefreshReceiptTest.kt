package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.graphics.Bitmap
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/**
 * #4847: a broad pin refresh skips a write identical to its last one, so every way a pin can change behind it must
 * make the next refresh write again, and nothing it did not write may make it write again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PinnedConversationRefreshReceiptTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val platform by lazy { PinnedShortcutTestPlatform(context) }
    private val owner by lazy { PinnedConversationShortcuts(context, platform) }
    private val receipt = ShortcutPublicationReceipt<PinRefreshFingerprint>(ConversationShortcutWrites::pins)

    /** Runs production encrypted credential storage with a deterministic key, since Robolectric has no Keystore. */
    @Before
    fun installTestKey() {
        setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
    }

    /** Keeps the fixture's key out of later test classes. */
    @After
    fun releaseTestKey() {
        setPinnedConversationTestKey(null)
    }

    /**
     * A pin removed from the launcher and requested again under another title can be installed by the launcher under
     * the same id while the chat's title is back to the first one. Its confirmed approval must make the next refresh
     * write the current title over the captured one.
     */
    @Test
    fun approvalThatReplacesAPinUnderTheSameIdIsRewritten() {
        val capability = checkNotNull(PinnedConversationTokens.create(context).issue(ACCOUNT, GROUP))
        owner.request(capability, "A", null) { true }
        platform.approve(platform.requests.single())
        refresh("A")
        refresh("A")
        assertEquals("an unchanged pin is written once", 1, platform.updates.size)

        platform.inventory = emptyList()
        owner.request(capability, "B", null) { true }
        platform.approve(platform.requests.last())
        owner.approved(capability)
        refresh("A")

        assertEquals("the replaced pin is rewritten", 2, platform.updates.size)
        val rewritten = platform.updates.last().single()
        assertEquals("A", rewritten.longLabel)
    }

    /**
     * A pin that keeps its icon because its primary picture is only trimmed from the cache is written without pixels,
     * so a fallback picture decoded again as a new bitmap must not make an identical refresh write again.
     */
    @Test
    fun fallbackPictureLeftOutOfTheIconDoesNotRewriteThePin() {
        val capability = checkNotNull(PinnedConversationTokens.create(context).issue(ACCOUNT, GROUP))
        val primary = PinnedConversationPresentation("A", currentPicture = { PinnedConversationPicture(bitmap(), "p") })
        owner.request(capability, "A", null, presentation = primary) { true }
        platform.approve(platform.requests.single())
        val trimmed =
            PinnedConversationPresentation(
                "A",
                currentPicture = { PinnedConversationPicture(bitmap(), "fallback", setOf("p")) },
            )

        assertTrue(owner.refresh(ACCOUNT, mapOf(GROUP to trimmed), receipt))
        assertTrue(owner.refresh(ACCOUNT, mapOf(GROUP to trimmed), receipt))

        assertEquals(1, platform.updates.size)
    }

    /** Refreshes [GROUP]'s pin to [title] through this test's receipt. */
    private fun refresh(title: String) {
        assertTrue(owner.refresh(ACCOUNT, mapOf(GROUP to PinnedConversationPresentation(title)), receipt))
    }

    /** A fresh decoded picture, a new object on every call as a re-decode produces. */
    private fun bitmap(): Bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)

    private companion object {
        const val ACCOUNT = "alice"
        val GROUP = "ab".repeat(16)
    }
}

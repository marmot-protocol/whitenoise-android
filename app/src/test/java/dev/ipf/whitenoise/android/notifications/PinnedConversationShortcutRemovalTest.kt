package dev.ipf.whitenoise.android.notifications

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.graphics.drawable.IconCompat
import dev.ipf.whitenoise.android.R
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import javax.crypto.spec.SecretKeySpec

/** Platform responses are scripted; actual shortcut objects and private credential storage are exercised. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PinnedConversationShortcutRemovalTest {
    /**
     * Runs production encrypted persistence with a deterministic test key instead of an unavailable Android
     * Keystore.
     */
    @Before fun installTestKey() {
        setPinnedConversationTestKey(SecretKeySpec(ByteArray(32) { it.toByte() }, "AES"))
    }

    /** Prevents the fixture's key from leaking into another sandbox or provider-failure scenario. */
    @After fun releaseTestKey() {
        setPinnedConversationTestKey(null)
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val tokens get() = PinnedConversationTokens.create(context)
    private val capability get() = requireNotNull(tokens.issue(ACCOUNT, GROUP))

    /** A pending approval arriving after deletion disables its old ID without touching the recreated pin. */
    @Test
    fun staleCallbackCannotRecreateOrDisableTheNewIncarnation() {
        val platform = PinnedShortcutTestPlatform(context)
        val owner = PinnedConversationShortcuts(context, platform)
        val old = capability
        owner.request(old, "Old conversation", null) { true }
        val oldRequest = platform.requests.single()
        owner.removeGroup(ACCOUNT, GROUP)
        assertFalse(tokens.isValid(old))
        val replacement = capability
        assertNotEquals(old.shortcutId, replacement.shortcutId)
        owner.request(replacement, "New conversation", null) { true }
        platform.approve(platform.requests.last())
        platform.approve(oldRequest)
        owner.approved(old)
        owner.approved(old)
        assertTrue(old.shortcutId in platform.disabled)
        assertFalse(replacement.shortcutId in platform.disabled)
        assertTrue(tokens.isValid(replacement))
        assertEquals(2, platform.requests.size)
    }

    /** Omission does not preserve an authority that was durably revoked before the refresh. */
    @Test
    fun revokedOmittedPinIsScrubbedAndDisabled() {
        val platform = PinnedShortcutTestPlatform(context)
        val owner = PinnedConversationShortcuts(context, platform)
        val cap = capability
        owner.request(cap, "Removed", null) { true }
        platform.approve(platform.requests.last())
        tokens.revokeGroup(ACCOUNT, GROUP)

        assertTrue(owner.refresh(ACCOUNT, emptyMap()))
        assertEquals(
            context.getString(R.string.app_name),
            platform.updates
                .single()
                .single()
                .longLabel,
        )
        assertEquals(listOf(cap.shortcutId), platform.disabled)
        assertFalse(tokens.isValid(cap))
    }

    /** A rejected redaction retires dynamic entries immediately and keeps an unusable pin for retry. */
    @Test
    fun rateLimitedRemovalRetiresThePinOnlyAfterTheRetryRedactsIt() {
        val platform = PinnedShortcutTestPlatform(context)
        val owner = PinnedConversationShortcuts(context, platform)
        val cap = capability
        owner.request(cap, "Private group", null) { true }
        platform.approve(platform.requests.single())
        val dynamicId = requireNotNull(conversationShortcutId(ACCOUNT, GROUP))
        platform.inventory +=
            ShortcutInfoCompat
                .Builder(context, dynamicId)
                .setShortLabel("Private group")
                .setIntent(platform.requests.single().intent)
                .build()

        platform.rejectNextUpdate = true
        assertTrue(runCatching { owner.removeGroup(ACCOUNT, GROUP) }.isFailure)
        assertEquals(listOf(dynamicId), platform.disabled)
        assertFalse(tokens.isValid(cap))

        owner.removeRevokedGroup(ACCOUNT, GROUP)
        val redacted = platform.updates.last().single()
        assertEquals(context.getString(R.string.app_name), redacted.longLabel)
        assertEquals(IconCompat.TYPE_RESOURCE, redacted.icon!!.type)
        assertEquals(cap.shortcutId, platform.disabled.last())
    }

    /** Inventory refresh and a late launcher callback cannot disable a revoked pin before redaction. */
    @Test
    fun revokedPinStaysAvailableForRedactionAfterThrownAndRejectedUpdates() {
        val platform = PinnedShortcutTestPlatform(context)
        val owner = PinnedConversationShortcuts(context, platform)
        val cap = capability
        owner.request(cap, "Private group", null) { true }
        platform.approve(platform.requests.single())
        platform.failNextUpdate = true
        assertTrue(runCatching { owner.removeGroup(ACCOUNT, GROUP) }.isFailure)
        assertFalse(tokens.isValid(cap))
        assertTrue(platform.disabled.isEmpty())

        platform.failNextUpdate = true
        assertTrue(runCatching { owner.approved(cap) }.isFailure)
        assertTrue(platform.disabled.isEmpty())
        platform.rejectNextUpdate = true
        assertTrue(runCatching { owner.approved(cap) }.isFailure)
        assertTrue(platform.disabled.isEmpty())

        platform.failNextUpdate = true
        platform.rejectNextUpdate = true
        assertFalse(owner.refresh(ACCOUNT, emptyMap()))
        assertTrue(platform.disabled.isEmpty())

        assertTrue(owner.refresh(ACCOUNT, emptyMap()))
        assertEquals(context.getString(R.string.app_name), platform.updates.last().single().longLabel)
        assertEquals(listOf(cap.shortcutId), platform.disabled)
        assertEquals(1, platform.requests.size)
    }

    /** A deferred channel cleanup relabels the group's pinned shortcut generically without disabling or revoking it. */
    @Test
    fun relabelGroupScrubsTheLabelWithoutDisablingTheShortcut() {
        val platform = PinnedShortcutTestPlatform(context)
        val owner = PinnedConversationShortcuts(context, platform)
        val cap = capability
        owner.request(cap, "Private group", null) { true }
        platform.approve(platform.requests.single())
        platform.updates.clear()

        owner.relabelGroup(ACCOUNT, GROUP)

        val relabeled = platform.updates.single().single()
        assertEquals(cap.shortcutId, relabeled.id)
        assertEquals(context.getString(R.string.app_name), relabeled.shortLabel.toString())
        assertTrue(platform.disabled.isEmpty())
        assertTrue(tokens.isValid(cap))
    }

    private companion object {
        const val ACCOUNT = "test-account"

        /** The 32-hex shape MDK emits for a 16-byte group ID. */
        val GROUP = "ab".repeat(16)
    }
}

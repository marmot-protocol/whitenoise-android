package dev.ipf.whitenoise.android.notifications

import android.content.Context
import android.content.Intent
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Group-removal cleanup against the real ShortcutManager. A plain emulator cannot pin a shortcut without launcher
 * consent, so this covers the dynamic-shortcut half: a label update the platform does not accept must surface as a
 * failure, and non-pinned shortcuts must still leave the real inventory.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class PinnedConversationShortcutsDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val real = AndroidPinnedShortcutPlatform(context)
    private val shortcutId = conversationShortcutId(ACCOUNT, GROUP)!!

    @Before
    fun publishPrivateShortcut() {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        val shortcut =
            ShortcutInfoCompat
                .Builder(context, shortcutId)
                .setShortLabel(PRIVATE_LABEL)
                .setLongLabel(PRIVATE_LABEL)
                .setIntent(Intent(Intent.ACTION_VIEW).setPackage(context.packageName))
                .setLongLived(true)
                .build()
        ShortcutManagerCompat.setDynamicShortcuts(context, listOf(shortcut))
        assertEquals(listOf(PRIVATE_LABEL), platformLabels())
    }

    @After
    fun removeShortcuts() {
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)
        ShortcutManagerCompat.removeLongLivedShortcuts(context, listOf(shortcutId))
    }

    @Test
    fun updateTheLauncherDidNotAcceptIsReportedWhileDynamicShortcutIsStillRemoved() {
        val rejecting =
            object : PinnedShortcutPlatform by real {
                override fun update(shortcuts: List<ShortcutInfoCompat>): Boolean = false
            }

        val owner = PinnedConversationShortcuts(context, rejecting)
        val failure = runCatching { owner.removeRevokedGroup(ACCOUNT, GROUP) }.exceptionOrNull()

        assertTrue("Expected a rejected label update to fail cleanup; got $failure", failure is IllegalStateException)
        assertTrue(platformLabels().isEmpty())
    }

    @Test
    fun acceptedUpdateCarriesGenericLabelAndRemovesShortcutFromRealInventory() {
        val sent = mutableListOf<ShortcutInfoCompat>()
        val recording =
            object : PinnedShortcutPlatform by real {
                override fun update(shortcuts: List<ShortcutInfoCompat>): Boolean {
                    sent += shortcuts
                    return real.update(shortcuts)
                }
            }

        PinnedConversationShortcuts(context, recording).removeRevokedGroup(ACCOUNT, GROUP)

        assertEquals(listOf(shortcutId), sent.map { it.id })
        assertNotEquals(PRIVATE_LABEL, sent.single().shortLabel.toString())
        assertNotEquals(PRIVATE_LABEL, sent.single().longLabel.toString())
        assertFalse(platformLabels().contains(PRIVATE_LABEL))
        assertTrue(platformLabels().isEmpty())
    }

    private fun platformLabels(): List<String> =
        ShortcutManagerCompat
            .getShortcuts(
                context,
                ShortcutManagerCompat.FLAG_MATCH_DYNAMIC or ShortcutManagerCompat.FLAG_MATCH_PINNED or
                    ShortcutManagerCompat.FLAG_MATCH_CACHED,
            ).filter { it.id == shortcutId }
            .map { it.shortLabel.toString() }

    private companion object {
        const val ACCOUNT = "device-test-account"
        const val GROUP = "device-test-group"
        const val PRIVATE_LABEL = "Private device test group"
    }
}

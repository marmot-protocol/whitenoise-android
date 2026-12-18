package dev.ipf.whitenoise.android.share

import android.content.Context
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.ipf.marmotkit.AppBlobEndpointFfi
import dev.ipf.marmotkit.AppGroupEncryptedMediaComponentFfi
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.marmotkit.AppProtocolProfileFfi
import dev.ipf.marmotkit.EncryptedMediaVersionFfi
import dev.ipf.marmotkit.SelfMembershipFfi
import dev.ipf.whitenoise.android.PullRequestDeviceSmoke
import dev.ipf.whitenoise.android.notifications.directShareConversationShortcutId
import dev.ipf.whitenoise.android.state.ChatListItem
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * #4905 against the real ShortcutManager: an unchanged chat list inside the window writes nothing, a changed one
 * publishes at once, and once the window lapses a shortcut Android dropped is published again.
 */
@PullRequestDeviceSmoke
@RunWith(AndroidJUnit4::class)
class ShareShortcutSkipDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private var clock = 1_000L
    private var writes = 0
    private val publisher =
        ShareShortcutPublisher(
            context = context,
            setDynamicShortcuts = { shortcuts: List<ShortcutInfoCompat> ->
                writes++
                ShortcutManagerCompat.setDynamicShortcuts(context, shortcuts)
            },
            unchangedInputWindowMillis = WINDOW,
            elapsedMillis = { clock },
        )

    @Before
    fun clearInventory() = ShortcutManagerCompat.removeAllDynamicShortcuts(context)

    @After
    fun removeShortcuts() = ShortcutManagerCompat.removeAllDynamicShortcuts(context)

    @Test
    fun unchangedListInsideTheWindowWritesNothing() {
        publish("a1", "a2")
        assertEquals(1, writes)
        assertEquals(ids("a1", "a2"), platformIds())

        clock += WINDOW / 2
        publish("a1", "a2")

        assertEquals("an unchanged list must not reach ShortcutManager", 1, writes)
        assertEquals(ids("a1", "a2"), platformIds())
    }

    @Test
    fun changedListInsideTheWindowPublishesAtOnce() {
        publish("a1", "a2")
        clock += WINDOW / 2

        publish("a3", "a1")

        assertEquals(2, writes)
        assertEquals(ids("a3", "a1"), platformIds())
    }

    @Test
    fun droppedShortcutReturnsOnceTheWindowLapses() {
        publish("a1", "a2")
        ShortcutManagerCompat.removeAllDynamicShortcuts(context)

        clock += WINDOW + 1
        publish("a1", "a2")

        assertEquals(ids("a1", "a2"), platformIds())
    }

    private fun publish(vararg groups: String) = publisher.publish(ACCOUNT, groups.map(::chat)) { it.group.name }

    private fun ids(vararg groups: String) = groups.map { directShareConversationShortcutId(ACCOUNT, it)!! }.toSet()

    private fun platformIds(): Set<String> = ShortcutManagerCompat.getDynamicShortcuts(context).map { it.id }.toSet()

    private companion object {
        const val ACCOUNT = "share-skip-device-account"
        const val WINDOW = 30_000L
    }
}

/** A one-member group row, the recent-chat input the publisher ranks into Direct Share targets. */
private fun chat(groupId: String): ChatListItem =
    ChatListItem(
        group =
            AppGroupRecordFfi(
                selfMembership = SelfMembershipFfi.MEMBER,
                groupIdHex = groupId,
                protocolProfile = AppProtocolProfileFfi.LEGACY,
                profilePresent = false,
                endpoint = "endpoint-$groupId",
                name = "Chat $groupId",
                description = "",
                admins = emptyList(),
                relays = emptyList(),
                nostrGroupIdHex = "nostr-$groupId",
                avatarUrl = null,
                avatarDim = null,
                avatarThumbhash = null,
                imageHashHex = null,
                encryptedMedia =
                    AppGroupEncryptedMediaComponentFfi(
                        componentId = 0x8008u,
                        component = "marmot.group.encrypted-media.v1",
                        required = true,
                        version = EncryptedMediaVersionFfi.V1,
                        mediaFormat = "encrypted-media-v1",
                        allowedLocatorKinds = listOf("blossom-v1"),
                        defaultBlobEndpoints =
                            listOf(
                                AppBlobEndpointFfi(locatorKind = "blossom-v1", baseUrl = "https://blossom.primal.net"),
                            ),
                    ),
                archived = false,
                pendingConfirmation = false,
                unrecoverable = false,
                welcomerAccountIdHex = null,
                viaWelcomeMessageIdHex = null,
                disappearingMessageSecs = 0uL,
                leaveRequestPending = false,
                leaveRequestedAtMs = null,
                leaveBlocked = false,
                disbanding = false,
                disbanded = false,
                reinitialized = false,
                successorGroupIdHex = null,
                successorStatus = null,
                disbandRequest = null,
            ),
        latest = null,
        otherMemberAccount = null,
        memberCount = 1,
        memberSnapshot = null,
    )

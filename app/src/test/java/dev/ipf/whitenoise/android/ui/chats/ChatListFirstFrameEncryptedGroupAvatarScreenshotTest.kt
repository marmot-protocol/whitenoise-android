package dev.ipf.whitenoise.android.ui.chats

import android.content.Context
import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.AvatarImageLoader
import dev.ipf.whitenoise.android.core.GroupAvatarImageLoader
import dev.ipf.whitenoise.android.core.encryptedGroupAvatarCacheKey
import dev.ipf.whitenoise.android.state.ChatListAvatarSeed
import dev.ipf.whitenoise.android.state.ChatListAvatarSource
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.DraftStore
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsFixtures
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual contract for #2091: encrypted group avatars on the first committed frame. */
@Config(qualifiers = "w360dp-h780dp-mdpi")
class ChatListFirstFrameEncryptedGroupAvatarScreenshotTest : ShotsComposeV2Test() {
    @Before fun resetLoaders() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
    }

    @After fun clearLoaders() {
        AvatarImageLoader.clear()
        AvatarImageLoader.resetProfileImageFetcherForTests()
        GroupAvatarImageLoader.clear()
    }

    @Test fun cachedEncryptedGroupAvatarFirstFrameLight() {
        captureEncryptedGroupAvatar(darkTheme = false, amoled = false, themeName = "light")
    }

    @Test fun cachedEncryptedGroupAvatarFirstFrameDark() {
        captureEncryptedGroupAvatar(darkTheme = true, amoled = false, themeName = "dark")
    }

    @Test fun cachedEncryptedGroupAvatarFirstFrameAmoled() {
        captureEncryptedGroupAvatar(darkTheme = true, amoled = true, themeName = "amoled")
    }

    @Test fun namedGroupWithoutOwnAvatarUsesMonogram() {
        captureRow(encryptedGroupItem(hash = null), appState(), "chat_list_named_group_monogram_light")
    }

    @Test fun accountAEncryptedGroupAvatarFirstFrame() {
        val accountAKey = encryptedGroupAvatarCacheKey(ACCOUNT_REF_A, GROUP_ID, IMAGE_HASH_A)
        GroupAvatarImageLoader.putCached(accountAKey, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.RED))
        captureRow(encryptedGroupItem(hash = IMAGE_HASH_A), appState(), "${PREFIX}_account_a_light")
    }

    @Test fun accountBDoesNotReuseAccountAFirstFrameSeed() {
        val item = encryptedGroupItem(IMAGE_HASH_A, firstFrameAvatar = staleSeedA())
        captureRow(item, appState(accountRef = ACCOUNT_REF_B, accountId = ACCOUNT_ID_B), "${PREFIX}_account_b_light")
    }

    @Test fun cachedEncryptedHashAFirstFrame() {
        val oldKey = encryptedGroupAvatarCacheKey(ACCOUNT_REF_A, GROUP_ID, IMAGE_HASH_A)
        GroupAvatarImageLoader.putCached(oldKey, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.RED))
        captureRow(encryptedGroupItem(hash = IMAGE_HASH_A), appState(), "${PREFIX}_hash_a_light")
    }

    @Test fun changedHashMissesUntilNewHashIsCached() {
        val item = encryptedGroupItem(IMAGE_HASH_B, firstFrameAvatar = staleSeedA())
        captureRow(item, appState(), "${PREFIX}_hash_miss_light")
    }

    @Test fun legacyUrlPrecedesEncryptedImage() {
        AvatarImageLoader.putCached(GROUP_AVATAR_URL, AvatarScreenshotFixtures.distinctAvatarBitmap(Color.GREEN))
        val seed = staleSeedA()
        val item = encryptedGroupItem(IMAGE_HASH_A, avatarUrl = GROUP_AVATAR_URL, firstFrameAvatar = seed)
        captureRow(item, appState(), "${PREFIX}_url_precedence_light")
    }

    @Test fun pendingConfirmationKeepsFallback() {
        val item = encryptedGroupItem(IMAGE_HASH_A, pendingConfirmation = true, firstFrameAvatar = staleSeedA())
        captureRow(item, appState(), "${PREFIX}_pending_light")
    }

    @Test fun cancelledLoadKeepsFallback() {
        GroupAvatarImageLoader.clear()
        captureRow(encryptedGroupItem(hash = IMAGE_HASH_A), appState(), "${PREFIX}_miss_light")
    }

    private fun captureEncryptedGroupAvatar(
        darkTheme: Boolean,
        amoled: Boolean,
        themeName: String,
    ) {
        GroupAvatarImageLoader.clear()
        val item = encryptedGroupItem(hash = IMAGE_HASH_A, firstFrameAvatar = staleSeedA())
        captureRow(item, appState(), "${PREFIX}_$themeName", darkTheme, amoled)
    }

    private fun captureRow(
        item: ChatListItem,
        appState: WhiteNoiseAppState,
        name: String,
        darkTheme: Boolean = false,
        amoled: Boolean = false,
    ) {
        composeRule.setContent {
            WhiteNoiseTheme(darkTheme = darkTheme, amoled = amoled) {
                Surface(color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxWidth().testTag(SCREENSHOT_TAG)) {
                        ChatRow(
                            item = item,
                            appState = appState,
                            interactionsEnabled = false,
                            onClick = {},
                            onOpenProfile = {},
                        )
                    }
                }
            }
        }
        composeRule.onNodeWithTag(SCREENSHOT_TAG).captureRoboImage("src/test/snapshots/$name.png")
    }

    private fun appState(
        accountRef: String = ACCOUNT_REF_A,
        accountId: String = ACCOUNT_ID_A,
    ): WhiteNoiseAppState {
        val context = ApplicationProvider.getApplicationContext<Context>()
        return WhiteNoiseAppState(
            context = context,
            draftStore = DraftStore(ShotsFixtures.NoDrafts),
            accountIdHexResolver = { accountId },
            accounts =
                listOf(ShotsFixtures.account(accountRef, accountId)),
            activeAccountRef = accountRef,
        )
    }

    private fun encryptedGroupItem(
        hash: String? = IMAGE_HASH_A,
        avatarUrl: String? = null,
        pendingConfirmation: Boolean = false,
        firstFrameAvatar: ChatListAvatarSeed? = null,
    ) = ChatListItem(
        group = encryptedGroup(hash = hash, avatarUrl = avatarUrl, pendingConfirmation = pendingConfirmation),
        latest = null,
        otherMemberAccount = null,
        memberCount = 3,
        memberSnapshot = null,
        firstFrameAvatar = firstFrameAvatar,
    )

    private fun staleSeedA() =
        ChatListAvatarSeed(
            source = ChatListAvatarSource.ENCRYPTED_GROUP,
            key = encryptedGroupAvatarCacheKey(ACCOUNT_REF_A, GROUP_ID, IMAGE_HASH_A),
            image = AvatarScreenshotFixtures.distinctAvatarBitmap(Color.RED),
        )

    private fun encryptedGroup(
        hash: String?,
        avatarUrl: String? = null,
        pendingConfirmation: Boolean = false,
    ) = ShotsFixtures
        .group(
            groupIdHex = GROUP_ID,
            name = "Weekend hikers",
            admins = emptyList(),
            nostrGroupIdHex = "33".repeat(32),
            encryptedMedia = ShotsFixtures.encryptedMedia("https://blossom.primal.net"),
        ).copy(
            avatarUrl = avatarUrl,
            imageHashHex = hash,
            pendingConfirmation = pendingConfirmation,
        )

    private companion object {
        const val SCREENSHOT_TAG = "chat-list-first-frame-encrypted-group-avatar"
        const val PREFIX = "chat_list_first_frame_encrypted_group_avatar"
        const val ACCOUNT_REF_A = "account-a"
        const val ACCOUNT_REF_B = "account-b"
        val ACCOUNT_ID_A = "aa".repeat(32)
        val ACCOUNT_ID_B = "bb".repeat(32)
        val GROUP_ID = "44".repeat(32)
        val IMAGE_HASH_A = "66".repeat(32)
        val IMAGE_HASH_B = "77".repeat(32)
        const val GROUP_AVATAR_URL = "https://profiles.example/group.jpg"
    }
}

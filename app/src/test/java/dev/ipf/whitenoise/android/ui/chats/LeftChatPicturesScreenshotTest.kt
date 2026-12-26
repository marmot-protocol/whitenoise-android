package dev.ipf.whitenoise.android.ui.chats

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.marmotkit.AppGroupRecordFfi
import dev.ipf.whitenoise.android.state.ChatsController
import dev.ipf.whitenoise.android.state.ConversationController
import dev.ipf.whitenoise.android.state.attachChatListKnowing
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.GROUP_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.INVITER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_MEMBER
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.OTHER_PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.InvitedProfileFixture.Companion.PICTURE_URL
import dev.ipf.whitenoise.android.ui.chats.newchat.NewGroupRecipientPickerScreen
import dev.ipf.whitenoise.android.ui.conversation.ConversationScope
import dev.ipf.whitenoise.android.ui.group.GroupDetailsScreen
import dev.ipf.whitenoise.android.ui.screenshot.ShotsComposeV2Test
import dev.ipf.whitenoise.android.ui.screenshot.ShotsLook
import org.junit.After
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

/**
 * A chat the user left beside one that is still joined, whose pictures come from the same hosts (#6279). Every frame
 * first checks which pictures were really requested, so initials cannot be a picture that is still loading.
 */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class LeftChatPicturesScreenshotTest : ShotsComposeV2Test() {
    private val direct = InvitedProfileFixture(image = ::publishedImage)
    private val group = InvitedProfileFixture(directMessage = false, image = ::publishedImage)
    private val people = ChatPictureStage(composeRule)
    private var conversation: ConversationController? = null
    private val chatLists = mutableListOf<ChatsController>()

    /** Closes the open chat and the chat lists, and restores the process-wide image loader. */
    @After
    fun tearDown() {
        conversation?.onCleared()
        chatLists.forEach(ChatsController::onCleared)
        people.close()
        group.close()
        direct.close()
    }

    /** Archived with a left group and a left direct chat above a joined group, in light. */
    @Test
    fun archivedLight() = captureArchived(ShotsLook.Light, "light")

    /** The same rows in dark. */
    @Test
    fun archivedDark() = captureArchived(ShotsLook.Dark, "dark")

    /** The same rows on a narrow right-to-left screen with large text. */
    @Test
    @Config(qualifiers = "en-w320dp-h780dp-mdpi")
    fun archivedNarrowLargeRtl() = captureArchived(ShotsLook.LargeRtl, "narrow_large_rtl")

    /** Chat info of a group the user left. */
    @Test
    fun chatInfoLight() = captureChatInfo(group.left(), emptySet(), "chat_info_light")

    /** Chat info of the same group while the user is in it, whose picture the frame above withholds. */
    @Test
    fun joinedChatInfoLight() = captureChatInfo(group.accepted(), setOf(GROUP_PICTURE_URL), "chat_info_joined_light")

    /**
     * New group with two people of a group the user left. Hana is also in a joined group, and only her picture is
     * requested.
     */
    @Test
    fun newGroupPeopleLight() {
        val chat = people.open(direct = false, image = ::publishedImage, otherMemberKnown = true) { left() }
        people.attachChatList(chat.group)
        people.knownFrom(chat.group, INVITER, OTHER_MEMBER)
        people.knownFrom(people.otherGroup(), OTHER_MEMBER)
        composeRule.setContent {
            people.fixture.Shell(conversation = null) {
                Page { NewGroupRecipientPickerScreen(people.fixture.state, remember { mutableStateListOf() }, {}, {}) }
            }
        }
        composeRule.onNodeWithText("Hana").assertExists()
        people.checks.awaitDrawn(OTHER_PICTURE_URL)
        capture("new_group_people_light")
    }

    /**
     * Records the rows of Archived in [look]. The chat lists know all three chats, and only the joined group asks for
     * its picture.
     */
    private fun captureArchived(
        look: ShotsLook,
        name: String,
    ) {
        val cinema = group.accepted().copy(name = "Cinema", groupIdHex = "88".repeat(32))
        chatLists += group.state.attachChatListKnowing(group.left(), cinema)
        chatLists += direct.state.attachChatListKnowing(direct.left())
        composeRule.setContent {
            group.Shell(conversation = null, look) {
                Page {
                    Row(group, group.left().copy(avatarUrl = LEFT_GROUP_PICTURE_URL))
                    Row(direct, direct.left())
                    Row(group, cinema)
                }
            }
        }
        composeRule.onNodeWithText("Cinema").assertExists()
        PictureRequestChecks(composeRule, direct).assertNone("the direct chat")
        PictureRequestChecks(composeRule, group).awaitDrawn(GROUP_PICTURE_URL)
        capture("archived_$name")
    }

    /** Records chat info of [record] after it asked for exactly [requested]. */
    private fun captureChatInfo(
        record: AppGroupRecordFfi,
        requested: Set<String>,
        name: String,
    ) {
        val chat = group.conversation(record.copy(avatarUrl = GROUP_PICTURE_URL)).also { conversation = it }
        composeRule.setContent {
            group.Shell(chat) {
                ConversationScope(chat, ACCOUNT_REF, chat.group.groupIdHex) {
                    Page { GroupDetailsScreen(group.state, chat, onBack = {}, onLeft = {}) }
                }
            }
        }
        PictureRequestChecks(composeRule, group).awaitDrawn(*requested.toTypedArray())
        capture(name)
    }

    /** One archived row of [fixture]'s account. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Row(
        fixture: InvitedProfileFixture,
        record: AppGroupRecordFfi,
    ) {
        val pictured = if (record.avatarUrl == null && record.name.isNotEmpty()) GROUP_PICTURE_URL else record.avatarUrl
        val item = fixture.row(record.copy(archived = true, avatarUrl = pictured))
        ChatRow(item = item, appState = fixture.state, onClick = {}, onOpenProfile = {})
    }

    /** The app's page background behind [content]. */
    @Composable
    @Suppress("FunctionNaming")
    private fun Page(content: @Composable () -> Unit) = Surface(Modifier.fillMaxSize()) { Column { content() } }

    /** Records the whole page. */
    private fun capture(name: String) {
        composeRule.onRoot().captureRoboImage("src/test/snapshots/left_chat_$name.png")
    }

    /** Waits until exactly [pictures] were requested and are on the page, or until it can ask for none any more. */
    private fun PictureRequestChecks.awaitDrawn(vararg pictures: String) {
        await(*pictures)
        settleUntil("${pictures.toList()} are drawn") { (publishedPixels() > 0) == pictures.isNotEmpty() }
    }

    /** How many pixels of the page can only come from a [publishedImage]. */
    private fun publishedPixels(): Int {
        val page = composeRule.onRoot().captureToImage().asAndroidBitmap()
        val pixels = IntArray(page.width * page.height)
        page.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
        return pixels.count { it == PERSON_COLOR || it == PUBLISHED_COLOR }
    }

    /** A plain picture with a dot, which cannot be mistaken for initials. */
    private fun publishedImage(url: String): ByteArray {
        val bitmap = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        Canvas(bitmap).run {
            drawColor(if (url == PICTURE_URL) PERSON_COLOR else PUBLISHED_COLOR)
            drawCircle(100f, 100f, 50f, Paint().apply { color = Color.WHITE })
        }
        return ByteArrayOutputStream()
            .also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
            .toByteArray()
    }

    private companion object {
        const val LEFT_GROUP_PICTURE_URL = "https://pictures.example/left-book-club.png"
        val PERSON_COLOR = Color.rgb(200, 80, 30)
        val PUBLISHED_COLOR = Color.rgb(20, 90, 160)
    }
}

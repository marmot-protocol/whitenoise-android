package dev.ipf.whitenoise.android.ui.screenshot

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.state.ChatStorageEntry
import dev.ipf.whitenoise.android.state.KeepMediaPeriod
import dev.ipf.whitenoise.android.state.ManageStorageUiState
import dev.ipf.whitenoise.android.state.StorageMigration
import dev.ipf.whitenoise.android.state.StorageUsage
import dev.ipf.whitenoise.android.state.StoredAttachment
import dev.ipf.whitenoise.android.state.StoredAttachmentsUiState
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.cacheMediaThumbnail
import dev.ipf.whitenoise.android.state.mediaCacheKey
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationMode
import dev.ipf.whitenoise.android.ui.conversation.media.DocumentSaveDestinationPreference
import dev.ipf.whitenoise.android.ui.settings.LocalStorageChatTitles
import dev.ipf.whitenoise.android.ui.settings.ManageStorageActions
import dev.ipf.whitenoise.android.ui.settings.ManageStorageContent
import dev.ipf.whitenoise.android.ui.settings.StorageDocumentDestinationState
import dev.ipf.whitenoise.android.ui.settings.StoredAttachmentsActions
import dev.ipf.whitenoise.android.ui.settings.StoredAttachmentsContent
import org.junit.Test
import org.robolectric.annotation.Config

/** Manage Storage: the overview's usage, actions and chats, its loading and empty states, and attachment lists. */
@Config(qualifiers = "w360dp-h1000dp-mdpi")
class ManageStorageScreenScreenshotTest : ShotsComposeTest() {
    private val context: Context = ApplicationProvider.getApplicationContext()

    /** Light theme with figures, Keep media and chats. */
    @Test
    @Config(qualifiers = "w360dp-h1500dp-mdpi")
    fun overviewLight() = overview("manage_storage_light", Populated)

    /** RTL at 200 %: the legend and chat sizes wrap and mirror. */
    @Test
    @Config(qualifiers = "w360dp-h2600dp-mdpi")
    fun overviewRtlLargeFont() {
        overview("manage_storage_rtl_large_font", Populated, ShotsLook.LargeRtl)
    }

    /** Tapping a legend row highlights its category: the header names its size and share, other segments fade. */
    @Test
    @Config(qualifiers = "w360dp-h1500dp-mdpi")
    fun overviewHighlighted() =
        overview("manage_storage_highlighted", Populated) {
            composeRule.onAllNodesWithTag("storage.legend")[0].performClick()
        }

    /** Before the first figures: Calculating over a pulsing track, actions disabled. */
    @Test fun overviewLoading() = overview("manage_storage_loading", ManageStorageUiState())

    /** A paused migration explains what is needed while chats are still loading. */
    @Test fun overviewMigrationEmpty() = overview("manage_storage_migration_empty", MigrationEmpty)

    /** A revoked chosen document folder shows an explicit recovery prompt in AMOLED theme. */
    @Test
    @Config(qualifiers = "w360dp-h1500dp-mdpi")
    fun overviewDocumentFolderUnavailableAmoled() =
        overview(
            "manage_storage_document_folder_unavailable_amoled",
            Populated,
            look = ShotsLook.Amoled,
            documentDestination =
                StorageDocumentDestinationState(
                    preference =
                        DocumentSaveDestinationPreference(
                            mode = DocumentSaveDestinationMode.CHOSEN_FOLDER,
                            folderTreeUri = "content://test/tree/projects",
                            folderDisplayName = "Projects",
                        ),
                    folderAvailable = false,
                ),
        )

    /** The account's largest attachments with two selected and the selection bar. */
    @Test fun largestSelecting() = attachments("manage_storage_largest_selecting", groupIdHex = null)

    /**
     * One chat's list right to left at double text size, with a long name, a right-to-left name and an untranslated
     * size line, so name isolation, the middle ellipsis and the Remove all subtitle keep their order.
     */
    @Test fun chatAttachmentsRtlLargeFont() {
        val rows = RtlRows + LargestRows.filter { it.groupIdHex == DESIGN }
        attachments("manage_storage_chat_rtl_large_font", DESIGN, rows, ShotsLook.LargeRtl)
    }

    /** Long right-to-left names keep their extension in a left-to-right list too. */
    @Test fun rightToLeftNames() {
        val name = ARABIC_REPORT.removeSuffix(".pdf")
        val hebrew = "\u05EA\u05D5\u05DB\u05E0\u05D9\u05EA \u05D4\u05D2\u05D9\u05E0\u05D4 ".repeat(4).trim()
        val rows =
            listOf("$name $name $name.pdf", "$hebrew.html").mapIndexed { index, long ->
                stored(DESIGN, "n$index", 2 * MB, "application/pdf", long, JAN_20_2026)
            }
        attachments("manage_storage_right_to_left_names", DESIGN, rows)
    }

    /** A later chat can still be cleared when the refreshed overview no longer supplies its unique byte count. */
    @Test fun chatWithoutOverviewFigures() {
        val slot = LargestRows.first()
        attachments(
            "manage_storage_chat_without_figures",
            groupIdHex = slot.groupIdHex,
            rows = listOf(slot, slot.copy(attachmentIndex = 1)),
            storage = Populated.copy(chats = Populated.chats.drop(1), chatsComplete = false),
        )
        composeRule.onNodeWithTag("storage.chat.remove_all").performClick()
        composeRule.onNode(isDialog()).captureRoboImage("src/test/snapshots/manage_storage_clear_without_figures.png")
    }

    private fun overview(
        name: String,
        state: ManageStorageUiState,
        look: ShotsLook = ShotsLook.Light,
        documentDestination: StorageDocumentDestinationState = StorageDocumentDestinationState(),
        interact: () -> Unit = {},
    ) {
        val appState = testAppState(name)
        render(look) {
            ManageStorageContent(
                appState,
                state,
                onBack = {},
                actions =
                    ManageStorageActions(
                        onRefresh = {},
                        onAction = {},
                        onOpenList = {},
                        onLoadMoreChats = {},
                        documentDestination = documentDestination,
                    ),
            )
        }
        interact()
        composeRule.waitForIdle()
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /** Render the loaded attachment rows independently of the overview page that supplies chat totals. */
    private fun attachments(
        name: String,
        groupIdHex: String?,
        rows: List<StoredAttachment> = LargestRows.filter { groupIdHex == null || it.groupIdHex == groupIdHex },
        look: ShotsLook = ShotsLook.Light,
        storage: ManageStorageUiState = Populated,
    ) {
        val appState = testAppState(name)
        val list =
            StoredAttachmentsUiState(
                items = rows,
                complete = true,
                selected = if (groupIdHex == null) rows.take(2).mapTo(HashSet()) { it.key } else emptySet(),
            )
        seedThumbnails(appState, rows)
        render(look) {
            StoredAttachmentsContent(
                appState = appState,
                storage = storage,
                list = list,
                groupIdHex = groupIdHex,
                onBack = {},
                actions = StoredAttachmentsActions({}, {}, {}, {}, {}),
            )
        }
        composeRule.onRoot().captureRoboImage("src/test/snapshots/$name.png")
    }

    /**
     * Gives the video and the photo among [rows] a decoded thumbnail, as a session that already showed them would hold,
     * so the list draws real previews beside the kind glyphs of the file and the voice note.
     */
    private fun seedThumbnails(
        appState: WhiteNoiseAppState,
        rows: List<StoredAttachment>,
    ) {
        val tones =
            mapOf(
                "video/mp4" to Pair(0xFF35506B.toInt(), 0xFFE0A458.toInt()),
                "image/jpeg" to Pair(0xFF4F7A4A.toInt(), 0xFFF2E3B3.toInt()),
            )
        composeRule.runOnUiThread {
            rows.filter { it.mediaType in tones && it.fileName.isNotEmpty() }.forEach { row ->
                val (top, bottom) = tones.getValue(row.mediaType)
                val key = mediaCacheKey(ACCOUNT_REF, row.groupIdHex, row.messageIdHex, row.attachmentIndex)
                appState.cacheMediaThumbnail(key, gradient(top, bottom))
            }
        }
    }

    private fun gradient(
        top: Int,
        bottom: Int,
    ): Bitmap {
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val edge = size.toFloat()
        val paint = Paint().apply { shader = LinearGradient(0f, 0f, 0f, edge, top, bottom, Shader.TileMode.CLAMP) }
        Canvas(bitmap).drawRect(0f, 0f, edge, edge, paint)
        return bitmap
    }

    private fun render(
        look: ShotsLook,
        content: @Composable () -> Unit,
    ) {
        composeRule.setThemedContent(look) {
            CompositionLocalProvider(LocalStorageChatTitles provides { ChatTitles[it] }, content = content)
        }
        composeRule.waitForIdle()
    }

    private fun testAppState(name: String): WhiteNoiseAppState =
        ShotsSettingsFixtures.settingsAppState(
            activeAccountRef = ACCOUNT_REF,
            accounts = listOf(ShotsFixtures.account(ACCOUNT_REF, "ab".repeat(32))),
            context = context,
            preferences = ShotsSettingsFixtures.clearedPrefs("manage-storage-screenshot-$name", context),
        )

    private companion object {
        const val ACCOUNT_REF = "account-a"
        const val MB = 1_000_000L
        val DESIGN = "d1".repeat(32)
        val FAMILY = "f2".repeat(32)
        val ANA = "a3".repeat(32)
        val ChatTitles = mapOf(DESIGN to "Design team", FAMILY to "Family", ANA to "Ana")

        val Populated =
            ManageStorageUiState(
                usage = StorageUsage(1_910 * MB, 214, 310 * MB, 40 * MB, 96 * MB, 54 * MB),
                keepMedia = KeepMediaPeriod.Forever,
                chats =
                    listOf(
                        ChatStorageEntry(DESIGN, 1_120 * MB, 88),
                        ChatStorageEntry(FAMILY, 610 * MB, 96),
                        ChatStorageEntry(ANA, 180 * MB, 30),
                    ),
                chatsComplete = true,
            )

        val MigrationEmpty =
            ManageStorageUiState(
                usage = StorageUsage(860 * MB, 41, 1_240 * MB, 0, 18 * MB, 0, StorageMigration.Paused, 220 * MB),
                keepMedia = KeepMediaPeriod.ThirtyDays,
            )

        /** Noon UTC on fixed days, so the dates read the same in any test time zone. */
        const val MAR_14_2026 = 1_773_489_600L
        const val SEP_2_2025 = 1_756_814_400L
        const val JAN_20_2026 = 1_768_910_400L
        const val OCT_30_2026 = 1_793_361_600L

        val LargestRows =
            listOf(
                stored(DESIGN, "m1", 412 * MB, "video/mp4", "Offsite recap - full session recording.mp4", MAR_14_2026),
                stored(FAMILY, "m2", 188 * MB, "video/mp4", "", SEP_2_2025),
                stored(DESIGN, "m3", 64 * MB, "application/pdf", "Q3 roadmap.pdf", JAN_20_2026),
                stored(ANA, "m4", 12 * MB, "image/jpeg", "IMG_2041.jpg", OCT_30_2026),
                stored(DESIGN, "m5", 3 * MB, "audio/ogg", "voice-note.ogg", 0),
            )

        /** A right-to-left name in the design chat, "third quarter report.pdf" in Arabic. */
        const val ARABIC_REPORT =
            "\u062A\u0642\u0631\u064A\u0631 \u0627\u0644\u0631\u0628\u0639 " +
                "\u0627\u0644\u062B\u0627\u0644\u062B.pdf"
        val RtlRows = listOf(stored(DESIGN, "m6", 2 * MB, "application/pdf", ARABIC_REPORT, JAN_20_2026))

        /** A retained attachment named [fileName] and received at [receivedAt], zero when unknown. */
        @Suppress("LongParameterList")
        fun stored(
            group: String,
            message: String,
            bytes: Long,
            type: String,
            fileName: String,
            receivedAt: Long,
        ): StoredAttachment {
            val id = message.padEnd(64, '0')
            return StoredAttachment(group, id, id, 0, bytes, type, receivedAt, fileName)
        }
    }
}

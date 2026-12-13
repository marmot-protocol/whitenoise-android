package dev.ipf.whitenoise.android.ui.screenshot

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import com.dropbox.differ.SimpleImageComparator
import com.github.takahirom.roborazzi.RoborazziOptions
import com.github.takahirom.roborazzi.captureRoboImage
import dev.ipf.whitenoise.android.core.ContactsFileFormat
import dev.ipf.whitenoise.android.state.ContactsImportAccount
import dev.ipf.whitenoise.android.state.ContactsImportCandidate
import dev.ipf.whitenoise.android.state.ContactsImportPlan
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactsImportDialogState
import dev.ipf.whitenoise.android.ui.chats.newchat.ContactsImportReviewDialog
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseTheme
import org.junit.Test
import org.robolectric.annotation.Config

/** Visual baselines for contacts CSV/JSON import review and partial retry dialogs (#5162). */
@Config(qualifiers = "en-w360dp-h780dp-mdpi")
class ContactsImportScreenshotTest : ShotsComposeV2Test() {
    @Test
    fun reviewLight() = capture(sampleReview(), "contacts_import_review_light.png")

    @Test
    fun reviewAmoledRtl() =
        capture(
            state = sampleReview(),
            fileName = "contacts_import_review_amoled_rtl.png",
            dark = true,
            amoled = true,
            rtl = true,
        )

    @Test
    fun reviewLargeFont() =
        capture(
            state = sampleReview(),
            fileName = "contacts_import_review_large_font.png",
            fontScale = 2f,
            roborazziOptions = FADING_SCROLL_GLYPH_TOLERANCE,
        )

    @Test
    fun partialDark() =
        capture(
            state =
                ContactsImportDialogState.Partial(
                    accountLabel = "Alex (npub1alex…7k2p)",
                    addedCount = 3,
                    remainingCandidates =
                        listOf(
                            ContactsImportCandidate("c".repeat(64), "npub1" + "c".repeat(58), "Carol"),
                            ContactsImportCandidate("d".repeat(64), "npub1" + "d".repeat(58), "Dave"),
                        ),
                    completedHexes = setOf("a".repeat(64), "b".repeat(64), "e".repeat(64)),
                    errorDetail = "Could not reach relay. Try again.",
                ),
            fileName = "contacts_import_partial_dark.png",
            dark = true,
        )

    private fun capture(
        state: ContactsImportDialogState,
        fileName: String,
        dark: Boolean = false,
        amoled: Boolean = false,
        rtl: Boolean = false,
        fontScale: Float = 1f,
        roborazziOptions: RoborazziOptions = RoborazziOptions(),
    ) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                WhiteNoiseTheme(darkTheme = dark, amoled = amoled, fontScale = fontScale) {
                    Surface(Modifier.fillMaxSize()) {
                        ContactsImportReviewDialog(
                            state = state,
                            ownerKey = "shot",
                            onConfirmImport = {},
                            onRetryMissing = {},
                            onCancelOrDismiss = {},
                        )
                    }
                }
            }
        }
        composeRule.onRoot().captureRoboImage(
            filePath = "src/test/snapshots/$fileName",
            roborazziOptions = roborazziOptions,
        )
    }

    private companion object {
        // Large-font review overflows into fadingVerticalScroll; ARM64/x86_64 Skia alpha rounding in the
        // DstIn fade band differs by up to 2/255 per channel while still failing any >= 3/255 pixel delta.
        val FADING_SCROLL_GLYPH_TOLERANCE =
            RoborazziOptions(
                compareOptions =
                    RoborazziOptions.CompareOptions(imageComparator = SimpleImageComparator(maxDistance = 0.015f)),
            )
    }

    private fun sampleReview(): ContactsImportDialogState.Review =
        ContactsImportDialogState.Review(
            ContactsImportPlan(
                format = ContactsFileFormat.Csv,
                account =
                    ContactsImportAccount(
                        accountRef = "acct-alex",
                        accountIdHex = "0".repeat(64),
                        displayName = "Alex",
                        shortNpub = "npub1alex…7k2p",
                    ),
                newFollows =
                    listOf(
                        ContactsImportCandidate("a".repeat(64), "npub1" + "a".repeat(58), "Nora"),
                        ContactsImportCandidate("b".repeat(64), "npub1" + "b".repeat(58), "Eric Hughes"),
                        ContactsImportCandidate("c".repeat(64), "npub1" + "c".repeat(58), null),
                    ),
                duplicateCount = 2,
                invalidCount = 1,
            ),
        )
}

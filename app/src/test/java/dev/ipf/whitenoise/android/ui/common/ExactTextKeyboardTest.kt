package dev.ipf.whitenoise.android.ui.common

import android.text.InputType
import android.view.inputmethod.EditorInfo
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.requestFocus
import dev.ipf.marmotkit.OnboardingActionFfi
import dev.ipf.marmotkit.OnboardingStepFfi
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.appMainKotlinFiles
import dev.ipf.whitenoise.android.media.ImageSearchClient
import dev.ipf.whitenoise.android.media.ImageSearchResult
import dev.ipf.whitenoise.android.state.FolderField
import dev.ipf.whitenoise.android.state.FolderMode
import dev.ipf.whitenoise.android.state.SmartFolderFilter
import dev.ipf.whitenoise.android.state.StickerLibrary
import dev.ipf.whitenoise.android.ui.conversation.stickers.StickerBrowserPage
import dev.ipf.whitenoise.android.ui.group.ImageSearchSheet
import dev.ipf.whitenoise.android.ui.onboarding.FirstRunFindPage
import dev.ipf.whitenoise.android.ui.onboarding.setup.SetupEditor
import dev.ipf.whitenoise.android.ui.onboarding.setup.SetupEditorContent
import dev.ipf.whitenoise.android.ui.onboarding.setup.SetupEditorFields
import dev.ipf.whitenoise.android.ui.onboarding.setup.relayRepairFixture
import dev.ipf.whitenoise.android.ui.onboarding.setup.withRelayDeclaration
import dev.ipf.whitenoise.android.ui.setUiOtherContent
import dev.ipf.whitenoise.android.ui.settings.AddRelaySheet
import dev.ipf.whitenoise.android.ui.settings.AgentKeyReviewScreen
import dev.ipf.whitenoise.android.ui.settings.FolderPeople
import dev.ipf.whitenoise.android.ui.settings.FullSpectrumColorPicker
import dev.ipf.whitenoise.android.ui.settings.SmartFolderPeopleConditionPage
import dev.ipf.whitenoise.android.ui.settings.TrustedPeopleDialogs
import dev.ipf.whitenoise.android.ui.share.ACCOUNT_REF
import dev.ipf.whitenoise.android.ui.share.emptyAppState
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.atomic.AtomicReference

private const val INPUT_TIMEOUT_MS = 10_000L

/**
 * A keyboard must not correct a key, a link, a relay address or a color code. Each test opens the production field and
 * reads the input type that field gives the keyboard.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS-w360dp-h1600dp-mdpi")
@OptIn(ExperimentalComposeUiApi::class)
class ExactTextKeyboardTest {
    @get:Rule
    val composeRule = createComposeRule()
    private val offered = AtomicReference<EditorInfo?>()

    /** An ordinary field keeps the keyboard's corrections, which also proves that these tests can see them. */
    @Test
    fun anOrdinaryFieldKeepsCorrections() {
        show { WhiteNoiseTextField(state = TextFieldState(), modifier = Modifier.testTag("ordinary")) }

        assertEquals(InputType.TYPE_TEXT_FLAG_AUTO_CORRECT, correctionFlagOf(hasTestTag("ordinary")))
    }

    @Test
    fun aRelayAddressIsNotCorrected() {
        show { AddRelaySheet(emptyList(), busy = false, rejectedUrls = emptyList(), {}, { _, _, _ -> }) }

        assertExact("relay.add.url")
    }

    @Test
    fun theReadRelaysOfAccountSetupAreNotCorrected() = assertSetupRelaysAreExact("setup.editor.reads")

    @Test
    fun theWriteRelaysOfAccountSetupAreNotCorrected() = assertSetupRelaysAreExact("setup.editor.writes")

    @Test
    fun aTrustedPersonsKeyIsNotCorrected() {
        val state = emptyAppState()
        show {
            TrustedPeopleDialogs(
                appState = state,
                accountRef = ACCOUNT_REF,
                accountLabel = "Alice",
                selfHex = null,
                alreadyTrusted = emptySet(),
                showAddKeyDialog = true,
                confirmAddHex = null,
                confirmClearAll = false,
                onDismissAddKey = {},
                onResolvedAddKey = {},
                onDismissConfirmAdd = {},
                onDismissClearAll = {},
            )
        }

        assertExact("trusted_people.add_key_input")
    }

    @Test
    fun aFolderPersonsKeyIsNotCorrected() {
        val state = emptyAppState()
        show {
            SmartFolderPeopleConditionPage(
                initial = SmartFolderFilter.Condition(FolderField.PARTICIPANTS, FolderMode.ANY_OF),
                people = FolderPeople(emptyList(), state) { null },
                onDismiss = {},
                onRemove = null,
                onDone = {},
            )
        }
        composeRule.onNodeWithTag("folder.conditionOptions").performScrollTo().performClick()

        assertExact(hasText(text(R.string.smart_folder_key)) and hasSetTextAction())
    }

    @Test
    fun anAgentsKeyIsNotCorrected() {
        show { AgentKeyReviewScreen("own", normalizeReference = { null }, onBack = {}, onOpenProfile = {}) }

        assertExact("ai_agents.key_input")
    }

    @Test
    fun aFirstContactsKeyIsNotCorrected() {
        show { FirstRunFindPage(resolve = { null }, onBack = {}, onContact = {}, onSearchByName = {}) }

        assertExact("first_run.contact")
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Test
    fun aPictureLinkIsNotCorrected() {
        show {
            ImageSearchSheet(
                initialUrl = "",
                header = "Picture",
                title = "Book group",
                seed = "book-group",
                urlLabel = "Picture link",
                applyInFlight = false,
                onApply = {},
                onDismiss = {},
                searchClient = NoPictures,
            )
        }

        assertExact("image_search.url")
    }

    @Test
    fun aStickerPackLinkIsNotCorrected() {
        val library =
            StickerLibrary(
                packs = { _, _ -> emptyList() },
                syncPacks = {},
                fetchPack = { error("No lookup in this test") },
                installPack = { error("No install in this test") },
                uninstallPack = { error("No uninstall in this test") },
            )
        show { Column { StickerBrowserPage(library, { _, _, _ -> }, onOpen = {}, onBack = {}, onClose = {}) } }
        composeRule.onNodeWithTag("sticker.link.toggle").performClick()

        assertExact("sticker.link")
    }

    @Test
    fun aColorCodeIsNotCorrected() {
        show { FullSpectrumColorPicker(0xFF336699, 0xFF336699, onColorSelected = {}, onValidityChanged = {}) }

        assertExact("color.hex")
    }

    /** `KeyboardType.Uri` alone leaves corrections on, so a new link or key field has to turn them off itself. */
    @Test
    fun everyLinkKeyboardTurnsCorrectionsOff() {
        val linkOptions = Regex("""KeyboardOptions\((?:[^()]|\([^()]*\))*KeyboardType\.Uri(?:[^()]|\([^()]*\))*\)""")
        val correcting =
            appMainKotlinFiles().flatMap { file ->
                linkOptions
                    .findAll(file.readText())
                    .filterNot { "autoCorrectEnabled = false" in it.value }
                    .map { file.name }
            }

        assertEquals(
            "Start from ExactTextKeyboard in ui/common for links, keys and codes",
            emptyList<String>(),
            correcting,
        )
    }

    /** Hosts [content] and keeps what the focused field offers the keyboard, without starting a real keyboard. */
    private fun show(content: @Composable () -> Unit) {
        composeRule.setUiOtherContent {
            InterceptPlatformTextInput(
                interceptor = { request, _ ->
                    offered.set(EditorInfo().also(request::createInputConnection))
                    awaitCancellation()
                },
            ) { Surface { content() } }
        }
    }

    private fun assertSetupRelaysAreExact(tag: String) {
        val editor =
            SetupEditor(3uL, OnboardingStepFfi.RELAYS, OnboardingActionFfi.EDIT_RELAYS)
                .withRelayDeclaration(relayRepairFixture())
        val fields = SetupEditorFields(editor)
        show { Column { SetupEditorContent(editor, fields, false, { "Quiet Otter" }) } }
        composeRule.onNodeWithTag("setup.relay.edit_addresses").performClick()

        assertExact(tag)
    }

    private fun assertExact(tag: String) = assertExact(hasTestTag(tag))

    /** Without a class of its own, a field could pass by offering the keyboard nothing. */
    private fun assertExact(field: SemanticsMatcher) {
        assertEquals("autocorrect for ${field.description}", 0, correctionFlagOf(field))
        assertTrue(requireNotNull(offered.get()).inputType and InputType.TYPE_CLASS_TEXT != 0)
    }

    /** Focuses [field] and returns the autocorrect flag of the input type it offers. */
    private fun correctionFlagOf(field: SemanticsMatcher): Int {
        // Robolectric leaves a dialog's window without focus, and a field without window focus asks for no keyboard.
        val view = (composeRule.onNode(field).fetchSemanticsNode().root as ViewRootForTest).view
        composeRule.runOnIdle {
            val focus = ReflectionHelpers.ClassParameter.from(Boolean::class.javaPrimitiveType, true)
            ReflectionHelpers.callInstanceMethod<Unit>(view.viewTreeObserver, "dispatchOnWindowFocusChange", focus)
        }
        composeRule.waitForIdle()
        val config = composeRule.onNode(field).fetchSemanticsNode().config
        if (config.getOrNull(SemanticsProperties.Focused) != true) {
            offered.set(null)
            composeRule.onNode(field).requestFocus()
        }
        composeRule.waitUntil(INPUT_TIMEOUT_MS) { offered.get() != null }
        return requireNotNull(offered.get()).inputType and InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
    }

    private object NoPictures : ImageSearchClient {
        override suspend fun search(query: String): List<ImageSearchResult> = emptyList()
    }

    private fun text(id: Int): String = RuntimeEnvironment.getApplication().getString(id)
}

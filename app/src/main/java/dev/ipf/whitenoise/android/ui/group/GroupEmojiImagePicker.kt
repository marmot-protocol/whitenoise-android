package dev.ipf.whitenoise.android.ui.group

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SheetState
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.media.GroupEmojiImageException
import dev.ipf.whitenoise.android.media.GroupEmojiImageRenderer
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.media.addGroupEmojiSelection
import dev.ipf.whitenoise.android.ui.common.SheetTerminalMotion
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseCompactButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseModalBottomSheet
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetHeader
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseSheetInset
import dev.ipf.whitenoise.android.ui.common.rememberImageUploadPreview
import dev.ipf.whitenoise.android.ui.common.rememberSheetTerminalMotion
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerContent
import dev.ipf.whitenoise.android.ui.conversation.composer.EmojiPickerPurpose
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface GroupEmojiImageRenderState {
    data object Empty : GroupEmojiImageRenderState

    data class Loading(
        val emojis: List<String>,
    ) : GroupEmojiImageRenderState

    data class Ready(
        val emojis: List<String>,
        val draft: ImageUploadDraft,
    ) : GroupEmojiImageRenderState

    data class Unsupported(
        val emojis: List<String>,
    ) : GroupEmojiImageRenderState

    data class Failed(
        val emojis: List<String>,
    ) : GroupEmojiImageRenderState
}

internal const val GROUP_EMOJI_IMAGE_PICKER_TAG = "group_emoji_image_picker"
internal const val GROUP_EMOJI_IMAGE_ERROR_TAG = "group_emoji_image_picker.error"

// Fraction of the screen the sheet claims, tall enough for the emoji grid
// while leaving the underlying screen context visible at the top.
private const val PICKER_SHEET_HEIGHT_FRACTION = 0.92f

/** The gap between the picker's rows. */
private val PickerRowGap = 10.dp

/** Sheet that builds a group image from an emoji. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun GroupEmojiImagePickerSheet(
    applyInFlight: Boolean,
    recentEmojis: List<String>,
    onEmojiUsed: (String) -> Unit,
    onApply: (ImageUploadDraft) -> Unit,
    onDismiss: () -> Unit,
    suppliedSheetState: SheetState? = null,
    suppliedTerminal: SheetTerminalMotion? = null,
    renderer: (List<String>) -> ImageUploadDraft = { GroupEmojiImageRenderer.render(it) },
) {
    var selectedEmojis by remember { mutableStateOf(emptyList<String>()) }
    var limitReached by remember { mutableStateOf(false) }
    val renderState by
        produceState<GroupEmojiImageRenderState>(
            initialValue = GroupEmojiImageRenderState.Empty,
            key1 = selectedEmojis,
        ) {
            if (selectedEmojis.isEmpty()) {
                value = GroupEmojiImageRenderState.Empty
                return@produceState
            }
            val renderEmojis = selectedEmojis
            value = GroupEmojiImageRenderState.Loading(renderEmojis)
            value =
                withContext(Dispatchers.Default) {
                    try {
                        GroupEmojiImageRenderState.Ready(
                            emojis = renderEmojis,
                            draft = renderer(renderEmojis),
                        )
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: GroupEmojiImageException.UnsupportedGlyph) {
                        GroupEmojiImageRenderState.Unsupported(renderEmojis)
                    } catch (_: Exception) {
                        GroupEmojiImageRenderState.Failed(renderEmojis)
                    }
                }
        }
    val currentRenderState = renderState
    val readyState =
        (currentRenderState as? GroupEmojiImageRenderState.Ready)
            ?.takeIf { it.emojis == selectedEmojis }
    val readyDraft = readyState?.draft
    val preview = rememberImageUploadPreview(readyDraft)
    val previewEmojiLabel = readyState?.emojis.orEmpty().joinToString(separator = " ")
    val currentApplyInFlight by rememberUpdatedState(applyInFlight)

    val sheetState =
        suppliedSheetState ?: rememberModalBottomSheetState(
            skipPartiallyExpanded = true,
            confirmValueChange = { value -> value != SheetValue.Hidden || !currentApplyInFlight },
        )
    val terminal = suppliedTerminal ?: rememberSheetTerminalMotion(sheetState)
    val inputBlocked = applyInFlight || !terminal.acceptsInput
    WhiteNoiseModalBottomSheet(
        onDismissRequest = { if (!inputBlocked) terminal.close(onDismiss) },
        sheetState = sheetState,
        interactionEnabled = !inputBlocked,
    ) {
        // Non-grid rows take the sheet inset; the emoji grid is wider so 360 dp keeps six columns.
        val insetModifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSheetInset)
        Column(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(PICKER_SHEET_HEIGHT_FRACTION)
                    .testTag(GROUP_EMOJI_IMAGE_PICKER_TAG),
        ) {
            WhiteNoiseSheetHeader(stringResource(R.string.group_image_emoji_title))
            Column(
                modifier =
                    Modifier
                        .weight(1f)
                        .padding(vertical = WhiteNoiseSpacing.Related),
                verticalArrangement = Arrangement.spacedBy(PickerRowGap),
            ) {
                Text(
                    modifier = insetModifier,
                    text = stringResource(R.string.group_image_emoji_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                val errorText =
                    when {
                        limitReached -> stringResource(R.string.group_image_emoji_limit)
                        currentRenderState is GroupEmojiImageRenderState.Unsupported &&
                            currentRenderState.emojis == selectedEmojis ->
                            stringResource(R.string.group_image_emoji_unsupported)
                        currentRenderState is GroupEmojiImageRenderState.Failed &&
                            currentRenderState.emojis == selectedEmojis ->
                            stringResource(R.string.toast_couldnt_prepare_image)
                        else -> null
                    }
                // No gap inside: the error slot below the selection is the gap, so it is always on screen.
                Column(Modifier.weight(1f)) {
                    Row(
                        modifier = insetModifier,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size(88.dp)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                preview != null ->
                                    Image(
                                        bitmap = preview,
                                        contentDescription =
                                            stringResource(
                                                R.string.group_image_emoji_preview_description,
                                                previewEmojiLabel,
                                            ),
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.matchParentSize(),
                                    )
                                currentRenderState is GroupEmojiImageRenderState.Loading &&
                                    currentRenderState.emojis == selectedEmojis ->
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(WhiteNoiseSizes.ProgressRowLeading),
                                        strokeWidth = WhiteNoiseSizes.ProgressRowLeadingStroke,
                                    )
                                else ->
                                    Icon(
                                        painterResource(R.drawable.ic_emoji_smileys),
                                        contentDescription = null,
                                        modifier = Modifier.size(36.dp),
                                    )
                            }
                        }
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            if (selectedEmojis.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.group_image_emoji_none_selected),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            } else {
                                SelectedEmojiRemoveChips(selectedEmojis, enabled = !inputBlocked) { index ->
                                    selectedEmojis = selectedEmojis.toMutableList().also { it.removeAt(index) }
                                    limitReached = false
                                }
                            }
                            Text(
                                text = stringResource(R.string.group_image_emoji_private),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    GroupEmojiPickerErrorSlot(errorText, insetModifier)
                    EmojiPickerContent(
                        onEmojiPicked = { emoji ->
                            val update = addGroupEmojiSelection(selectedEmojis, emoji)
                            // Record recent-emoji usage only for accepted picks — a
                            // rejected third tap or a blank emoji must not pollute the
                            // shared recents list with something the user never applied.
                            if (update.emojis.size > selectedEmojis.size) onEmojiUsed(emoji)
                            selectedEmojis = update.emojis
                            limitReached = update.limitReached
                        },
                        purpose = EmojiPickerPurpose.GROUP_IMAGE,
                        recentEmojis = recentEmojis,
                        selectionEnabled = !inputBlocked,
                        // 8 dp on top of the grid's own margin matches the 24 dp edge and keeps six columns.
                        modifier = Modifier.fillMaxWidth().weight(1f).padding(horizontal = 8.dp),
                    )
                }
                Row(
                    modifier = insetModifier,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TextButton(
                        onClick = { terminal.close(onDismiss) },
                        enabled = !inputBlocked,
                    ) {
                        Text(stringResource(R.string.cancel))
                    }
                    WhiteNoiseCompactButton(
                        onClick = { readyDraft?.let(onApply) },
                        enabled = readyDraft != null && !inputBlocked,
                        modifier = Modifier.weight(1f),
                    ) {
                        // Keep the label's footprint while applying; closing alone is not work.
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(R.string.group_image_emoji_use),
                                modifier = Modifier.alpha(if (applyInFlight) 0f else 1f),
                            )
                            if (applyInFlight) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(WhiteNoiseSizes.ProgressInline),
                                    strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** One outlined chip per picked emoji. A screen reader hears "Remove <emoji>", and a tap removes that emoji. */
@Composable
private fun SelectedEmojiRemoveChips(
    emojis: List<String>,
    enabled: Boolean,
    onRemove: (index: Int) -> Unit,
) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        emojis.forEachIndexed { index, emoji ->
            val removeLabel = stringResource(R.string.group_image_emoji_remove, emoji)
            OutlinedButton(
                onClick = { onRemove(index) },
                enabled = enabled,
                modifier = Modifier.semantics { contentDescription = removeLabel },
            ) {
                // The visible "×" is decoration, the button's description names the action instead.
                Text(text = "$emoji ×", textAlign = TextAlign.Center, modifier = Modifier.clearAndSetSemantics {})
            }
        }
    }
}

/**
 * The picker's one error line, shared by the limit, unsupported and failed-render errors. It is a polite live region
 * that stays on screen as the gap above the emoji grid, so a screen reader announces an error as it appears: a node
 * that only just appeared would announce nothing.
 */
@Composable
private fun GroupEmojiPickerErrorSlot(
    text: String?,
    insetModifier: Modifier,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .testTag(GROUP_EMOJI_IMAGE_ERROR_TAG)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .padding(top = PickerRowGap),
    ) {
        // A new node per message, so moving from one error to another is reported from this region too.
        text?.let { message ->
            key(message) {
                Text(
                    modifier = insetModifier.padding(bottom = PickerRowGap),
                    text = message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

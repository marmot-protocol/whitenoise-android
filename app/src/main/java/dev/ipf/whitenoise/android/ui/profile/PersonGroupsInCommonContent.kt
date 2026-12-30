// The file names its primary composable; its row/action model stays colocated.
@file:Suppress("MatchingDeclarationName")

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.GroupTitleCopy
import dev.ipf.whitenoise.android.core.chatListItemDisplayTitle
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.chats.ChatRow
import dev.ipf.whitenoise.android.ui.common.Avatar
import dev.ipf.whitenoise.android.ui.common.GroupAvatarAnimation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseDropdownMenu
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseLazyColumn
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseListItemDefaults
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseMenuItem
import dev.ipf.whitenoise.android.ui.emojiPlainText
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupPanel
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSizes
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * Native shared-group projection; no count or avatar is inferred from a prototype fixture. [chat] is the group's chat
 * list row, which Groups in common draws exactly as Home does when it is known.
 */
internal data class PersonSharedGroupRow(
    val id: String,
    val title: String,
    val chat: ChatListItem? = null,
)

/** [this] shared groups as rows that carry their chat list item, titled the way the chat list titles them. */
internal fun List<ChatListItem>.toSharedGroupRows(
    appState: WhiteNoiseAppState,
    copy: GroupTitleCopy,
): List<PersonSharedGroupRow> =
    map {
        PersonSharedGroupRow(it.group.groupIdHex, chatListItemDisplayTitle(it, appState, copy), it)
    }

/** Existing Groups in Common destination, preserving unresolved roster evidence and the existing add-group callback. */
@Suppress("FunctionNaming", "LongMethod", "LongParameterList")
@Composable
internal fun PersonGroupsInCommonContent(
    rows: List<PersonSharedGroupRow>,
    unresolved: Boolean,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
    onAdd: () -> Unit,
    onRetry: () -> Unit,
    avatar: @Composable (String) -> ImageBitmap? = { null },
    removeLabel: ((PersonSharedGroupRow) -> String)? = null,
    onRemove: ((String) -> Unit)? = null,
    canRemove: (String) -> Boolean = { false },
    removingGroupId: String? = null,
    groupAnimation: @Composable (String) -> GroupAvatarAnimation? = { null },
    appState: WhiteNoiseAppState? = null,
) {
    val rowAction: (@Composable (PersonSharedGroupRow) -> Unit)? =
        if (onRemove != null && removeLabel != null) {
            { group ->
                val label = removeLabel(group)
                if (removingGroupId == group.id) {
                    SharedGroupRemovalProgress(group.id, label)
                } else if (canRemove(group.id)) {
                    var expanded by remember(group.id) { mutableStateOf(false) }
                    Box {
                        IconButton(
                            onClick = { expanded = true },
                            enabled = removingGroupId == null,
                            modifier = Modifier.testTag("groups_in_common.menu.${group.id}"),
                        ) {
                            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = emojiPlainText(label))
                        }
                        WhiteNoiseDropdownMenu(
                            expanded = expanded,
                            onDismissRequest = { expanded = false },
                            items =
                                listOf(
                                    WhiteNoiseMenuItem(
                                        label = label,
                                        onClick = { onRemove(group.id) },
                                        destructive = true,
                                        emojiLabel = true,
                                    ),
                                ),
                        )
                    }
                }
            }
        } else {
            null
        }
    // Shared groups read like the chat list (picture, title, last message, timestamp, unread) so similar
    // groups stay distinguishable; a row without its chat keeps the settings link.
    val chatRows = if (appState == null) emptyList() else rows.filter { it.chat != null }
    val linkRows = rows - chatRows.toSet()
    SettingsScaffold(
        title = stringResource(R.string.person_groups_in_common),
        onBack = onBack,
        bottomBar = {
            PersonProfileBottomAction(
                stringResource(
                    if (rows.isEmpty()) R.string.person_add_to_group else R.string.profile_add_to_another_group,
                ),
                onAdd,
                enabled = true,
                groupAction = true,
                modifier = Modifier.testTag("groups_in_common.add"),
            )
        },
    ) {
        WhiteNoiseLazyColumn(
            Modifier.fillMaxSize().testTag("groups_in_common.list"),
            contentPadding = PaddingValues(vertical = WhiteNoiseSpacing.Section),
        ) {
            sharedGroupLinks(
                rows.isEmpty() && !unresolved,
                linkRows,
                onOpen,
                avatar,
                groupAnimation,
                { id -> id == removingGroupId || canRemove(id) },
                rowAction,
            )
            if (appState != null) {
                items(chatRows, key = { "chat:${it.id}" }) { group ->
                    SharedGroupChatRow(appState, group, checkNotNull(group.chat), onOpen, rowAction)
                }
            }
            if (unresolved) {
                item("unresolved") { SharedGroupsRetryNotice(onRetry) }
            }
        }
    }
}

/** Shows the selected group's progress in its usual action slot. */
@Composable
@Suppress("FunctionNaming")
private fun SharedGroupRemovalProgress(
    groupId: String,
    label: String,
) {
    val inProgress = stringResource(R.string.button_in_progress)
    val actionDescription = emojiPlainText(label)
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(
            modifier =
                Modifier
                    .size(WhiteNoiseSizes.ProgressInline)
                    .testTag("groups_in_common.removing.$groupId")
                    .semantics {
                        contentDescription = actionDescription
                        stateDescription = inProgress
                        liveRegion = LiveRegionMode.Polite
                    },
            strokeWidth = WhiteNoiseSizes.ProgressInlineStroke,
        )
    }
}

/** Offers a retry below the confirmed groups when some membership reads did not finish. */
@Composable
@Suppress("FunctionNaming")
private fun SharedGroupsRetryNotice(onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.person_group_memberships_unavailable),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(onRetry, Modifier.testTag("groups_in_common.retry")) {
            Text(stringResource(R.string.retry))
        }
    }
}

/** Prototype's compact three-avatar preview plus truthful overflow count; no unknown roster counts are guessed. */
@Suppress("FunctionNaming")
@Composable
internal fun PersonSharedGroupAvatars(
    rows: List<PersonSharedGroupRow>,
    groupAnimation: @Composable (String) -> GroupAvatarAnimation? = { null },
    avatar: @Composable (String) -> ImageBitmap? = { null },
) {
    if (rows.isEmpty()) {
        Icon(painterResource(R.drawable.ic_group), null, Modifier.size(24.dp))
        return
    }
    val shown = rows.take(3)
    val remaining = (rows.size - shown.size).coerceAtLeast(0)
    val count = shown.size + if (remaining > 0) 1 else 0
    Box(Modifier.width(WhiteNoiseSizes.AvatarSmall + 22.dp * (count - 1)).height(WhiteNoiseSizes.AvatarSmall)) {
        shown.forEachIndexed { index, row ->
            Surface(
                Modifier.offset(x = 22.dp * index),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
            ) {
                Avatar(
                    row.title,
                    row.chat?.avatarColorSeed ?: row.id,
                    WhiteNoiseSizes.AvatarSmall,
                    picture = avatar(row.id),
                    groupAnimation = groupAnimation(row.id),
                )
            }
        }
        if (remaining > 0) {
            Surface(
                Modifier.offset(x = 22.dp * shown.size).size(WhiteNoiseSizes.AvatarSmall),
                shape = CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text("+$remaining", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

/** One shared group drawn as the chat list's own row; the remove menu, when allowed, sits at its trailing edge. */
@Suppress("FunctionNaming")
@Composable
private fun SharedGroupChatRow(
    appState: WhiteNoiseAppState,
    group: PersonSharedGroupRow,
    chat: ChatListItem,
    onOpen: (String) -> Unit,
    rowAction: (@Composable (PersonSharedGroupRow) -> Unit)?,
) {
    // The row and its overflow share one surface, so the menu sits inside the row instead of beside it.
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .clip(WhiteNoiseListItemDefaults.shapes().shape)
            .background(MaterialTheme.colorScheme.surface),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ChatRow(
            item = chat,
            appState = appState,
            titleOverride = group.title,
            isMuted = chat.engineMuted(),
            onClick = { onOpen(group.id) },
            onOpenProfile = { onOpen(group.id) },
            modifier = Modifier.weight(1f).withoutChatRowInset(),
            rowTestTag = "groups_in_common.group.${group.id}",
        )
        rowAction?.invoke(group)
    }
}

/** Settings-link rows for shared groups whose chat row is not known, with the empty state when there are none. */
@Suppress("LongParameterList")
private fun LazyListScope.sharedGroupLinks(
    empty: Boolean,
    linkRows: List<PersonSharedGroupRow>,
    onOpen: (String) -> Unit,
    avatar: @Composable (String) -> ImageBitmap?,
    groupAnimation: @Composable (String) -> GroupAvatarAnimation?,
    hasRowAction: (String) -> Boolean,
    rowAction: (@Composable (PersonSharedGroupRow) -> Unit)?,
) {
    if (linkRows.isEmpty() && !empty) return
    item("groups") {
        SettingsGroup {
            if (empty) {
                row("empty") { context ->
                    SettingsGroupPanel(context) {
                        Text(
                            stringResource(R.string.person_no_groups_in_common),
                            Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            linkRows.forEach { group ->
                row(group.id) { context ->
                    SettingsLink(
                        context,
                        group.title,
                        onClick = { onOpen(group.id) },
                        modifier = Modifier.testTag("groups_in_common.group.${group.id}"),
                        leading = {
                            Avatar(
                                group.title,
                                group.id,
                                48.dp,
                                picture = avatar(group.id),
                                groupAnimation = groupAnimation(group.id),
                            )
                        },
                        trailing =
                            rowAction?.takeIf { hasRowAction(group.id) }?.let { { it(group) } },
                    )
                }
            }
        }
    }
}

/** Cancels [ChatRow]'s own 8 dp side inset, which the enclosing shared surface already provides. */
private fun Modifier.withoutChatRowInset(): Modifier =
    layout { measurable, constraints ->
        val inset = 8.dp.roundToPx()
        val sides = 2 * inset
        val placeable = measurable.measure(constraints.copy(constraints.minWidth + sides, constraints.maxWidth + sides))
        layout(placeable.width - sides, placeable.height) { placeable.place(-inset, 0) }
    }

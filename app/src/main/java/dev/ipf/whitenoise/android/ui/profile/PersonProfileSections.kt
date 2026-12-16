@file:Suppress("FunctionNaming", "MatchingDeclarationName")
@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.ipf.whitenoise.android.ui.profile

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.settings.SettingsAction
import dev.ipf.whitenoise.android.ui.settings.SettingsContour
import dev.ipf.whitenoise.android.ui.settings.SettingsGroup
import dev.ipf.whitenoise.android.ui.settings.SettingsGroupScope
import dev.ipf.whitenoise.android.ui.settings.SettingsLeadingIcon
import dev.ipf.whitenoise.android.ui.settings.SettingsLink
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsRowDefaults
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.rememberMeasuredContourClick
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import java.text.NumberFormat

internal enum class ProfileSheetPage {
    PROFILE,
    CONTACT_SETTINGS,
    GROUPS_HUB,
    GROUPS_IN_COMMON,
    NOTIFICATIONS,
    ADD_TO_GROUPS,
    MAKE_ADMIN,
}

private const val DEPTH_ROOT = 0
private const val DEPTH_LAYER_TWO = 1
private const val DEPTH_LAYER_THREE = 2
private const val DEPTH_DEEP = 3

/** Layer 1 hubs sit at depth 1; their child routes sit at depth 2 (or 3 for Add-to-groups from Groups in common). */
internal fun profileSheetPageDepth(
    page: ProfileSheetPage,
    pickerParent: ProfileSheetPage,
): Int =
    when (page) {
        ProfileSheetPage.PROFILE -> DEPTH_ROOT
        ProfileSheetPage.CONTACT_SETTINGS,
        ProfileSheetPage.GROUPS_HUB,
        -> DEPTH_LAYER_TWO
        ProfileSheetPage.ADD_TO_GROUPS ->
            if (pickerParent == ProfileSheetPage.GROUPS_IN_COMMON) DEPTH_DEEP else DEPTH_LAYER_THREE
        else -> DEPTH_LAYER_THREE
    }

/** Returns the parent page for Back from [page], or null when Back should dismiss the profile sheet. */
internal fun profileSheetBackPage(
    page: ProfileSheetPage,
    pickerParent: ProfileSheetPage,
    openGroupsInCommon: Boolean,
): ProfileSheetPage? =
    when (page) {
        ProfileSheetPage.GROUPS_IN_COMMON -> if (openGroupsInCommon) null else ProfileSheetPage.GROUPS_HUB
        ProfileSheetPage.PROFILE -> null
        ProfileSheetPage.ADD_TO_GROUPS -> pickerParent
        ProfileSheetPage.MAKE_ADMIN -> ProfileSheetPage.GROUPS_HUB
        ProfileSheetPage.NOTIFICATIONS -> ProfileSheetPage.CONTACT_SETTINGS
        ProfileSheetPage.CONTACT_SETTINGS,
        ProfileSheetPage.GROUPS_HUB,
        -> ProfileSheetPage.PROFILE
    }

/**
 * Layer 1 primary profile card (unheaded 1-line rows aligned with Regular Settings):
 * direct Add/Remove contact toggle plus Layer 2 hubs for Contact settings and Groups.
 */
@Suppress("LongParameterList")
@Composable
internal fun PersonProfilePrimaryGroup(
    follow: ProfileFollowRowState,
    sharedGroupCount: Int,
    busy: Boolean,
    hasGroupCardAbove: Boolean,
    onFollow: () -> Unit,
    onOpenContactSettings: () -> Unit,
    onOpenGroupsHub: () -> Unit,
) {
    SettingsGroup(
        modifier =
            Modifier
                .padding(top = if (hasGroupCardAbove) WhiteNoiseSpacing.Section else WhiteNoiseSpacing.FormField)
                .testTag("person_profile.contact"),
    ) {
        row("follow") { row ->
            SettingsAction(
                row,
                stringResource(
                    if (follow.showsUnfollow) R.string.profile_unfollow else R.string.profile_follow,
                ),
                onFollow,
                enabled = follow.enabled,
                leading = {
                    if (follow.inProgress) {
                        LoadingIndicator(Modifier.size(SettingsRowDefaults.BusyIndicatorSize))
                    } else {
                        val icon =
                            if (follow.showsUnfollow) R.drawable.ic_person_remove else R.drawable.ic_settings_person_add
                        SettingsLeadingIcon(icon)
                    }
                },
                modifier = Modifier.testTag(PROFILE_FOLLOW_ACTION_TAG),
            )
        }
        row("contact_settings") { row ->
            SettingsLink(
                row,
                stringResource(R.string.profile_contact_settings_title),
                onOpenContactSettings,
                subtitle = stringResource(R.string.profile_contact_settings_subtitle),
                routeKey = ProfileSheetPage.CONTACT_SETTINGS,
                enabled = !busy,
                leading = { SettingsLeadingIcon(R.drawable.ic_tune) },
                modifier = Modifier.testTag("person_profile.contact_settings"),
            )
        }
        row("groups_hub") { row ->
            SettingsLink(
                row,
                stringResource(R.string.profile_groups_section),
                onOpenGroupsHub,
                routeKey = ProfileSheetPage.GROUPS_HUB,
                enabled = !busy,
                leading = { SettingsLeadingIcon(R.drawable.ic_group) },
                trailing =
                    if (sharedGroupCount > 0) {
                        { ProfileGroupsCountTrailing(sharedGroupCount) }
                    } else {
                        null
                    },
                modifier = Modifier.testTag("person_profile.groups_hub"),
            )
        }
    }
}

@Composable
private fun ProfileGroupsCountTrailing(sharedGroupCount: Int) {
    val locale = LocalConfiguration.current.locales[0]
    val localizedCount = NumberFormat.getIntegerInstance(locale).format(sharedGroupCount)
    val countDescription =
        pluralStringResource(R.plurals.profile_shared_group_count, sharedGroupCount, sharedGroupCount)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = localizedCount,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.semantics { contentDescription = countDescription },
        )
        Icon(painter = painterResource(R.drawable.ic_chevron_right), contentDescription = null)
    }
}

/** Rendered title and optional value for the Contact settings private-details row (#5352). */
internal data class ContactPrivateDetailsRowLabels(
    val title: String,
    val value: String?,
)

/**
 * Chooses the rendered title and supporting value for the private-details row inside Contact settings:
 * empty contacts use [addNicknameAndNotesLabel]; a saved nickname shows under [nicknameAndNotesLabel];
 * notes without a nickname keep [notesSavedLabel].
 */
internal fun personProfilePrivateDetailsRowLabels(
    contactNickname: String?,
    hasPrivateNotes: Boolean,
    nicknameAndNotesLabel: String,
    addNicknameAndNotesLabel: String,
    notesSavedLabel: String,
): ContactPrivateDetailsRowLabels {
    val nickname = contactNickname?.trim()?.takeIf { it.isNotEmpty() }
    return when {
        nickname != null -> ContactPrivateDetailsRowLabels(nicknameAndNotesLabel, nickname)
        hasPrivateNotes -> ContactPrivateDetailsRowLabels(nicknameAndNotesLabel, notesSavedLabel)
        else -> ContactPrivateDetailsRowLabels(addNicknameAndNotesLabel, null)
    }
}

/** Layer 2 Contact settings screen: Notifications and Nickname & notes in one clean unheaded card. */
@Composable
internal fun PersonProfileContactSettingsScreen(
    notificationSummary: String?,
    contactNickname: String? = null,
    hasPrivateNotes: Boolean,
    trustedSender: ProfileTrustedSenderRowState? = null,
    busy: Boolean,
    onNotifications: () -> Unit,
    onPrivateDetails: () -> Unit,
    onBack: () -> Unit,
) {
    SettingsScaffold(
        title = stringResource(R.string.profile_contact_settings_title),
        onBack = onBack,
        modifier = Modifier.testTag("person_profile.contact_settings_screen"),
    ) {
        SettingsList {
            item(key = "contact_settings") {
                SettingsGroup(
                    destination = ProfileSheetPage.CONTACT_SETTINGS,
                    surface = "profile-contact-settings",
                ) {
                    if (notificationSummary != null) {
                        row("notifications") { row ->
                            SettingsLink(
                                row,
                                stringResource(R.string.notifications),
                                onNotifications,
                                routeKey = ProfileSheetPage.NOTIFICATIONS,
                                value = notificationSummary,
                                enabled = !busy,
                                leading = { SettingsLeadingIcon(R.drawable.ic_settings_notifications) },
                                modifier = Modifier.testTag("person_profile.notifications"),
                            )
                        }
                    }
                    row("private") { row ->
                        val privateDetails =
                            personProfilePrivateDetailsRowLabels(
                                contactNickname = contactNickname,
                                hasPrivateNotes = hasPrivateNotes,
                                nicknameAndNotesLabel = stringResource(R.string.profile_nickname_and_notes),
                                addNicknameAndNotesLabel = stringResource(R.string.profile_add_nickname_and_notes),
                                notesSavedLabel = stringResource(R.string.profile_notes_saved),
                            )
                        SettingsLink(
                            row,
                            privateDetails.title,
                            onPrivateDetails,
                            value = privateDetails.value,
                            enabled = !busy,
                            leading = { SettingsLeadingIcon(R.drawable.ic_edit) },
                            modifier = Modifier.testTag("person_profile.private_details"),
                        )
                    }
                    trustedSender?.let { profileTrustedSenderRow(it) }
                }
            }
        }
    }
}

/** Layer 2 Groups screen: Groups in common, Add to a group, Start group, and Make admin in groups. */
@Suppress("LongParameterList")
@Composable
internal fun PersonProfileGroupsHubScreen(
    showSharedGroups: Boolean,
    sharedGroupCount: Int,
    canPromote: Boolean,
    busy: Boolean,
    sharedAvatars: @Composable () -> Unit,
    onGroupEntry: () -> Unit,
    onAddToGroup: () -> Unit,
    onStartGroup: () -> Unit,
    onStartGroupMeasured: ((Rect?, SettingsContour?) -> Unit)?,
    onPromote: () -> Unit,
    onBack: () -> Unit,
) {
    SettingsScaffold(
        title = stringResource(R.string.profile_groups_section),
        onBack = onBack,
        modifier = Modifier.testTag("person_profile.groups_hub_screen"),
    ) {
        SettingsList {
            item(key = "groups") {
                SettingsGroup(
                    modifier = Modifier.testTag("person_profile.groups_section"),
                    destination = ProfileSheetPage.GROUPS_HUB,
                    surface = "profile-groups-hub",
                ) {
                    if (showSharedGroups) {
                        profileSharedGroupsRow(sharedGroupCount, busy, sharedAvatars, onGroupEntry)
                    }
                    row("add_to_group") { row ->
                        SettingsLink(
                            row,
                            stringResource(R.string.person_add_to_group),
                            onAddToGroup,
                            routeKey = ProfileSheetPage.ADD_TO_GROUPS,
                            enabled = !busy,
                            leading = { SettingsLeadingIcon(R.drawable.ic_playlist_add) },
                            modifier = Modifier.testTag("person_profile.add_to_group"),
                        )
                    }
                    row("start_group") { row ->
                        val launch =
                            rememberMeasuredContourClick { origin, contour ->
                                onStartGroupMeasured?.invoke(origin, contour) ?: onStartGroup()
                            }
                        SettingsAction(
                            row,
                            stringResource(R.string.person_start_group),
                            launch.second,
                            opensRoute = true,
                            enabled = !busy,
                            leading = { SettingsLeadingIcon(R.drawable.ic_group_add) },
                            modifier = launch.first.testTag("person_profile.start_group"),
                        )
                    }
                    if (canPromote) {
                        row("promote") { row ->
                            SettingsLink(
                                row,
                                stringResource(R.string.person_promote_groups),
                                onPromote,
                                routeKey = ProfileSheetPage.MAKE_ADMIN,
                                enabled = !busy,
                                leading = { SettingsLeadingIcon(R.drawable.ic_admin_panel_settings) },
                                modifier = Modifier.testTag("person_profile.promote_groups"),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun SettingsGroupScope.profileSharedGroupsRow(
    sharedGroupCount: Int,
    busy: Boolean,
    sharedAvatars: @Composable () -> Unit,
    onGroupEntry: () -> Unit,
) {
    row("groups") { row ->
        SettingsLink(
            row,
            stringResource(R.string.person_groups_in_common),
            onGroupEntry,
            routeKey = ProfileSheetPage.GROUPS_IN_COMMON,
            value =
                if (sharedGroupCount > 0) {
                    pluralStringResource(R.plurals.profile_shared_group_count, sharedGroupCount, sharedGroupCount)
                } else {
                    null
                },
            enabled = !busy,
            trailing = {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
                ) {
                    sharedAvatars()
                    Icon(
                        painterResource(R.drawable.ic_chevron_right),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            leading = { SettingsLeadingIcon(R.drawable.ic_group) },
            modifier = Modifier.testTag("person_profile.groups"),
        )
    }
}

@Composable
internal fun PersonProfileSafetySection(
    block: ProfileBlockRowState?,
    onBlock: () -> Unit,
    onTeamReport: (() -> Unit)?,
) {
    if (block == null && onTeamReport == null) return
    SettingsGroup(
        modifier = Modifier.padding(top = WhiteNoiseSpacing.FormField).testTag("person_profile.safety"),
    ) {
        if (block != null) {
            row("block") { row ->
                SettingsAction(
                    row,
                    stringResource(if (block.blocked) R.string.profile_unblock else R.string.profile_block),
                    onBlock,
                    enabled = block.enabled,
                    destructive = !block.blocked,
                    leading = {
                        if (block.inProgress) {
                            LoadingIndicator(Modifier.size(SettingsRowDefaults.BusyIndicatorSize))
                        } else {
                            SettingsLeadingIcon(R.drawable.ic_block)
                        }
                    },
                    modifier = Modifier.testTag(PROFILE_BLOCK_ACTION_TAG),
                )
            }
        }
        if (onTeamReport != null) {
            row("team_report") { row ->
                SettingsAction(
                    row,
                    stringResource(R.string.report_team_action),
                    onTeamReport,
                    leading = { SettingsLeadingIcon(R.drawable.ic_emoji_flags) },
                    modifier = Modifier.testTag(PROFILE_TEAM_REPORT_ACTION_TAG),
                )
            }
        }
    }
}

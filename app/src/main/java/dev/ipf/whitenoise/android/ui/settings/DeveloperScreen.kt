@file:Suppress("MatchingDeclarationName") // The screen owns its small presentation state declaration.

package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.booleanResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.BuildConfig
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.ChatListItem
import dev.ipf.whitenoise.android.state.ReviewDemoProblem
import dev.ipf.whitenoise.android.state.ReviewDemoStage
import dev.ipf.whitenoise.android.state.ReviewDemoStatus
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.state.runCatchingCancellable
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail
import dev.ipf.whitenoise.android.ui.theme.PillShape
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing
import kotlinx.coroutines.launch

/** The build this copy of White Noise was made from, as the Developer and About surfaces report it. */
internal data class DeveloperBuildFacts(
    val versionName: String,
    val buildNumber: String,
    val mdkShortSha: String,
    val staging: Boolean = false,
)

/** The installed variant's facts; the staging resource overlay remains authoritative for its badge. */
internal fun developerBuildFacts(staging: Boolean): DeveloperBuildFacts {
    val buildNumber = BuildConfig.VERSION_CODE.toString()
    return DeveloperBuildFacts(BuildConfig.VERSION_NAME, buildNumber, BuildConfig.MDK_SHORT_SHA, staging)
}

/**
 * Developer tools: Key packages for checking this device, the debugging surfaces with their warning and switch,
 * the demo setup with its own warning, and the build this app was made from. Telemetry and audit logs
 * stay in Privacy & security — they are privacy controls, not developer tools.
 */
@Composable
internal fun DeveloperScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenKeyPackages: () -> Unit,
    onOpenQuarantinedGroups: () -> Unit,
    onOpenDemoChat: (ChatListItem) -> Unit = {},
) {
    val demo = if (LocalFirstRunSettings.current == null) appState.appReviewDemo else null
    val scope = rememberCoroutineScope()
    val openDemo: (String, String) -> Unit = { account, group ->
        scope.launch {
            if (demo == null) return@launch
            val previous = appState.activeAccountRef
            val generation = appState.runtimeGeneration
            val activated =
                previous == account ||
                    appState.setActiveAccount(account, shouldActivate = {
                        appState.runtimeGeneration == generation && appState.activeAccountRef == previous
                    })
            if (activated && appState.activeAccountRef == account) {
                runCatchingCancellable { appState.preloadNotificationChatListItem(account, group) }
                    .onSuccess(onOpenDemoChat)
                    .onFailure { demo.reportOpenFailure() }
            } else {
                demo.reportOpenFailure()
            }
        }
    }
    var seedDialogOpen by remember { mutableStateOf(false) }
    val quarantineSummary =
        if (appState.developerMode && demo != null) {
            rememberQuarantinedGroupsSummary(appState)
        } else {
            null
        }
    DeveloperContent(
        developerMode = appState.developerMode,
        streamingDebug = appState.streamingDebugMode,
        build = developerBuildFacts(booleanResource(R.bool.staging_build)),
        onDeveloperModeChange = { appState.updateDeveloperMode(it) },
        onStreamingDebugChange = { appState.updateStreamingDebugMode(it) },
        onBack = onBack,
        onOpenDiagnostics = onOpenDiagnostics,
        onOpenKeyPackages = onOpenKeyPackages,
        onOpenQuarantinedGroups = onOpenQuarantinedGroups,
        quarantineSummary = quarantineSummary,
        demoStatus = demo?.status ?: ReviewDemoStatus.Idle,
        demoAvailable = demo?.canBegin == true,
        demoHasSavedSetup = demo?.hasSavedSetup == true,
        onStartDemo = { demo?.start(openDemo) },
        onOpenDemo = { ready -> openDemo(ready.accountRef, ready.groupId) },
        onClearDemo = { demo?.clearSavedSetup() },
        // Seeding sends real messages, so only a debuggable build offers it.
        onSeedConversationFixture = if (BuildConfig.DEBUG && demo != null) ({ seedDialogOpen = true }) else null,
    )
    if (seedDialogOpen) {
        ConversationFixtureSeedDialog(appState = appState, onDismiss = { seedDialogOpen = false })
    }
}

/**
 * The list itself. Key packages comes first and never depends on developer mode, which only adds controls under
 * Debugging, below its own warning.
 * [onSeedConversationFixture] is null outside debuggable builds, and its row is then absent.
 */
@Suppress("LongMethod", "CyclomaticComplexMethod")
@Composable
internal fun DeveloperContent(
    developerMode: Boolean,
    streamingDebug: Boolean,
    build: DeveloperBuildFacts,
    onDeveloperModeChange: (Boolean) -> Unit,
    onStreamingDebugChange: (Boolean) -> Unit,
    onBack: () -> Unit,
    onOpenDiagnostics: () -> Unit,
    onOpenKeyPackages: () -> Unit,
    onOpenQuarantinedGroups: () -> Unit = {},
    quarantineSummary: String? = null,
    demoStatus: ReviewDemoStatus = ReviewDemoStatus.Idle,
    demoAvailable: Boolean = false,
    demoHasSavedSetup: Boolean = false,
    onStartDemo: () -> Unit = {},
    onOpenDemo: (ReviewDemoStatus.Ready) -> Unit = {},
    onClearDemo: () -> Unit = {},
    onSeedConversationFixture: (() -> Unit)? = null,
) {
    var confirmStart by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val demoActionText = if (demoHasSavedSetup) R.string.review_demo_resume else R.string.review_demo_create
    val demoConfirmTitle =
        if (demoHasSavedSetup) R.string.review_demo_resume_confirm_title else R.string.review_demo_confirm_title
    val demoConfirmBody =
        if (demoHasSavedSetup) R.string.review_demo_resume_confirm_body else R.string.review_demo_confirm_body
    val demoConfirmAction =
        if (demoHasSavedSetup) R.string.review_demo_resume_confirm_action else R.string.review_demo_confirm_action
    SettingsScaffold(title = stringResource(R.string.developer_tools), onBack = onBack) {
        SettingsList {
            item(key = "search.Developer.7") { DeveloperKeyPackagesEntry(onOpenKeyPackages) }
            item(key = "search.Developer.9") { SettingsSection(stringResource(R.string.developer_debugging)) }
            item(key = "search.Developer.1") {
                SettingsCallout(
                    text = stringResource(R.string.developer_testing_only_detail),
                    modifier = Modifier.testTag("developer.warning"),
                    title = stringResource(R.string.developer_testing_only),
                    icon = R.drawable.ic_warning,
                )
            }
            item(key = "search.Developer.2") {
                SettingsGroup(
                    modifier = Modifier.testTag("developer.mode"),
                    destination = SettingsDetail.Developer,
                    surface = "developer-mode",
                ) {
                    switchRow(
                        "developer_mode",
                        R.string.developer_mode,
                        developerMode,
                        onDeveloperModeChange,
                        iconRes = R.drawable.ic_code,
                        explanationRes = R.string.explanation_organize_dev_mode,
                        modifier = Modifier.testTag("developer.mode.switch"),
                    )
                }
            }
            item(key = "search.Developer.3") { SettingsExplainer(stringResource(R.string.developer_mode_subtitle)) }
            if (developerMode) {
                item(key = "search.Developer.8") {
                    SettingsGroup {
                        row("quarantined_groups") { context ->
                            SettingsLink(
                                context = context,
                                title = stringResource(R.string.quarantined_groups),
                                routeKey = SettingsDetail.QuarantinedGroups,
                                onClick = onOpenQuarantinedGroups,
                                subtitle = quarantineSummary,
                                explanation = stringResource(R.string.explanation_developer_quarantined_groups),
                                modifier = Modifier.testTag("developer.quarantined_groups"),
                                leading = { SettingsLeadingIcon(R.drawable.ic_gpp_maybe) },
                            )
                        }
                    }
                }
                item(key = "search.Developer.10") {
                    SettingsGroup(modifier = Modifier.testTag("developer.debugging")) {
                        switchRow(
                            "streaming_debug",
                            R.string.streaming_debug,
                            streamingDebug,
                            onStreamingDebugChange,
                            iconRes = R.drawable.ic_stream,
                            explanationRes = R.string.explanation_developer_streaming_debug,
                            modifier = Modifier.testTag("developer.streaming_debug"),
                        )
                        linkRow(
                            "diagnostics",
                            R.string.diagnostics,
                            onOpenDiagnostics,
                            iconRes = R.drawable.ic_monitor_heart,
                            explanationRes = R.string.explanation_organize_dev_diagnostics,
                            subtitleRes = R.string.diagnostics_settings_subtitle,
                            modifier = Modifier.testTag("developer.diagnostics"),
                        )
                        if (onSeedConversationFixture != null) {
                            linkRow(
                                "seed_fixture",
                                R.string.developer_seed_fixture,
                                onSeedConversationFixture,
                                iconRes = R.drawable.ic_data_object,
                                explanationRes = R.string.explanation_organize_dev_seed_fixture,
                                subtitleRes = R.string.developer_seed_fixture_subtitle,
                                modifier = Modifier.testTag("developer.seed_fixture"),
                            )
                        }
                    }
                }
                item(key = "search.Developer.11") {
                    SettingsExplainer(stringResource(R.string.streaming_debug_subtitle))
                }
            }
            item(key = "search.Developer.4") { DeveloperDemoHeader() }
            item(key = "search.Developer.5") {
                SettingsGroup(modifier = Modifier.testTag("developer.demo")) {
                    row("review_demo") { context ->
                        SettingsLink(
                            context = context,
                            title =
                                when (demoStatus) {
                                    is ReviewDemoStatus.Ready -> stringResource(R.string.review_demo_open)
                                    else -> stringResource(demoActionText)
                                },
                            subtitle =
                                when (demoStatus) {
                                    is ReviewDemoStatus.Running -> reviewDemoStageText(demoStatus.stage)
                                    is ReviewDemoStatus.Failed ->
                                        stringResource(
                                            R.string.review_demo_stage_error,
                                            reviewDemoStageText(demoStatus.stage),
                                            reviewDemoProblemText(demoStatus.problem),
                                        )
                                    is ReviewDemoStatus.Ready -> stringResource(R.string.review_demo_ready)
                                    ReviewDemoStatus.Idle ->
                                        if (demoAvailable) {
                                            stringResource(R.string.review_demo_description)
                                        } else {
                                            stringResource(R.string.review_demo_unavailable)
                                        }
                                },
                            onClick = {
                                when (demoStatus) {
                                    is ReviewDemoStatus.Ready -> onOpenDemo(demoStatus)
                                    is ReviewDemoStatus.Running -> Unit
                                    else -> confirmStart = true
                                }
                            },
                            enabled =
                                demoAvailable &&
                                    demoStatus !is ReviewDemoStatus.Running &&
                                    !(
                                        demoStatus is ReviewDemoStatus.Failed &&
                                            demoStatus.problem == ReviewDemoProblem.InvalidCheckpoint
                                    ),
                            busy = demoStatus is ReviewDemoStatus.Running,
                            modifier = Modifier.testTag("developer.demo.action"),
                            explanation = stringResource(R.string.explanation_organize_dev_demo),
                            leading = { SettingsLeadingIcon(R.drawable.ic_science) },
                        )
                    }
                    if (demoHasSavedSetup && demoStatus !is ReviewDemoStatus.Running) {
                        actionRow(
                            "review_demo_clear",
                            R.string.review_demo_clear,
                            { confirmClear = true },
                            iconRes = R.drawable.ic_delete,
                            explanationRes = R.string.explanation_organize_dev_demo_clear,
                            modifier = Modifier.testTag("developer.demo.clear"),
                            destructive = true,
                        )
                    }
                }
            }
            item(key = "search.Developer.6") {
                SettingsExplainer(stringResource(R.string.review_demo_clear_explanation))
            }
            item(key = "search.Developer.12") { SettingsSection(stringResource(R.string.about)) }
            item(key = "search.Developer.13") {
                SettingsGroup(modifier = Modifier.testTag("developer.build")) {
                    row("version") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_version),
                            build.versionName,
                            leading = { SettingsLeadingIcon(R.drawable.ic_info) },
                        )
                    }
                    row("build") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_build),
                            build.buildNumber,
                            leading = { SettingsLeadingIcon(R.drawable.ic_package_2) },
                        )
                    }
                    row("mdk") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_mdk),
                            build.mdkShortSha,
                            leading = { SettingsLeadingIcon(R.drawable.ic_data_object) },
                        )
                    }
                }
            }
            if (build.staging) {
                item(key = "search.Developer.14") { DeveloperStagingBadge() }
            }
        }
    }
    if (confirmStart) {
        WhiteNoiseAlertDialog(
            onDismissRequest = { confirmStart = false },
            title = {
                Text(
                    stringResource(demoConfirmTitle),
                )
            },
            text = {
                Text(
                    stringResource(demoConfirmBody),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmStart = false
                        onStartDemo()
                    },
                    modifier = Modifier.testTag("developer.demo.confirm"),
                ) {
                    Text(
                        stringResource(demoConfirmAction),
                    )
                }
            },
            dismissButton = {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (confirmClear) {
        WhiteNoiseAlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.review_demo_clear)) },
            text = { Text(stringResource(R.string.review_demo_clear_explanation)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        onClearDemo()
                    },
                    modifier = Modifier.testTag("developer.demo.clear.confirm"),
                ) { Text(stringResource(R.string.review_demo_clear)) }
            },
            dismissButton = {
                TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** Names the demo setup and warns that it publishes real events, right above its controls. */
@Composable
private fun DeveloperDemoHeader() {
    Column {
        SettingsSection(stringResource(R.string.review_demo_section))
        SettingsExplainer(
            stringResource(R.string.review_demo_warning),
            modifier = Modifier.testTag("developer.demo.warning"),
        )
    }
}

/** The way to Key packages, open to everyone who can see Developer tools. */
@Composable
private fun DeveloperKeyPackagesEntry(onOpenKeyPackages: () -> Unit) {
    SettingsGroup(modifier = Modifier.padding(top = WhiteNoiseSpacing.Section).testTag("developer.key_packages")) {
        linkRow(
            "key_packages",
            R.string.key_packages,
            onOpenKeyPackages,
            iconRes = R.drawable.ic_package_2,
            explanationRes = R.string.explanation_developer_key_packages,
            subtitleRes = R.string.key_packages_settings_subtitle,
            modifier = Modifier.testTag("developer.key_packages.row"),
            routeKey = SettingsDetail.KeyPackages,
        )
    }
}

@Composable
private fun reviewDemoStageText(stage: ReviewDemoStage): String =
    stringResource(
        when (stage) {
            ReviewDemoStage.Preparing -> R.string.review_demo_preparing
            ReviewDemoStage.CreatingAccount -> R.string.review_demo_creating_account
            ReviewDemoStage.PublishingProfile -> R.string.review_demo_publishing_profile
            ReviewDemoStage.CreatingConversation -> R.string.review_demo_creating_conversation
            ReviewDemoStage.SendingOriginal -> R.string.review_demo_sending_original
            ReviewDemoStage.AcceptingInvitation -> R.string.review_demo_accepting_invitation
            ReviewDemoStage.SendingDemo -> R.string.review_demo_sending_demo
            ReviewDemoStage.VerifyingDelivery -> R.string.review_demo_verifying
            ReviewDemoStage.Returning -> R.string.review_demo_returning
        },
    )

@Composable
private fun reviewDemoProblemText(problem: ReviewDemoProblem): String =
    stringResource(
        when (problem) {
            ReviewDemoProblem.Unavailable -> R.string.review_demo_unavailable
            ReviewDemoProblem.InvalidCheckpoint -> R.string.review_demo_invalid_checkpoint
            ReviewDemoProblem.OriginalMissing -> R.string.review_demo_original_missing
            ReviewDemoProblem.DemoMissing -> R.string.review_demo_account_missing
            ReviewDemoProblem.AmbiguousAccount -> R.string.review_demo_ambiguous_account
            ReviewDemoProblem.OwnerChanged -> R.string.review_demo_owner_changed
            ReviewDemoProblem.AccountSetupTimedOut -> R.string.review_demo_setup_timed_out
            ReviewDemoProblem.DeliveryTimedOut -> R.string.review_demo_delivery_timed_out
            ReviewDemoProblem.ReactionUncertain -> R.string.review_demo_reaction_uncertain
            ReviewDemoProblem.Interrupted -> R.string.review_demo_interrupted
            ReviewDemoProblem.OperationFailed -> R.string.review_demo_operation_failed
        },
    )

/** Retains the production variant badge beside build facts without changing the Settings home footer. */
@Composable
private fun DeveloperStagingBadge() {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Surface(
            shape = PillShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.testTag("developer.staging"),
        ) {
            Text(
                text = stringResource(R.string.settings_staging_badge),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp),
            )
        }
    }
}

package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.core.net.toUri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.TransientNoticeKind
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseAlertDialog
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberTransientNoticeOf
import dev.ipf.whitenoise.android.ui.navigation.SettingsDetail

/** Help: the bug report, reviewed before it leaves the app, and the build's own facts. */
@Suppress("FunctionNaming")
@Composable
internal fun HelpScreen(
    onBack: () -> Unit,
    onOpenBugReport: () -> Unit,
    onOpenAbout: () -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.help), onBack = onBack) {
        SettingsList {
            item(key = "search.HelpAboutScreens.1") {
                SettingsGroup(
                    modifier = Modifier.testTag("help.destinations"),
                    destination = SettingsDetail.Help,
                    surface = "help-destinations",
                ) {
                    linkRow(
                        "bug_report",
                        R.string.report_a_bug,
                        onOpenBugReport,
                        iconRes = R.drawable.ic_bug_report,
                        explanationRes = R.string.explanation_organize_help_bug_report,
                        subtitleRes = R.string.report_a_bug_subtitle,
                        modifier = Modifier.testTag("help.report_bug"),
                        routeKey = SettingsDetail.BugReport,
                    )
                    linkRow(
                        "about",
                        R.string.about_and_licenses,
                        onOpenAbout,
                        iconRes = R.drawable.ic_info,
                        explanationRes = R.string.explanation_organize_help_about,
                        subtitleRes = R.string.about_and_licenses_subtitle,
                        modifier = Modifier.testTag("help.about"),
                        routeKey = SettingsDetail.About,
                    )
                }
            }
        }
    }
}

/** Report a bug over the shipped issue form, opened only from this screen's own action. */
@Suppress("FunctionNaming")
@Composable
internal fun BugReportScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    BugReportContent(onBack = onBack, onOpenReport = { openHelpUrl(context, WhiteNoiseUrls.BUG_REPORT) })
}

/**
 * What the hand-off does and what it does not attach, then one action. [onOpenReport] reports whether a
 * browser accepted it; a refusal keeps the screen and offers Retry.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
// One declarative report screen keeps its launcher failure state and action in the mounted owner.

internal fun BugReportContent(
    onBack: () -> Unit,
    onOpenReport: () -> Boolean,
) {
    var openFailed by rememberSaveable { mutableStateOf(false) }

    /** Opens the bug report, recording a failure to open. */
    fun openReport() {
        openFailed = !onOpenReport()
    }

    SettingsScaffold(
        title = stringResource(R.string.report_a_bug),
        onBack = onBack,
        bottomBar = {
            SettingsBottomAction {
                SettingsSearchRowReveal("open_github", modifier = Modifier.fillMaxWidth()) {
                    val openLabel = stringResource(R.string.report_bug_open_github)
                    WhiteNoiseButton(
                        onClick = ::openReport,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .testTag("help.bug.open")
                                .explainOnLongPress(openLabel, R.string.explanation_organize_help_open_github),
                    ) { Text(openLabel) }
                }
            }
        },
    ) {
        SettingsList {
            item(key = "search.HelpAboutScreens.2") {
                SettingsSection(stringResource(R.string.report_bug_destination_section))
            }
            item(key = "search.HelpAboutScreens.3") {
                SettingsGroup(
                    modifier = Modifier.testTag("help.bug.destination"),
                    destination = SettingsDetail.BugReport,
                    surface = "bug-destination",
                ) {
                    row("destination") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.report_bug_destination),
                            stringResource(R.string.report_bug_destination_detail),
                        ) { SettingsLeadingIcon(R.drawable.ic_bug_report) }
                    }
                }
            }
            item(key = "search.HelpAboutScreens.4") {
                SettingsSection(stringResource(R.string.report_bug_privacy_section))
            }
            item(key = "search.HelpAboutScreens.5") {
                SettingsCallout(
                    text = stringResource(R.string.report_bug_no_attachments_detail),
                    modifier = Modifier.testTag("help.bug.privacy"),
                    title = stringResource(R.string.report_bug_no_attachments_title),
                    leading = { SettingsLeadingIcon(R.drawable.ic_settings_front_hand) },
                )
            }
            item(key = "search.HelpAboutScreens.6") {
                SettingsCallout(
                    text = stringResource(R.string.report_bug_public_reminder),
                    modifier = Modifier.testTag("help.bug.public"),
                    icon = R.drawable.ic_warning,
                )
            }
        }
    }
    if (openFailed) {
        HelpOpenFailureDialog(
            title = stringResource(R.string.report_bug_open_failed_title),
            body = stringResource(R.string.report_bug_open_failed_detail),
            onRetry = ::openReport,
            onDismiss = { openFailed = false },
        )
    }
}

/**
 * About & licenses: the installed build, then the bundled notices and the privacy policy. [onOpenLicenses] opens the
 * notices as their own Settings page, which Back returns here from (#4095).
 */
@Suppress("FunctionNaming", "LongParameterList")
@Composable
internal fun AboutScreen(
    appState: WhiteNoiseAppState,
    onOpenDeveloper: () -> Unit,
    onOpenLicenses: () -> Unit,
    versionName: String,
    buildNumber: String,
    mdkShortSha: String,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val alreadyEnabled =
        rememberTransientNoticeOf(R.string.developer_tools_already_enabled, TransientNoticeKind.Information)
    AboutContent(
        versionName = versionName,
        buildNumber = buildNumber,
        mdkShortSha = mdkShortSha,
        onBack = onBack,
        developerMode = appState.developerMode,
        onEnableDeveloper = {
            appState.updateDeveloperMode(true)
            appState.presentTransient(R.string.developer_tools_unlocked)
        },
        onDeveloperAlreadyEnabled = {
            alreadyEnabled()
        },
        onOpenDeveloper = onOpenDeveloper,
        onOpenLicenses = {
            onOpenLicenses()
            true
        },
        onOpenPrivacy = { openHelpUrl(context, WhiteNoiseUrls.PRIVACY_POLICY) },
    )
}

/** The list itself: build facts are read from the package, and each hand-off states its own failure. */
@Suppress("FunctionNaming", "LongParameterList", "LongMethod")
@Composable
internal fun AboutContent(
    versionName: String,
    buildNumber: String,
    mdkShortSha: String,
    onBack: () -> Unit,
    onOpenLicenses: () -> Boolean,
    onOpenPrivacy: () -> Boolean,
    developerMode: Boolean = false,
    onEnableDeveloper: () -> Unit = {},
    onDeveloperAlreadyEnabled: () -> Unit = {},
    onOpenDeveloper: () -> Unit = {},
) {
    var versionTaps by rememberSaveable(developerMode) { mutableIntStateOf(0) }
    var failure by rememberSaveable { mutableStateOf<AboutOpenFailure?>(null) }

    /** Opens the licences, recording a failure to open. */
    fun showLicenses() {
        failure = if (onOpenLicenses()) null else AboutOpenFailure.Licenses
    }

    /** Opens the privacy policy, recording a failure to open. */
    fun openPrivacy() {
        failure = if (onOpenPrivacy()) null else AboutOpenFailure.Privacy
    }

    SettingsScaffold(title = stringResource(R.string.about_and_licenses), onBack = onBack) {
        SettingsList {
            item(key = "search.HelpAboutScreens.7") { SettingsSection(stringResource(R.string.about_app_section)) }
            item(key = "search.HelpAboutScreens.8") {
                SettingsGroup(
                    modifier = Modifier.testTag("about.app"),
                    destination = SettingsDetail.About,
                    surface = "about-app",
                ) {
                    row("version") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_version),
                            versionName,
                            Modifier.testTag("about.version").clickable(role = Role.Button) {
                                if (developerMode) {
                                    onDeveloperAlreadyEnabled()
                                } else if (++versionTaps == DEVELOPER_UNLOCK_TAPS) {
                                    versionTaps = 0
                                    onEnableDeveloper()
                                }
                            },
                            leading = { SettingsLeadingIcon(R.drawable.ic_info) },
                        )
                    }
                    row("build") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_build),
                            buildNumber,
                            leading = { SettingsLeadingIcon(R.drawable.ic_package_2) },
                        )
                    }
                    row("mdk") { context ->
                        SettingsValue(
                            context,
                            stringResource(R.string.about_mdk),
                            mdkShortSha,
                            leading = { SettingsLeadingIcon(R.drawable.ic_data_object) },
                        )
                    }
                }
            }
            if (developerMode) {
                item(key = "search.HelpAboutScreens.9") {
                    SettingsGroup {
                        linkRow(
                            "developer",
                            R.string.developer,
                            onOpenDeveloper,
                            iconRes = R.drawable.ic_code,
                            explanationRes = R.string.explanation_organize_help_developer,
                            subtitleRes = R.string.developer_mode_subtitle,
                            modifier = Modifier.testTag("about.developer"),
                            routeKey = SettingsDetail.Developer,
                        )
                    }
                }
            }
            item(key = "search.HelpAboutScreens.10") { SettingsSection(stringResource(R.string.about_legal_section)) }
            item(key = "search.HelpAboutScreens.11") {
                SettingsGroup(modifier = Modifier.testTag("about.legal")) {
                    linkRow(
                        "licenses",
                        R.string.open_source_licenses,
                        ::showLicenses,
                        iconRes = R.drawable.ic_description,
                        explanationRes = R.string.explanation_organize_help_licenses,
                        subtitleRes = R.string.open_source_licenses_subtitle,
                        modifier = Modifier.testTag("about.licenses"),
                        routeKey = SettingsDetail.Licenses,
                    )
                    linkRow(
                        "privacy",
                        R.string.privacy_policy,
                        ::openPrivacy,
                        iconRes = R.drawable.ic_settings_front_hand,
                        explanationRes = R.string.explanation_organize_help_privacy,
                        subtitleRes = R.string.privacy_policy_subtitle,
                        modifier = Modifier.testTag("about.privacy_policy"),
                    )
                }
            }
        }
    }
    failure?.let { unavailable ->
        HelpOpenFailureDialog(
            title = stringResource(unavailable.titleRes),
            body = stringResource(R.string.external_open_failed_detail),
            onRetry = if (unavailable == AboutOpenFailure.Licenses) ::showLicenses else ::openPrivacy,
            onDismiss = { failure = null },
        )
    }
}

/** Which About hand-off was refused, so Retry repeats that one and nothing else. */
internal enum class AboutOpenFailure(
    val titleRes: Int,
) {
    Licenses(R.string.licenses_open_failed_title),
    Privacy(R.string.privacy_policy_open_failed_title),
}

/** A refused hand-off keeps the screen: Retry repeats the same reviewed action, Cancel closes. */
@Suppress("FunctionNaming")
@Composable
private fun HelpOpenFailureDialog(
    title: String,
    body: String,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    WhiteNoiseAlertDialog(
        ownerKey = LocalSettingsCardMorph.current to attempt,
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    close {
                        onDismiss()
                        attempt++
                        onRetry()
                    }
                },
            ) { Text(stringResource(R.string.retry)) }
        },
        modifier = Modifier.testTag("help.open_failed"),
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.cancel)) } },
        title = { Text(title) },
        text = { Text(body) },
    )
}

/** Reports whether a browser accepted the hand-off; no app-owned data is placed in the intent. */
private fun openHelpUrl(
    context: Context,
    url: String,
): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, url.toUri())
    return runCatching { context.startActivity(intent) }.isSuccess
}

private const val DEVELOPER_UNLOCK_TAPS = 7

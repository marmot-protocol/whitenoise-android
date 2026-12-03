package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.WhiteNoiseUrls
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.Explanation
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.common.rememberClipboardCopier
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/**
 * AI Agents: one setup prompt for every supported harness, the public key it carries, the harnesses it works
 * with, and the setup guide. Only the active account's public npub reaches the clipboard, and nothing here
 * installs a connector, creates an account or contacts an agent.
 */
@Suppress("FunctionNaming")
@Composable
internal fun AiAgentsScreen(
    appState: WhiteNoiseAppState,
    onBack: () -> Unit,
    onReviewKey: () -> Unit,
) {
    val context = LocalContext.current
    val clipboard = rememberClipboardCopier()
    val active = appState.activeAccount
    val npub = active?.let { appState.npub(it.accountIdHex) }?.takeIf { it.startsWith(NPUB_PREFIX) }
    AiAgentsContent(
        npub = npub,
        onBack = onBack,
        onCopy = { label, value -> clipboard.copy(value, label) },
        onOpenDocs = { openAgentSetupGuide(context) },
        onReviewKey = onReviewKey,
    )
}

/**
 * The list itself, over a resolved public key. A null [npub] states why setup is unavailable and leaves every
 * identity-dependent control disabled; [onOpenDocs] reports whether a browser accepted the hand-off.
 */
@Suppress("FunctionNaming", "LongMethod")
@Composable
internal fun AiAgentsContent(
    npub: String?,
    onBack: () -> Unit,
    onCopy: (String, String) -> Boolean,
    onOpenDocs: () -> Boolean,
    onReviewKey: () -> Unit = {},
) {
    var feedback by rememberSaveable(npub) { mutableStateOf<Int?>(null) }
    val publicKeyLabel = stringResource(R.string.public_key)
    val promptLabel = stringResource(R.string.ai_agents)
    val prompt = npub?.let { stringResource(R.string.ai_agents_setup_prompt, it) }
    // Copy outcomes answer under the key they concern; the guide's outcome answers under the guide row.
    val guideFeedback = feedback?.takeIf { it in guideOutcomes }
    val copyFeedback = feedback?.takeUnless { it in guideOutcomes }
    SettingsScaffold(title = stringResource(R.string.ai_agents), onBack = onBack) {
        SettingsList {
            if (npub == null) {
                item(key = "search.AiAgents.2") {
                    SettingsCallout(
                        text = stringResource(R.string.ai_agents_public_key_unavailable),
                        modifier = Modifier.testTag("ai_agents.public_key_unavailable"),
                        isError = true,
                    )
                }
            }
            item(key = "search.AiAgents.3") {
                Text(
                    text = stringResource(R.string.ai_agents_setup_intro),
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset)
                            .testTag("ai_agents.setup_intro"),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            item(key = "search.AiAgents.4") {
                val copyLabel = stringResource(R.string.ai_agents_copy_setup_prompt)
                WhiteNoiseButton(
                    onClick = {
                        // A refused copy clears an earlier confirmation; the copier reports the refusal.
                        prompt?.let {
                            feedback = if (onCopy(promptLabel, it)) R.string.ai_agents_prompt_copied else null
                        }
                    },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin)
                            .testTag("ai_agents.copy_setup_prompt")
                            .explainOnLongPress(
                                Explanation(copyLabel, stringResource(R.string.explanation_organize_ai_setup_prompt)),
                            ),
                    enabled = prompt != null,
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_content_copy),
                        contentDescription = null,
                        modifier = Modifier.size(SetupCopyIconSize),
                    )
                    Text(text = copyLabel, modifier = Modifier.padding(start = WhiteNoiseSpacing.Related))
                }
            }
            item(key = "search.AiAgents.5") {
                SettingsGroup(modifier = Modifier.testTag("ai_agents.key")) {
                    row("public_key") { rowContext ->
                        SettingsAction(
                            context = rowContext,
                            title = stringResource(R.string.copy_public_key),
                            onClick = {
                                npub?.let {
                                    feedback = if (onCopy(publicKeyLabel, it)) R.string.public_key_copied else null
                                }
                            },
                            modifier = Modifier.testTag("ai_agents.copy_public_key"),
                            subtitle = npub?.let(::abbreviatedNpub),
                            enabled = npub != null,
                            explanation = stringResource(R.string.explanation_organize_ai_copy_public_key),
                            leading = { SettingsLeadingIcon(R.drawable.ic_content_copy) },
                        )
                    }
                }
            }
            item(key = "search.AiAgents.6") {
                SettingsExplainer(stringResource(R.string.ai_agents_setup_prompt_disclosure))
            }
            copyFeedback?.let(::feedbackItem)
            item(key = "search.AiAgents.8") { SettingsSection(stringResource(R.string.ai_agents_works_with)) }
            item(key = "search.AiAgents.9") { AgentHarnessGrid() }
            item(key = "search.AiAgents.7") {
                SettingsGroup(modifier = Modifier.testTag("ai_agents.manual")) {
                    row("review_agent_key") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.ai_agent_review_key),
                            onClick = onReviewKey,
                            enabled = npub != null,
                            modifier = Modifier.testTag("ai_agents.review_key"),
                            leading = { SettingsLeadingIcon(R.drawable.ic_cable) },
                        )
                    }
                    row("docs") { rowContext ->
                        SettingsLink(
                            context = rowContext,
                            title = stringResource(R.string.ai_agents_setup_guide),
                            onClick = { feedback = documentationOutcome(onOpenDocs()) },
                            modifier = Modifier.testTag("ai_agents.docs"),
                            explanation = stringResource(R.string.explanation_organize_ai_setup_guide),
                            leading = { SettingsLeadingIcon(R.drawable.ic_menu_book) },
                        )
                    }
                }
            }
            guideFeedback?.let(::feedbackItem)
        }
    }
}

/** The latest outcome, announced politely; only one is shown at a time, next to the control that produced it. */
private fun LazyListScope.feedbackItem(message: Int) {
    item(key = "search.AiAgents.10") {
        SettingsCallout(
            text = stringResource(message),
            modifier =
                Modifier
                    .testTag("ai_agents.feedback")
                    .semantics { liveRegion = LiveRegionMode.Polite },
            isError = message == R.string.ai_agents_setup_guide_failed,
        )
    }
}

private val guideOutcomes = setOf(R.string.ai_agents_setup_guide_opened, R.string.ai_agents_setup_guide_failed)

/** The guide hand-off states its own outcome rather than leaving the tap unanswered. */
private fun documentationOutcome(opened: Boolean): Int {
    if (opened) return R.string.ai_agents_setup_guide_opened
    return R.string.ai_agents_setup_guide_failed
}

/** The visible key stays short; the clipboard payload and the setup prompt carry the complete public key. */
private fun abbreviatedNpub(npub: String): String {
    if (npub.length <= NPUB_PREFIX_CHARS + NPUB_SUFFIX_CHARS) return npub
    return "${npub.take(NPUB_PREFIX_CHARS)}…${npub.takeLast(NPUB_SUFFIX_CHARS)}"
}

/** Reports whether a browser accepted the setup guide hand-off, so the screen can state the outcome. */
private fun openAgentSetupGuide(context: Context): Boolean {
    val intent = Intent(Intent.ACTION_VIEW, WhiteNoiseUrls.AGENT_SETUP_GUIDE.toUri())
    return runCatching { context.startActivity(intent) }.isSuccess
}

internal const val NPUB_PREFIX = "npub1"
private const val NPUB_PREFIX_CHARS = 12
private const val NPUB_SUFFIX_CHARS = 5
private val SetupCopyIconSize = 24.dp

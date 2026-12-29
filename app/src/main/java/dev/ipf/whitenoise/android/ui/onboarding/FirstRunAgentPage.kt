package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.ui.settings.AgentHarnessGrid
import dev.ipf.whitenoise.android.ui.settings.AgentSetupIntro
import dev.ipf.whitenoise.android.ui.settings.AgentSetupPromptActions
import dev.ipf.whitenoise.android.ui.settings.SettingsExplainer
import dev.ipf.whitenoise.android.ui.settings.SettingsList
import dev.ipf.whitenoise.android.ui.settings.SettingsScaffold
import dev.ipf.whitenoise.android.ui.settings.SettingsSection

/**
 * The setup half of AI agents, readable before an account exists. The prompt carries the public key, so only
 * [onAction] creates the account; AI agents then finishes that Copy or Share.
 */
@Composable
internal fun FirstRunAgentPage(
    onBack: () -> Unit,
    onAction: (AgentPromptAction) -> Unit,
) {
    SettingsScaffold(title = stringResource(R.string.first_run_connect_agent), onBack = onBack) {
        SettingsList {
            item(key = "intro") { AgentSetupIntro() }
            item(key = "prompt") {
                AgentSetupPromptActions(
                    enabled = true,
                    copyExplanation = R.string.explanation_first_start_ai_setup_prompt,
                    shareExplanation = R.string.explanation_first_start_ai_setup_share,
                    onAction = onAction,
                )
            }
            item(key = "disclosure") {
                SettingsExplainer(stringResource(R.string.ai_agents_setup_prompt_disclosure))
            }
            item(key = "works_with") { SettingsSection(stringResource(R.string.ai_agents_works_with)) }
            item(key = "harnesses") { AgentHarnessGrid() }
        }
    }
}

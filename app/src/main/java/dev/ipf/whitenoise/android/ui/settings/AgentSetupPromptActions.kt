package dev.ipf.whitenoise.android.ui.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.share.launchOutboundShare
import dev.ipf.whitenoise.android.share.outboundShareIntent
import dev.ipf.whitenoise.android.share.presentOutboundShareFailure
import dev.ipf.whitenoise.android.state.AgentPromptAction
import dev.ipf.whitenoise.android.state.WhiteNoiseAppState
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButton
import dev.ipf.whitenoise.android.ui.common.WhiteNoiseButtonDefaults
import dev.ipf.whitenoise.android.ui.common.amoledSecondaryOutlineBorder
import dev.ipf.whitenoise.android.ui.common.explainOnLongPress
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** What to do with the setup prompt, and the one computer the agent needs. */
@Composable
internal fun AgentSetupIntro() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
        verticalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
    ) {
        Text(
            text = stringResource(R.string.ai_agents_setup_intro),
            modifier = Modifier.testTag("ai_agents.setup_intro"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            text = stringResource(R.string.ai_agents_setup_requirement),
            modifier = Modifier.testTag("ai_agents.setup_requirement"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

/**
 * Copy is the primary action; Share beside it offers the same prompt to another app. Both need the public key.
 * Holding Copy or Share explains it with [copyExplanation] or [shareExplanation], since on first start the same tap
 * also creates the account.
 */
@Composable
internal fun AgentSetupPromptActions(
    enabled: Boolean,
    @StringRes copyExplanation: Int,
    @StringRes shareExplanation: Int,
    onAction: (AgentPromptAction) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.CompactScreenMargin),
        horizontalArrangement = Arrangement.spacedBy(WhiteNoiseSpacing.Related),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val copyLabel = stringResource(R.string.ai_agents_copy_setup_prompt)
        WhiteNoiseButton(
            onClick = { onAction(AgentPromptAction.Copy) },
            modifier =
                Modifier
                    .weight(1f)
                    .testTag("ai_agents.copy_setup_prompt")
                    .explainOnLongPress(copyLabel, copyExplanation),
            enabled = enabled,
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_content_copy),
                contentDescription = null,
                modifier = Modifier.size(PromptActionIconSize),
            )
            Text(text = copyLabel, modifier = Modifier.padding(start = WhiteNoiseSpacing.Related))
        }
        val shareLabel = stringResource(R.string.ai_agents_share_setup_prompt)
        OutlinedIconButton(
            onClick = { onAction(AgentPromptAction.Share) },
            modifier =
                Modifier
                    .size(WhiteNoiseButtonDefaults.TaskHeight)
                    .testTag("ai_agents.share_setup_prompt")
                    .explainOnLongPress(shareLabel, shareExplanation),
            enabled = enabled,
            border = amoledSecondaryOutlineBorder(enabled),
        ) {
            Icon(
                painter = painterResource(R.drawable.ic_share),
                contentDescription = shareLabel,
                modifier = Modifier.size(PromptActionIconSize),
            )
        }
    }
}

/** Opens Android's share sheet with exactly the text Copy writes, so only the public npub leaves the app. */
internal fun shareAgentSetupPrompt(
    context: Context,
    appState: WhiteNoiseAppState,
    prompt: String,
) {
    val title = context.getString(R.string.ai_agents_share_setup_prompt)
    launchOutboundShare(context, outboundShareIntent(prompt, emptyList()), title)
        .onFailure { appState.presentOutboundShareFailure("AGENT_SETUP_PROMPT_SHARE", it) }
}

private val PromptActionIconSize = 24.dp

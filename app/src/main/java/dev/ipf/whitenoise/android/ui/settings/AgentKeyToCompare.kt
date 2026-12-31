package dev.ipf.whitenoise.android.ui.settings

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.ui.common.MyAgentMarkSwitch
import dev.ipf.whitenoise.android.ui.theme.WhiteNoiseSpacing

/** A checked key in full, to be compared with the agent's own, and the switch that marks it as the user's agent. */
@Composable
internal fun AgentKeyToCompare(key: AgentKeyCheck.Valid) {
    SettingsExplainer(stringResource(R.string.ai_agent_key_compare))
    FullPublicKey(
        npub = key.npub,
        // Aligned with the explainers and the field's text, not the field's outline.
        modifier = Modifier.fillMaxWidth().padding(horizontal = WhiteNoiseSpacing.SettingsSectionInset),
        testTag = "ai_agents.checked_key",
        textAlign = TextAlign.Start,
    )
    MyAgentMarkSwitch(key.accountIdHex, keyShown = true)
}

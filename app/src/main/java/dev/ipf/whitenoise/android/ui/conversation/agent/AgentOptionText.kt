@file:Suppress("FunctionNaming") // Composable names follow the framework convention.

package dev.ipf.whitenoise.android.ui.conversation.agent

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import dev.ipf.whitenoise.android.R
import dev.ipf.whitenoise.android.core.agent.AgentItemSanitizer
import dev.ipf.whitenoise.android.core.agent.AgentSessionSetting
import dev.ipf.whitenoise.android.core.agent.MAX_AGENT_PATH_LENGTH

/** A setting's value as people read it, with the [exact] wire value when that differs. */
@Immutable
internal data class AgentOptionText(
    val shown: String,
    val exact: String? = null,
)

/**
 * The agent's own label for [value], else the app's words for a permission mode, else the short model name or the value
 * itself. A model or permission shown in other words keeps its [AgentOptionText.exact] value. Display only: requests
 * carry the wire value and [AgentSessionSetting.requestSummary].
 */
@Composable
internal fun AgentSessionSetting.optionText(value: String): AgentOptionText {
    val permission = permissionModeLabel(id, value).takeIf { optionLabels[value] == null }
    val shown = if (permission != null) stringResource(permission) else displayOption(value)
    return AgentOptionText(shown, exactModelId(value) ?: exactPermission(value).takeIf { it != shown })
}

/** The wire value of a permission setting, or null for any other setting. */
private fun AgentSessionSetting.exactPermission(value: String): String? =
    AgentItemSanitizer.singleLine(value, MAX_AGENT_PATH_LENGTH).takeIf { id in permissionLabels }

/** Lets TalkBack read the [exact] id after a [shown] name that stands for it; the visible text stays short. */
internal fun Modifier.speakingExactValue(
    shown: String,
    exact: String?,
): Modifier = if (exact == null) this else semantics { contentDescription = "$shown, $exact" }

/**
 * Words for the permission values that Claude Code and Codex send without a label of their own. A value that is not
 * listed is shown as the agent sent it.
 */
internal fun permissionModeLabel(
    settingId: String,
    value: String,
): Int? = permissionLabels[settingId]?.get(value)

private val claudePermissionLabels =
    mapOf(
        "default" to R.string.agent_permission_ask_first,
        "plan" to R.string.agent_permission_plan,
        "acceptEdits" to R.string.agent_permission_accept_edits,
        "auto" to R.string.agent_permission_auto,
        "dontAsk" to R.string.agent_permission_dont_ask,
        "bypassPermissions" to R.string.agent_permission_bypass,
    )

private val codexApprovalLabels =
    mapOf(
        "untrusted" to R.string.agent_approval_policy_untrusted,
        "on-request" to R.string.agent_approval_policy_on_request,
        "on-failure" to R.string.agent_approval_policy_on_failure,
        "never" to R.string.agent_approval_policy_never,
    )

private val codexSandboxLabels =
    mapOf(
        "readOnly" to R.string.agent_sandbox_read_only,
        "workspaceWrite" to R.string.agent_sandbox_workspace_write,
        "dangerFullAccess" to R.string.agent_sandbox_full_access,
    )

/** The settings that hold a permission, each with the words for its known values. */
private val permissionLabels =
    mapOf(
        "permission_mode" to claudePermissionLabels,
        "approval_policy" to codexApprovalLabels,
        "sandbox" to codexSandboxLabels,
    )

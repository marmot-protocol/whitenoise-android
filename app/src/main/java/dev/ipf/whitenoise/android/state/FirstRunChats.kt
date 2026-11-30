package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class FirstRunAction { NewChat, Invite, Support }

private const val ACCOUNT = "first_run_chats_account"
private const val ACTION = "first_run_chats_action"

internal data class FirstRunChatHandoff(
    val action: FirstRunAction,
    val account: AccountSummaryFfi,
    val runtime: Int,
    val nickname: String,
    val retrySetup: Boolean = false,
)

/** Holds the install-local name and the social action until the native identity is ready. */
internal class FirstRunChats(
    private val preferences: SharedPreferences,
    private val context: Context? = null,
) {
    var nickname by mutableStateOf<String?>(null)
        private set

    var connecting by mutableStateOf(false)
        private set

    var failed by mutableStateOf(false)
        private set

    var nicknameEditable by mutableStateOf(true)
        private set

    var handoff by mutableStateOf<FirstRunChatHandoff?>(null)
        private set

    var pendingAction by mutableStateOf<FirstRunAction?>(null)
        private set

    private var accepted: FirstRunChatHandoff? = null
    private val savedAction: FirstRunAction?
        get() {
            val value = preferences.getString(ACTION, null)
            return FirstRunAction.entries.firstOrNull { it.name == value }
        }

    /**
     * Prepares the local nickname once the account list is known to be empty. Only an install that was never updated
     * counts as fresh, so an install updated before its first launch keeps the Welcome route.
     */
    suspend fun prepareWithoutAccount(app: WhiteNoiseAppState) {
        if (app.accounts.isNotEmpty()) {
            complete()
            return
        }
        if (!app.accountListLoaded || context == null) return
        val freshInstall =
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                info.firstInstallTime == info.lastUpdateTime
            }
        prepare(freshInstall) { app.marmotIo { randomProfilePseudonym() } }
    }

    /** Resumes a confirmed first-run action for its restored account, otherwise ends first-run entry. */
    fun phaseForExistingAccount(
        account: AccountSummaryFfi,
        app: WhiteNoiseAppState,
    ): AppPhase {
        if (restoreConnection(account, app.runtimeGeneration, soleAccount = app.accounts.size == 1)) {
            return AppPhase.Onboarding
        }
        complete()
        return AppPhase.Ready
    }

    /** Starts the confirmed action's setup on the app's mutation scope and enters Ready once the handoff exists. */
    fun connect(
        action: FirstRunAction,
        app: WhiteNoiseAppState,
        signUp: AppProfileSignUp,
        markReady: () -> Unit,
    ) {
        app.launchMutation {
            val ready =
                connect(
                    action,
                    app.runtimeGeneration,
                    signUp::createFirstRunIdentity,
                    signUp::awaitFirstRunNetworkReadiness,
                )
            if (ready) markReady()
        }
    }

    /** Restores a saved nickname and action, or suggests a nickname on a fresh install that has not completed. */
    suspend fun prepare(
        freshInstall: Boolean,
        suggestNickname: suspend () -> String,
    ) {
        if (preferences.getBoolean(COMPLETE, false) || nickname != null) return
        val saved = preferences.getString(NICKNAME, null)
        if (freshInstall || saved != null) updateNickname(saved ?: suggestNickname())
        if (saved != null) pendingAction = savedAction
    }

    /** Saves an edited nickname while it is still local, unconfirmed and first-run entry has not completed. */
    fun updateNickname(value: String) {
        val clean = ProfileSanitizer.displayName(value) ?: return
        if (!nicknameEditable || preferences.getBoolean(COMPLETE, false)) return
        preferences.edit().putString(NICKNAME, clean).apply()
        nickname = clean
    }

    /** A cold start can retry the confirmed action once the same signed-in profile is restored. */
    @Suppress("ReturnCount") // Missing or unmatched ownership data stays on the ordinary account route.
    fun restoreConnection(
        account: AccountSummaryFfi,
        runtime: Int,
        soleAccount: Boolean = false,
    ): Boolean {
        if (preferences.getBoolean(COMPLETE, false)) return false
        val savedAccount = preferences.getString(ACCOUNT, null)
        // Until the native call returns, only a single newly present local profile can own the confirmed action.
        val createdBeforeReceipt =
            savedAccount == null && soleAccount && account.localSigning && !account.externalSigning
        if (account.signedOut || (savedAccount != account.label && !createdBeforeReceipt)) return false
        val name = preferences.getString(NICKNAME, null) ?: return false
        val action = savedAction ?: return false
        accepted = FirstRunChatHandoff(action, account, runtime, name)
        pendingAction = action
        nickname = name
        nicknameEditable = false
        failed = true
        return true
    }

    /** Ends first-run entry when any account other than the pending first-run identity becomes active. */
    fun accountActivated(label: String) {
        val pendingOwner = accepted?.account?.label ?: handoff?.account?.label
        if (pendingOwner != label) complete()
    }

    /** A deliberate sign-in can supersede an attempt which has no accepted account yet. */
    fun enteringSignIn() {
        if (accepted == null) {
            preferences.edit().remove(ACTION).apply()
            pendingAction = null
        }
    }

    /** An existing or newly activated profile ends install-only entry for this device. */
    fun complete() {
        if (!preferences.getBoolean(COMPLETE, false)) {
            preferences
                .edit()
                .remove(NICKNAME)
                .remove(ACCOUNT)
                .remove(ACTION)
                .putBoolean(COMPLETE, true)
                .apply()
        }
        nickname = null
        accepted = null
        handoff = null
        pendingAction = null
        failed = false
    }

    /** Lets Chats consume the current handoff exactly once, which ends first-run entry. */
    fun takeHandoff(request: FirstRunChatHandoff): Boolean {
        if (handoff !== request) return false
        complete()
        return true
    }

    /**
     * Creates or reuses the accepted identity for [action] and waits until it is network ready. Returns true when
     * the handoff is ready for Chats; a failure keeps the accepted account for Retry.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Native failures keep the accepted receipt retryable.
    suspend fun connect(
        action: FirstRunAction,
        runtime: Int,
        create: suspend (String) -> AccountSummaryFfi,
        awaitReady: suspend (FirstRunChatHandoff) -> Unit,
    ): Boolean {
        val name = nickname ?: return false
        if (connecting) return false
        connecting = true
        pendingAction = action
        nicknameEditable = false
        val retrySetup = failed
        failed = false
        try {
            if (accepted == null) preferences.saveFirstRunConnection(action, account = null)
            val request =
                accepted?.copy(action = action, retrySetup = retrySetup)
                    ?: FirstRunChatHandoff(action, create(name), runtime, name)
            accepted = request
            preferences.saveFirstRunConnection(action, request.account.label)
            // Retry only the wait once native creation and policy qualification have succeeded.
            if (accepted !== request) return false
            awaitReady(request)
            if (accepted !== request) return false
            handoff = request
            nickname = null
            accepted = null
            return true
        } catch (failure: Exception) {
            rethrowIfCancellation(failure)
            failed = true
            return false
        } finally {
            connecting = false
        }
    }

    internal companion object {
        const val NICKNAME = "first_run_chats_nickname"
        const val COMPLETE = "first_run_chats_complete"
    }
}

/** Commits the confirmed action and its account, if known, before the next native step can run. */
private suspend fun SharedPreferences.saveFirstRunConnection(
    action: FirstRunAction,
    account: String?,
) = withContext(Dispatchers.IO) {
    check(edit().putString(ACCOUNT, account).putString(ACTION, action.name).commit()) {
        "Could not save the first-run connection"
    }
}

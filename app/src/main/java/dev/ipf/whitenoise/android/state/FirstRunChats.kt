package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

private const val STARTED = "first_run_chats_started"
private const val AUTO_START_USED = "first_run_chats_auto_start_used"

/** Holds the install-local name until first-run setup has published it as a new identity. */
internal class FirstRunChats(
    private val preferences: SharedPreferences,
    private val context: Context? = null,
) {
    /** Read before the runtime opens: no runtime data means a new install or one whose storage was cleared. */
    internal val startedWithoutData = context?.let { !File(it.filesDir, MarmotClient.ROOT_DIRECTORY).exists() } == true

    var nickname by mutableStateOf<String?>(null)
        private set

    var connecting by mutableStateOf(false)
        private set

    var failed by mutableStateOf(false)
        private set

    /** The account first-run setup created on this install, so its empty Chats can say the app created it. */
    var createdAccount by mutableStateOf(preferences.getString(CREATED, null))
        private set

    /** The name [createdAccount] was published with, shown until its profile is cached. */
    var createdName by mutableStateOf(preferences.getString(CREATED_NAME, null))
        private set

    /** A welcome action tapped before the account existed; Chats runs it once, after the account opens. */
    var pendingAction by mutableStateOf<String?>(null)
        private set

    /** True once setup has begun publishing the name, including after a cold start that restores it. */
    var started by mutableStateOf(false)
        private set

    /**
     * True until this install has made its one automatic start. A failure, a Sign in choice or a Welcome shown for a
     * personal invite spends it too, so afterwards only Retry creates the account, including after process death.
     */
    var autoStartAvailable by mutableStateOf(!preferences.getBoolean(AUTO_START_USED, false))
        private set

    /**
     * Prepares the local nickname once the account list is known to be empty. An install counts as fresh when it was
     * never updated or started without runtime data, which covers Clear storage after an update.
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
                startedWithoutData || info.firstInstallTime == info.lastUpdateTime
            }
        prepare(freshInstall) { app.marmotIo { randomProfilePseudonym() } }
    }

    /** Starts setup on the app's mutation scope and enters Ready once the new identity is active. */
    fun connect(
        app: WhiteNoiseAppState,
        signUp: AppProfileSignUp,
        markReady: () -> Unit,
    ) {
        app.launchMutation { if (connect(signUp::createFirstRunIdentity)) markReady() }
    }

    /** Restores a saved nickname, or suggests one on a fresh install that has not completed first-run entry. */
    suspend fun prepare(
        freshInstall: Boolean,
        suggestNickname: suspend () -> String,
    ) {
        if (preferences.getBoolean(COMPLETE, false) || nickname != null) return
        val saved = preferences.getString(NICKNAME, null)
        if (saved != null) {
            updateNickname(saved)
            started = preferences.getBoolean(STARTED, false)
            // An attempt that a cold start finds without an account ended without one, so offer Retry.
            failed = started
        } else if (freshInstall) {
            // Without a suggested name the install falls back to Welcome instead of failing startup.
            suggestedOrNull(suggestNickname)?.let(::updateNickname)
        }
    }

    @Suppress("TooGenericExceptionCaught") // Any native failure only skips the suggestion.
    private suspend fun suggestedOrNull(suggest: suspend () -> String): String? =
        try {
            suggest()
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            null
        }

    /**
     * Returns true once per install, when first-run Chats may create the account without a tap. [connect] saves the
     * spent start with the attempt, so a process that ends before the attempt begins starts again on the next launch.
     */
    fun takeAutoStart(): Boolean {
        if (nickname == null || !autoStartAvailable) return false
        autoStartAvailable = false
        return true
    }

    /** Spends the automatic start without creating; a Welcome shown for a personal invite leaves creation to it. */
    fun declineAutoStart() {
        if (!autoStartAvailable) return
        preferences.edit().putBoolean(AUTO_START_USED, true).apply()
        autoStartAvailable = false
    }

    /** Saves a suggested nickname while first-run entry has not completed. */
    private fun updateNickname(value: String) {
        val clean = ProfileSanitizer.displayName(value) ?: return
        if (preferences.getBoolean(COMPLETE, false)) return
        preferences.edit().putString(NICKNAME, clean).apply()
        nickname = clean
    }

    /** Remembers [action] for Chats while the account is still being created; a later tap replaces it. */
    fun queue(action: String) {
        pendingAction = action
    }

    /** Returns the queued action once and forgets it. */
    fun takePendingAction(): String? = pendingAction.also { pendingAction = null }

    /** Records [account] as the one first-run setup created, published as [name], before Chats opens. */
    suspend fun recordCreated(
        account: String,
        name: String,
    ) {
        withContext(Dispatchers.IO) {
            preferences
                .edit()
                .putString(CREATED, account)
                .putString(CREATED_NAME, name)
                .commit()
        }
        createdAccount = account
        createdName = name
    }

    /** A deliberate Sign in choice leaves account creation to Retry, even if it comes back. */
    fun enteringSignIn() {
        declineAutoStart()
    }

    /** An existing or newly activated profile ends install-only entry for this device. */
    fun complete() {
        if (!preferences.getBoolean(COMPLETE, false)) {
            preferences
                .edit()
                .remove(NICKNAME)
                .remove(STARTED)
                .remove(AUTO_START_USED)
                .putBoolean(COMPLETE, true)
                .apply()
        }
        nickname = null
        started = false
        failed = false
    }

    /**
     * Creates the identity, which publishes the nickname, and returns true, having ended first-run entry, when Chats
     * can open. A failure keeps the nickname for Retry.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Native failures stay retryable.
    suspend fun connect(create: suspend (String) -> AccountSummaryFfi): Boolean {
        val name = nickname ?: return false
        if (connecting) return false
        connecting = true
        started = true
        failed = false
        autoStartAvailable = false
        return try {
            withContext(Dispatchers.IO) {
                val saved =
                    preferences
                        .edit()
                        .putBoolean(STARTED, true)
                        .putBoolean(AUTO_START_USED, true)
                        .commit()
                check(saved) { "Could not save first-run setup" }
            }
            recordCreated(create(name).label, name)
            complete()
            true
        } catch (failure: Exception) {
            // Creation throws a cancellation when a newer selection supersedes it; only this job's own cancellation
            // propagates, so a superseded attempt still offers Retry.
            if (failure is CancellationException) currentCoroutineContext().ensureActive()
            pendingAction = null
            failed = true
            false
        } finally {
            connecting = false
        }
    }

    internal companion object {
        const val NICKNAME = "first_run_chats_nickname"
        const val COMPLETE = "first_run_chats_complete"
        const val CREATED = "first_run_chats_created_account"
        const val CREATED_NAME = "first_run_chats_created_name"
    }
}

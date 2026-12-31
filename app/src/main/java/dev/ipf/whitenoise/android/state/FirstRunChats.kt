package dev.ipf.whitenoise.android.state

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.whitenoise.android.core.MarmotClient
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

private const val PENDING_RESTRICTION = "first_run_chats_pending_restriction"
private const val STARTED = "first_run_chats_started"

/**
 * Holds the install-local name until first-run setup creates and publishes it as a new identity. Nothing is created
 * until the user shares, opens a contact, searches by name, starts a group, messages the team or takes the agent
 * setup prompt.
 */
internal class FirstRunChats(
    private val preferences: SharedPreferences,
    private val context: Context? = null,
) {
    /** Read before the runtime opens: no runtime data means a new install or one whose storage was cleared. */
    internal val startedWithoutData = context?.let { !File(it.filesDir, MarmotClient.ROOT_DIRECTORY).exists() } == true

    var nickname by mutableStateOf<String?>(null)
        private set

    /** The draft belongs to the pending tap only. After activation MDK owns the account preference. */
    var directoryRestricted by mutableStateOf(preferences.getBoolean(PENDING_RESTRICTION, false))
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

    /**
     * A welcome action tapped before the account existed; Chats runs it once, after the account opens. It stays saved
     * until Chats takes it, so a process death right after setup still runs it.
     */
    var pendingAction by mutableStateOf(preferences.getString(PENDING_ACTION, null))
        private set

    /** A pasted or scanned contact that committed setup; Chats opens its profile once, after the account opens. */
    var pendingProfile by mutableStateOf(preferences.getString(PENDING_PROFILE, null))
        private set

    /** The setup prompt tap that started setup, taken by [takePendingPrompt]. */
    internal val promptTap = AgentPromptTap()

    /** True once setup has begun publishing the name, including after a cold start that restores it. */
    var started by mutableStateOf(false)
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
        restricted: Boolean,
        markReady: () -> Unit,
    ) {
        app.launchMutation {
            if (connect(restricted) { app.profileSignUp.createFirstRunIdentity(it, restricted) }) markReady()
        }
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
            // An attempt that a cold start finds without an account ended without one, so offer Retry, which still
            // finishes the tap that started it.
            failed = started
            if (started) {
                queue(preferences.getString(PENDING_ACTION, null), preferences.getString(PENDING_PROFILE, null))
            }
        } else if (freshInstall) {
            // Without a suggested name the install falls back to Welcome instead of failing startup.
            suggestedOrNull(suggestNickname)?.let(::updateNickname)
        }
    }

    /** Saves a suggested or edited nickname while first-run entry has not completed; blank names are ignored. */
    fun updateNickname(value: String) {
        val clean = ProfileSanitizer.displayName(value) ?: return
        if (preferences.getBoolean(COMPLETE, false)) return
        preferences.edit().putString(NICKNAME, clean).apply()
        nickname = clean
    }

    /**
     * Remembers what Chats opens once the account exists: [action], or the profile for a pasted or scanned [profile].
     * [prompt] is what the AI agents page then does with the setup prompt. A later tap replaces all three.
     */
    fun queue(
        action: String?,
        profile: String? = null,
        prompt: AgentPromptAction? = null,
    ) {
        pendingAction = action
        pendingProfile = profile
        promptTap.action = prompt
    }

    /** Returns the queued action once and forgets it. */
    fun takePendingAction(): String? =
        pendingAction.also {
            pendingAction = null
            preferences.edit().remove(PENDING_ACTION).apply()
        }

    /** Returns the queued contact once and forgets it. */
    fun takePendingProfile(): String? =
        pendingProfile.also {
            pendingProfile = null
            preferences.edit().remove(PENDING_PROFILE).apply()
        }

    /** Binds the saved tap to the native account before Android exposes it as active. */
    suspend fun recordCreated(
        account: String,
        name: String,
    ) {
        val saved =
            withContext(Dispatchers.IO) {
                preferences
                    .edit()
                    .putString(CREATED, account)
                    .putString(CREATED_NAME, name)
                    .commit()
            }
        check(saved) { "Could not save first-run account" }
        createdAccount = account
        createdName = name
    }

    /**
     * Called on the wipe journal's IO dispatcher. Keep the owner until the write succeeds so a failed
     * commit that already changed SharedPreferences in memory still retries the removal.
     */
    fun forgetWipedAccount(account: String) {
        if (createdAccount != account) return
        val saved =
            preferences
                .edit()
                .remove(CREATED)
                .remove(CREATED_NAME)
                .remove(PENDING_RESTRICTION)
                .remove(PENDING_ACTION)
                .remove(PENDING_PROFILE)
                .commit()
        check(saved) { "Could not remove first-run account" }
        createdAccount = null
        createdName = null
        directoryRestricted = false
        queue(null)
    }

    /**
     * An existing or newly activated profile ends install-only entry. Only the account that created the queued tap
     * can replay it, including when a cold start restores [account] before setup could finish.
     */
    fun complete(account: String? = null) {
        val keepQueuedTap = account != null && account == createdAccount
        val discardQueuedTap = !keepQueuedTap && (pendingAction != null || pendingProfile != null)
        if (!preferences.getBoolean(COMPLETE, false) || discardQueuedTap) {
            val edit =
                preferences
                    .edit()
                    .remove(NICKNAME)
                    .remove(STARTED)
                    .remove(PENDING_RESTRICTION)
            if (!keepQueuedTap) edit.remove(PENDING_ACTION).remove(PENDING_PROFILE)
            edit.putBoolean(COMPLETE, true).apply()
        }
        if (discardQueuedTap) queue(null)
        nickname = null
        directoryRestricted = false
        started = false
        failed = false
    }

    /**
     * Creates the identity, which publishes the nickname, and returns true, having ended first-run entry, when Chats
     * can open. A failure keeps the nickname and the queued tap for Retry.
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught") // Native failures stay retryable.
    suspend fun connect(
        restricted: Boolean = directoryRestricted,
        create: suspend (String) -> Unit,
    ): Boolean {
        val name = nickname ?: return false
        if (connecting) return false
        directoryRestricted = restricted
        connecting = true
        started = true
        failed = false
        return try {
            withContext(Dispatchers.IO) {
                val saved =
                    preferences
                        .edit()
                        .putBoolean(STARTED, true)
                        .putBoolean(PENDING_RESTRICTION, restricted)
                        .putString(PENDING_ACTION, pendingAction)
                        .putString(PENDING_PROFILE, pendingProfile)
                        .commit()
                check(saved) { "Could not save first-run setup" }
            }
            create(name)
            complete(createdAccount)
            true
        } catch (failure: Exception) {
            // Creation throws a cancellation when a newer selection supersedes it; only this job's own cancellation
            // propagates, so a superseded attempt still offers Retry.
            if (failure is CancellationException) currentCoroutineContext().ensureActive()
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
        const val PENDING_ACTION = "first_run_chats_pending_action"
        const val PENDING_PROFILE = "first_run_chats_pending_profile"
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

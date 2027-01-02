package dev.ipf.whitenoise.android.state

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotKitException
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.core.ProfileSanitizer
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import dev.ipf.whitenoise.android.ui.onboarding.SignUpProfileDraft
import dev.ipf.whitenoise.android.ui.onboarding.profileMetadata
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.util.Locale

/** The account and network calls [SignUpProfileDelivery] needs. */
internal interface SignUpProfileBackend {
    /** Whether [account] is still signed in on this device. */
    fun holds(account: AccountSummaryFfi): Boolean

    /**
     * Waits until the account's relays are set up; an expired wait throws the native retry error. [restart] first
     * restarts a setup that is still unfinished, because MDK stops trying after a while.
     */
    suspend fun awaitSetup(
        account: AccountSummaryFfi,
        restart: Boolean,
    )

    /** Uploads [photo] for [account] and returns where it is stored. */
    suspend fun upload(
        account: AccountSummaryFfi,
        photo: ImageUploadDraft,
    ): String

    /**
     * Passes [change] the profile of [account] as this device last saw it, or null when it isn't cached, and publishes
     * what it returns, whichever account is active. Null publishes nothing. No other profile change of the account
     * comes in between.
     */
    suspend fun updateProfile(
        account: AccountSummaryFfi,
        change: (UserProfileMetadataFfi?) -> UserProfileMetadataFfi?,
    )
}

/** What the chat list tells an account whose sign-up profile was not published. */
internal enum class SignUpProfileNotice {
    /** The photo or the text is still held here and can be sent again. */
    Retry,

    /** The app stopped before it was published, so it has to be added again in the profile. */
    Lost,
}

/**
 * Publishes what sign-up left over after its form closed (#5935): the photo, which needs an account to upload under,
 * and text that differs from the profile the account was created with. It first waits for the account's relay setup
 * and restarts a setup that stalled, also when nothing is left to publish. Work belongs to one account and goes on
 * when another one becomes active. The photo stays in memory only, and a saved marker tells the user when it was lost.
 */
internal class SignUpProfileDelivery(
    private val scope: CoroutineScope,
    private val preferences: SharedPreferences,
    private val backend: SignUpProfileBackend,
    private val formHoldsDraft: (String) -> Boolean = { false },
) {
    private class Submission(
        val account: AccountSummaryFfi,
        draft: SignUpProfileDraft,
        val initialProfile: UserProfileMetadataFfi,
    ) {
        var draft = draft
            private set
        var pictureUrl: String? = null

        /** Leaves only the text to publish, also when the photo is being uploaded right now. */
        fun dropPhoto() {
            draft = draft.copy(photo = null)
            pictureUrl = null
        }

        val unpublished get() = draft.photo != null || draft.profileMetadata(picture = null) != initialProfile
    }

    /** The submissions held by this process, true while one failed and waits for the user. */
    private val submissions = mutableStateMapOf<String, Pair<Submission, Boolean>>()

    // Bumped on every marker write so composables that read a notice are redrawn.
    private var revision by mutableIntStateOf(0)

    /** Takes over [draft] for the account that was created with [initialProfile]. */
    fun start(
        account: AccountSummaryFfi,
        draft: SignUpProfileDraft,
        initialProfile: UserProfileMetadataFfi,
    ) {
        val submission = Submission(account, draft, initialProfile)
        if (submission.unpublished) mark(account.accountIdHex, pending = true)
        launch(submission)
    }

    /** What to tell [accountIdHex], or null when its profile is published or still on its way. */
    fun notice(accountIdHex: String?): SignUpProfileNotice? {
        revision
        val held = accountIdHex?.let { submissions[key(it)] }
        return when {
            accountIdHex == null -> null
            held != null -> SignUpProfileNotice.Retry.takeIf { held.second }
            formHoldsDraft(accountIdHex) -> null
            preferences.getBoolean(key(accountIdHex), false) -> SignUpProfileNotice.Lost
            else -> null
        }
    }

    /** Sends a failed profile again; a photo that was already uploaded is not uploaded twice. */
    fun retry(accountIdHex: String) {
        val (submission, failed) = submissions[key(accountIdHex)] ?: return
        if (failed) launch(submission)
    }

    /** Gives up the sign-up photo of [accountIdHex], because the user chose or removed its photo since. */
    fun dropPhoto(accountIdHex: String) {
        val (submission, failed) = submissions[key(accountIdHex)] ?: return
        submission.dropPhoto()
        if (failed && !submission.unpublished) forget(accountIdHex)
    }

    /** Drops what is left for [accountIdHex], because the user is done with it or the account left this device. */
    fun forget(accountIdHex: String) {
        submissions.remove(key(accountIdHex))
        mark(accountIdHex, pending = false)
    }

    /** Starts delivering [submission], and keeps it as failed when something stays unpublished. */
    private fun launch(submission: Submission) {
        val key = key(submission.account.accountIdHex)
        submissions[key] = submission to false
        scope.launch {
            val delivered = deliver(submission)
            when {
                !owns(submission) -> Unit
                delivered || !submission.unpublished -> forget(submission.account.accountIdHex)
                else -> submissions[key] = submission to true
            }
        }
    }

    /** True once everything is published; every failure is the user's to retry. */
    @Suppress(
        "TooGenericExceptionCaught",
        "SuspendFunSwallowedCancellation", // Rethrows real cancellation; absorbs only a replaced runtime's.
    )
    private suspend fun deliver(submission: Submission): Boolean =
        try {
            awaitSetup(submission)
            if (owns(submission) && submission.unpublished) publish(submission)
            true
        } catch (interrupted: CancellationException) {
            // A replaced runtime cancels its own calls, not this job, so only that kind is left to retry.
            currentCoroutineContext().ensureActive()
            undelivered(interrupted)
        } catch (failure: Exception) {
            undelivered(failure)
        }

    /** Waits for relay setup. MDK stops after a few quick attempts, so each expired wait restarts it, ever later. */
    private suspend fun awaitSetup(submission: Submission) {
        val pauses = RESTART_PAUSES_MILLIS.iterator()
        var restart = false
        while (owns(submission)) {
            try {
                return backend.awaitSetup(submission.account, restart)
            } catch (_: MarmotKitException.AccountSetupRetryRequired) {
                delay(if (pauses.hasNext()) pauses.next() else RESTART_PAUSES_MILLIS.last())
                restart = true
            }
        }
    }

    /** Uploads the photo once, then adds what was submitted to the profile as it is now. */
    private suspend fun publish(submission: Submission) {
        val photo = submission.draft.photo
        if (photo != null && submission.pictureUrl == null) {
            submission.pictureUrl =
                checkNotNull(ProfileSanitizer.androidOwnedHttpsImageUrl(backend.upload(submission.account, photo))) {
                    "profile image upload returned an unsafe URL"
                }
        }
        if (!owns(submission)) return
        // The user can change the photo in the profile while this one uploads, and that choice is the newer one.
        if (submission.draft.photo == null) submission.pictureUrl = null
        backend.updateProfile(submission.account) { latest ->
            val submitted = submission.draft.profileMetadata(submission.pictureUrl)
            val current = latest ?: submission.initialProfile
            submitted.addedTo(current, submission.initialProfile).takeIf { owns(submission) && it != current }
        }
    }

    /** Whether [submission] is still the one held for an account that is still signed in. */
    private fun owns(submission: Submission): Boolean =
        submissions[key(submission.account.accountIdHex)]?.first === submission && backend.holds(submission.account)

    /** Remembers across restarts whether [accountIdHex] still has something to publish. */
    private fun mark(
        accountIdHex: String,
        pending: Boolean,
    ) {
        val editor = preferences.edit()
        if (pending) editor.putBoolean(key(accountIdHex), true) else editor.remove(key(accountIdHex))
        editor.apply()
        revision++
    }

    companion object {
        private val RESTART_PAUSES_MILLIS = listOf(0L, 60_000L, 5 * 60_000L, 15 * 60_000L)

        /** Add only the account-scoped marker to the selection write while the form still owns the draft. */
        fun recordUnpublished(
            edit: SharedPreferences.Editor,
            account: AccountSummaryFfi,
            draft: SignUpProfileDraft,
            initialProfile: UserProfileMetadataFfi?,
        ): Boolean {
            val submission = Submission(account, draft, initialProfile ?: draft.profileMetadata(picture = null))
            if (!submission.unpublished) return false
            edit.putBoolean(key(account.accountIdHex), true)
            return true
        }
    }
}

private const val KEY_PREFIX = "sign_up_profile_pending."

/** The preference key of [accountIdHex]. */
private fun key(accountIdHex: String) = KEY_PREFIX + accountIdHex.trim().lowercase(Locale.ROOT)

/** Notes why a delivery ended early, and returns false as its result. */
private fun undelivered(failure: Exception): Boolean {
    appStateDebug(failure) { "sign-up profile was not published: ${failure.javaClass.simpleName}" }
    return false
}

/**
 * The [current] profile with the submitted fields added. A field the user changed after signing up, so one that no
 * longer has its [initial] value, keeps the newer value.
 */
internal fun UserProfileMetadataFfi.addedTo(
    current: UserProfileMetadataFfi,
    initial: UserProfileMetadataFfi,
): UserProfileMetadataFfi {
    /** The submitted value of one field, unless the user changed that field since. */
    fun field(read: UserProfileMetadataFfi.() -> String?): String? {
        val changedSince = current.read().orEmpty() != initial.read().orEmpty()
        return if (changedSince) current.read() else read()
    }
    return current.copy(
        name = field { name },
        displayName = field { displayName },
        about = field { about },
        picture = field { picture },
    )
}

/** What sign-up still has to publish for the accounts on this device. */
internal val WhiteNoiseAppState.signUpProfileDelivery: SignUpProfileDelivery
    get() = profileSignUp.delivery

/**
 * Forgets what sign-up, profile and group edits and declines left for [accountIdHex] once it signs out or is wiped.
 * The key-backup stage stays on plain sign-out, since the key stays on this device (#6379).
 */
internal fun WhiteNoiseAppState.forgetAccountLeftovers(accountIdHex: String) {
    signUpProfileDelivery.forget(accountIdHex)
    profileSave.forget(accountIdHex)
    attachedChatList.pendingGroupEdits.forget(accountIdHex)
    attachedChatList.inviteDeclines.forget(accountIdHex)
}

/** Forgets a wiped account's leftovers, including the key-backup stage that only a wipe clears (#6379). */
internal fun WhiteNoiseAppState.forgetWipedAccountLeftovers(accountIdHex: String) {
    privateKeyReminders.forget(accountIdHex)
    forgetAccountLeftovers(accountIdHex)
}

package dev.ipf.whitenoise.android.ui.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import dev.ipf.marmotkit.MarmotInterface
import dev.ipf.marmotkit.UserProfileMetadataFfi
import dev.ipf.whitenoise.android.media.ImageUploadDraft
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A local profile draft; no identity or publication exists until Submit is accepted. */
internal data class SignUpProfileDraft(
    val name: String,
    val about: String,
    val photo: ImageUploadDraft? = null,
)

/** The runtime and account that must still own an operation before a native stage starts. */
internal data class SignUpOwner(
    val runtime: Int,
    val accountRef: String?,
    val selection: Long = 0,
    val native: MarmotInterface? = null,
) {
    /** Startup Retry can replace the native client without advancing the destructive-wipe generation. */
    fun sameRuntimeAs(other: SignUpOwner): Boolean = runtime == other.runtime && native === other.native

    /** Checks whether the captured account and selection still own the native operation. */
    fun sameSelectionAs(other: SignUpOwner): Boolean =
        sameRuntimeAs(other) &&
            accountRef == other.accountRef &&
            selection == other.selection
}

/** The form only creates the account; whatever is left to publish follows after it closed. */
internal enum class SignUpStage {
    Editing,
    Creating,
    CreateFailed,
    OwnerChanged,
    Complete,
    ;

    val busy: Boolean get() = this == Creating
}

/**
 * Process-owned account creation behind the sign-up form. The form ends as soon as the new account is active, and
 * [finish] takes the submitted profile, whose photo is published in the background. Native identity creation is not
 * rolled back, and a retry never creates a second account.
 */
internal class SignUpController(
    private val scope: CoroutineScope,
    private val currentOwner: () -> SignUpOwner,
    private val ownerAvailable: () -> Boolean,
    private val create: suspend (SignUpOwner, UserProfileMetadataFfi) -> AccountSummaryFfi,
    private val hasPendingIdentityReceipt: (SignUpOwner) -> Boolean,
    private val qualify: suspend (AccountSummaryFfi) -> Unit,
    private val accept: suspend (AccountSummaryFfi, SignUpOwner) -> Boolean,
    private val finish: (AccountSummaryFfi, SignUpOwner, SignUpProfileDraft) -> Boolean,
) {
    var stage by mutableStateOf(SignUpStage.Editing)
        private set
    var draft by mutableStateOf<SignUpProfileDraft?>(null)
        private set
    var acceptedIdentity by mutableStateOf<AccountSummaryFfi?>(null)
        private set
    private var presentationRetired by mutableStateOf(false)
    private val openingOwner = currentOwner()
    private var owner: SignUpOwner? = null

    /** The owned form stays routable even when completed bootstrap restores the app phase to Ready. */
    fun canPresent(): Boolean {
        val retired = presentationRetired || stage == SignUpStage.Complete || stage == SignUpStage.OwnerChanged
        if (retired || !ownerAvailable()) {
            return false
        }
        val captured = owner ?: openingOwner
        val expected = acceptedIdentity?.let { captured.copy(accountRef = it.label) } ?: captured
        val current = currentOwner()
        return if (acceptedIdentity == null) {
            current.sameSelectionAs(expected)
        } else {
            current.sameRuntimeAs(expected) && current.accountRef == expected.accountRef
        }
    }

    /** Keeps non-secret form state through view recreation without creating or publishing anything. */
    fun stageDraft(value: SignUpProfileDraft) {
        if (canPresent() && acceptedIdentity == null && !stage.busy) draft = value
    }

    /** Accept a fresh form only before native identity acceptance; rapid second taps see busy immediately. */
    fun submit(value: SignUpProfileDraft) {
        if (stage != SignUpStage.Editing && stage != SignUpStage.CreateFailed) return
        // An old captured callback cannot adopt another account or revive a discarded route.
        if (!canPresent()) return
        check(acceptedIdentity == null)
        owner = currentOwner()
        draft = value.copy(photo = value.photo?.let { it.copy(plaintext = it.plaintext.copyOf()) })
        stage = SignUpStage.Creating
        scope.launch { advance() }
    }

    /** Hide a stale form across startup Retry without cancelling the account's accepted profile delivery. */
    fun retirePresentation() {
        presentationRetired = true
    }

    /** Back before accepted creation discards only the local draft and never issues a native command. */
    fun discardUnsubmitted(): Boolean {
        if (stage.busy || acceptedIdentity != null || hasPendingIdentityReceipt(owner ?: openingOwner)) return false
        retirePresentation()
        draft = null
        owner = null
        stage = SignUpStage.Editing
        return true
    }

    /**
     * Check the live owner after creation suspended; another account is never activated.
     */
    private fun ownsAcceptedIdentity(): Boolean {
        val expected = owner?.let { captured -> acceptedIdentity?.let { captured.copy(accountRef = it.label) } }
        val current = currentOwner()
        return expected != null &&
            ownerAvailable() &&
            current.sameRuntimeAs(expected) &&
            current.accountRef == expected.accountRef
    }

    /** Creates and activates the account, then ends the form; a failure keeps the draft for another attempt. */
    private suspend fun advance() {
        try {
            if (ensureAcceptedIdentity() && ownsAcceptedIdentity()) {
                complete()
            } else {
                stage = SignUpStage.OwnerChanged
            }
        } catch (cancelled: CancellationException) {
            // Interrupted native transactions must never automatically repeat after runtime shutdown.
            stage = SignUpStage.OwnerChanged
            throw cancelled
        } catch (_: Exception) {
            stage = if (acceptedIdentity == null) SignUpStage.CreateFailed else SignUpStage.OwnerChanged
        }
    }

    /** Retains native creation before fallible policy qualification, then activates only a qualified receipt. */
    private suspend fun ensureAcceptedIdentity(): Boolean {
        if (acceptedIdentity != null) return true
        val captured = checkNotNull(owner)
        return if (ownerAvailable() && currentOwner().sameSelectionAs(captured)) {
            // The photo needs an account to upload under, so only the text fields go first.
            val created = create(captured, checkNotNull(draft).profileMetadata(picture = null))
            qualify(created)
            acceptedIdentity = created
            accept(created, captured)
        } else {
            false
        }
    }

    /** Only a still-owned native account can become Chats-ready; never manufacture readiness from form values. */
    private fun complete() {
        val succeeded = finish(checkNotNull(acceptedIdentity), checkNotNull(owner), checkNotNull(draft))
        stage = if (succeeded) SignUpStage.Complete else SignUpStage.OwnerChanged
        if (succeeded) draft = null
    }
}

/** The submitted form as public profile metadata; blank fields stay unset. */
internal fun SignUpProfileDraft.profileMetadata(picture: String?) =
    UserProfileMetadataFfi(
        name = name.trim().ifBlank { null },
        displayName = name.trim().ifBlank { null },
        about = about.trim().ifBlank { null },
        picture = picture,
        banner = null,
        nip05 = null,
        lud16 = null,
    )

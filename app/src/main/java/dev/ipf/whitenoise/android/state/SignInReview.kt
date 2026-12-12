package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.CompromiseWarningItemFfi
import dev.ipf.marmotkit.MarmotEventFfi
import dev.ipf.marmotkit.SignInResponseFfi
import dev.ipf.marmotkit.UnrecognizedSignInFfi
import dev.ipf.marmotkit.UnrecognizedSignInStateFfi
import kotlinx.coroutines.sync.withLock

/** MDK's sign-in review reads and answers for one runtime, so tests can stand in for the native library. */
internal interface SignInReviewNative {
    suspend fun unrecognizedSignIns(accountRef: String): List<UnrecognizedSignInFfi>

    suspend fun checkSignIns(accountRef: String): List<UnrecognizedSignInFfi>

    suspend fun answerSignIn(
        accountRef: String,
        slotIdHex: String,
        response: SignInResponseFfi,
    )

    suspend fun compromiseWarning(accountRef: String): List<CompromiseWarningItemFfi>

    suspend fun dismissCompromiseWarning(accountRef: String)

    suspend fun startedFresh(accountRef: String): Boolean

    suspend fun startFresh(accountRef: String)
}

/** The sign-ins as last read; [checkFailed] marks a relay check that reached no relay. */
internal data class SignInListState(
    val signIns: List<UnrecognizedSignInFfi> = emptyList(),
    val loaded: Boolean = false,
    val checking: Boolean = false,
    val checkFailed: Boolean = false,
)

/** A review action the user started. */
internal enum class SignInReviewAction {
    Check,
    Answer,
    DismissWarning,
    StartFresh,
}

/** A review action that failed, kept until the screen has shown it once. */
internal data class SignInReviewFailure(
    val action: SignInReviewAction,
    val cause: Throwable,
)

/**
 * Mirrors one account's unrecognized sign-ins and compromise warning from MDK and sends the user's
 * answers. Late results after [retire] or an ownership change are dropped.
 */
@Stable
internal class SignInReviewController(
    accountRef: String,
    private val native: SignInReviewNative,
    owns: () -> Boolean = { true },
    private val keepMine: (slotIdHex: String) -> Unit = {},
) : RetirableAccountOwner<SignInReviewAction, SignInReviewFailure>(accountRef, owns) {
    var list by mutableStateOf(SignInListState())
        private set

    var warning by mutableStateOf<List<CompromiseWarningItemFfi>>(emptyList())
        private set

    var startedFresh by mutableStateOf(false)
        private set

    /** How many relay checks have published a list, so an older local read never overwrites one. */
    private var checks = 0L

    override fun mapFailure(
        action: SignInReviewAction,
        error: Throwable,
    ): SignInReviewFailure = SignInReviewFailure(action, error)

    /** Re-reads the list, warning and started-fresh flag locally; a failed read keeps what is shown. */
    override suspend fun refresh() {
        reads.withLock {
            val checksBefore = checks
            val signIns = read { native.unrecognizedSignIns(accountRef) }
            val items = read { native.compromiseWarning(accountRef) }
            val fresh = read { native.startedFresh(accountRef) }
            if (!current) return
            if (signIns != null && checks == checksBefore) list = list.copy(signIns = signIns, loaded = true)
            if (items != null) warning = items
            if (fresh != null) startedFresh = fresh
        }
    }

    /** Re-reads when MDK reports a change that concerns this account's sign-ins, warning or roster. */
    suspend fun onEvent(event: MarmotEventFfi) {
        val mine =
            when (event) {
                is MarmotEventFfi.UnrecognizedSignInsChanged -> event.accountLabel == accountRef
                is MarmotEventFfi.CompromiseWarningChanged -> event.accountLabel == accountRef
                is MarmotEventFfi.LinkedDevicesChanged -> event.accountLabel == accountRef
                else -> false
            }
        if (mine) refresh()
    }

    /** Checks relays now; a failed check keeps the existing list and sets [SignInListState.checkFailed]. */
    suspend fun check() {
        runExclusive(SignInReviewAction.Check) {
            list = list.copy(checking = true)
            val checked = read { native.checkSignIns(accountRef) }
            if (current) {
                list =
                    if (checked == null) {
                        list.copy(checking = false, checkFailed = true)
                    } else {
                        checks++
                        SignInListState(signIns = checked, loaded = true)
                    }
            }
        }
    }

    suspend fun answer(
        slotIdHex: String,
        response: SignInResponseFfi,
    ) = act(SignInReviewAction.Answer) { native.answerSignIn(accountRef, slotIdHex, response) }

    /** Answers Mine, don't link: sets aside a PROMPT sign-in in MDK (Not now), then remembers it locally. */
    suspend fun markMine(signIn: UnrecognizedSignInFfi) =
        act(SignInReviewAction.Answer) {
            if (signIn.state == UnrecognizedSignInStateFfi.PROMPT) {
                native.answerSignIn(accountRef, signIn.slotIdHex, SignInResponseFfi.NOT_NOW)
            }
            keepMine(signIn.slotIdHex)
        }

    suspend fun dismissWarning() {
        act(SignInReviewAction.DismissWarning) { native.dismissCompromiseWarning(accountRef) }
    }

    suspend fun startFresh() = act(SignInReviewAction.StartFresh) { native.startFresh(accountRef) }
}

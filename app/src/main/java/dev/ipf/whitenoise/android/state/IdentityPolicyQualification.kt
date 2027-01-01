package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.ipf.marmotkit.AccountSummaryFfi
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Retains one successful native creation until its policy is qualified and Android activation accepts it. */
internal class IdentityPolicyQualification {
    private val lock = Mutex()
    private var receipt by mutableStateOf<AccountSummaryFfi?>(null)

    /** Retry reuses this account and cannot apply a different creation draft. */
    val awaitingAcceptance: Boolean get() = receipt != null

    /** Retries qualification for the same receipt; a policy failure can never trigger a second creation. */
    suspend fun createQualifyAndAccept(
        create: suspend () -> AccountSummaryFfi,
        qualify: suspend (AccountSummaryFfi) -> Unit,
        accept: suspend (AccountSummaryFfi) -> Unit,
    ): AccountSummaryFfi =
        lock.withLock {
            val account = receipt ?: create().also { receipt = it }
            qualify(account)
            accept(account)
            receipt = null
            account
        }
}

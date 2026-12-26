package dev.ipf.whitenoise.android.state

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import dev.ipf.marmotkit.AccountDevicesReadinessFfi
import dev.ipf.marmotkit.AppGroupMemberRecordFfi
import dev.ipf.marmotkit.GroupManagementStateFfi
import dev.ipf.whitenoise.android.core.linkedDevicesAvailable
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** The most time a speculative answer may occupy the serial reader before a visible screen can read. */
private const val READ_AHEAD_TIMEOUT_MILLIS = 1_500L

/** The maximum time a visible visit can hold the serial reader before it offers Retry or serves a newer visit. */
private const val VISIBLE_READ_TIMEOUT_MILLIS = 5_000L

/** The account, group, runtime and role a readiness answer was given to. Another owner never sees that answer. */
internal data class AccountDevicesReadOwner(
    val account: String,
    val group: String,
    val runtime: Int,
    val isAdmin: Boolean,
)

/** What MDK's advisory answer depends on here: it is read again whenever any part of this changes. */
internal data class AccountDevicesReadRevision(
    val owner: AccountDevicesReadOwner,
    val groupRevision: Long,
    val management: GroupManagementStateFfi?,
    val members: List<AppGroupMemberRecordFfi>,
    val membersVerified: Boolean,
    val mutation: Any,
)

/** MDK's readiness answer with the group state it was read for. */
internal class AccountDevicesAnswer(
    val readiness: AccountDevicesReadinessFfi,
    val revision: AccountDevicesReadRevision,
    /** The Group Info visit that asked for the read, so an earlier read never counts for a later visit. */
    val visit: Int = 0,
)

/** One wanted read. A later visit asks again even while an earlier read for the same group state is running. */
private data class AccountDevicesRequest(
    val revision: AccountDevicesReadRevision,
    val visit: Int,
)

/**
 * Keeps this conversation's linked-device readiness while its screens open and close, so reopening Members shows the
 * last known status at once and joins a read that is still running.
 */
internal class ConversationAccountDevices(
    private val controller: ConversationController,
) {
    private var settled by mutableStateOf<AccountDevicesAnswer?>(null)
    private val requested = MutableStateFlow<AccountDevicesRequest?>(null)
    private var reader: Job? = null
    private var readAheadStarted = false
    private var visit = 0
    private var failed by mutableStateOf<AccountDevicesRequest?>(null)

    /** Identifies the answer the visible screen needs now, or null while this conversation may not read one. */
    val revision: AccountDevicesReadRevision?
        get() {
            val account = controller.conversationAccountRef ?: return null
            val group = controller.group.groupIdHex
            val canRead =
                controller.isSelfMember &&
                    controller.ownsAccountDevicesRead() &&
                    controller.acceptsConversationActionOwner(account, group)
            if (!canRead) return null
            return AccountDevicesReadRevision(
                owner =
                    AccountDevicesReadOwner(
                        account,
                        group,
                        controller.conversationRuntimeGeneration,
                        controller.isSelfAdmin,
                    ),
                groupRevision = controller.accountDevicesGroupRevision,
                management = controller.managementState,
                members = controller.members,
                membersVerified = controller.membersVerified,
                mutation =
                    Triple(
                        controller.mutationInFlight,
                        controller.mutationPresentation.settledActions,
                        controller.lastMutationError,
                    ),
            )
        }

    /** The last answer given to the present owner, for display while a newer read is still running. */
    val lastAnswer: AccountDevicesAnswer? get() = settled?.takeIf { it.revision.owner == revision?.owner }

    /** The answer for the group as it is now. Only this one may offer turning on linked devices. */
    val currentReadiness: AccountDevicesReadinessFfi? get() = settled?.takeIf { it.revision == revision }?.readiness

    /** Starts a new Group Info visit. It may show what is already known, or still being read, but not act on it. */
    fun openVisit(): Int {
        visit++
        return visit
    }

    /** Whether [currentReadiness] comes from a read this visit asked for. Only then may it turn on linked devices. */
    val confirmedForVisit: Boolean
        get() = settled?.let { it.visit == visit && it.revision == revision } == true

    /** Whether the newest read for the group as it is now failed, leaving nothing this visit may act on. */
    val freshReadFailed: Boolean
        get() = failed?.let { it.revision == revision && it.visit == visit } == true && !confirmedForVisit

    /** Asks for a fresh answer to [wanted]. A read this visit already asked for is reused. */
    fun request(wanted: AccountDevicesReadRevision) = request(AccountDevicesRequest(wanted, visit))

    /** Keeps one serial reader for both screen visits and speculative requests. */
    private fun request(request: AccountDevicesRequest) {
        failed = null
        requested.value = request
        if (reader == null) reader = controller.controllerScope.launch { serveRequests() }
    }

    /**
     * Reads the answer once per opened group chat, as soon as its members are known, so Group Info shows linked
     * devices on its first frame. Later calls do nothing, and a screen that asked first makes this read needless.
     */
    fun readAhead() {
        if (readAheadStarted || !linkedDevicesAvailable()) return
        readAheadStarted = true
        controller.controllerScope.launch {
            val wanted = snapshotFlow { revision?.takeIf { it.membersVerified } }.filterNotNull().first()
            if (!controller.isDm && settled == null && requested.value == null) {
                request(AccountDevicesRequest(wanted, visit = 0))
            }
        }
    }

    /** Reads one request at a time. A change of owner clears the answer and cancels the old owner's read. */
    private suspend fun serveRequests() {
        snapshotFlow { revision?.owner }.collectLatest { owner ->
            settled = settled?.takeIf { it.revision.owner == owner }
            requested.collect { request ->
                val wanted = request?.revision
                if (wanted == null || wanted.owner != owner) return@collect
                val timeout = if (request.visit == 0) READ_AHEAD_TIMEOUT_MILLIS else VISIBLE_READ_TIMEOUT_MILLIS
                val readiness = withTimeoutOrNull(timeout) { controller.readAccountDevicesReadiness() }
                // A failed read keeps the last answer and is remembered, so the screen can offer to read again.
                if (revision?.owner == owner) {
                    if (readiness != null) {
                        settled = AccountDevicesAnswer(readiness, wanted, request.visit)
                    } else if (request.visit != 0 && request.visit == visit) {
                        failed = request
                    }
                }
                // Finished: the next visit reads again, even when this group state has not changed.
                requested.compareAndSet(request, null)
            }
        }
    }
}

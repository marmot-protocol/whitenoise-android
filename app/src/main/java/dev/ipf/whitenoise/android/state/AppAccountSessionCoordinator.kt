package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Caller intent for one account selection; the coordinator supplies its lifetime token. */
internal data class AccountSessionActivationRequest(
    val label: String,
    val deferUnreadRefresh: Boolean = false,
    val shouldActivate: () -> Boolean = { true },
    val preloadPolicy: AccountSwitchPreloadPolicy = AccountSwitchPreloadPolicy.FULL_LOCAL_SNAPSHOT,
    val onWipeCleanupBlocked: ((Long) -> Unit)? = null,
    val onSetupUnavailable: ((Long) -> Unit)? = null,
    val openPendingSetup: Boolean = true,
    val publication: AccountSessionPublication? = null,
    val onStoredStartupRefused: ((Long) -> Unit)? = null,
)

/** Optional validation of a local projection before and during the final account publication. */
internal interface AccountSessionPublication {
    /** Refreshes any required inventory outside the account lifetime gate and validates the target. */
    suspend fun prepare(generation: Long): Boolean

    /** Whether publication can proceed without doing an inventory refresh outside the gate. */
    fun ready(): Boolean

    /** Whether the current inventory still allows this target to publish. */
    fun canPublish(generation: Long): Boolean
}

/** Receipt of the exact selection that reached local-ready, retained across any later enrichment waits. */
internal data class AccountSessionActivationReceipt(
    val label: String,
    val generation: Long,
    val runtimeGeneration: Int,
)

/** Short-lived authoritative projection prepared for the existing one-shot handoff, never a second store. */
internal data class PreparedAccountSessionActivation(
    val runtimeGeneration: Int,
    val profilePresentation: StartupSelfProfilePresentation,
    val snapshot: AccountSwitchLocalSnapshot?,
)

/** Android/native adapters; ordering, cancellation and late-result admission belong to the coordinator. */
internal interface AppAccountSessionActivation {
    val activeAccount: String?

    /** Restores sign-in inside the lifetime gate and captures its runtime, without publishing an account. */
    suspend fun prepare(
        request: AccountSessionActivationRequest,
        generation: Long,
        switchingAccounts: Boolean,
    ): PreparedAccountSessionActivation?

    /**
     * Reads the selection's local projection after the lifetime gate is released, so a slow superseded read
     * cannot delay a newer selection — publication revalidates the selection and runtime afterwards.
     */
    suspend fun loadLocalProjection(
        request: AccountSessionActivationRequest,
        generation: Long,
        switchingAccounts: Boolean,
        restored: PreparedAccountSessionActivation,
    ): PreparedAccountSessionActivation = restored

    /** Rejects deleted/signed-out identities and replacement runtimes at the publication boundary. */
    fun canPublish(
        label: String,
        runtime: Int,
    ): Boolean

    /**
     * Triggers hiding old platform share targets before the target account becomes visible.
     * Production dispatches the platform ShortcutManager IPC asynchronously on a generation-fenced
     * background IO coroutine so `publish()` never stalls awaiting Binder IPC.
     */
    suspend fun hidePreviousAccountShortcuts()

    /** Retires the previous profile's linking UI and any locally started, unconfirmed link. */
    suspend fun cancelOutgoingDeviceLink(label: String)

    /** Publishes seeds, preferences and the active account in one non-suspending state transaction. */
    fun publish(
        label: String,
        generation: Long,
        switchingAccounts: Boolean,
        prepared: PreparedAccountSessionActivation,
    )

    /** Warms the current account's self profile without delaying its local-ready callback. */
    suspend fun warmAccountProfile(label: String)

    /** Applies the existing native privacy configuration after local-ready. */
    suspend fun configurePrivacy()

    /** Reads current account notification settings after local-ready. */
    suspend fun refreshNotificationSettings()

    /** Reconciles existing platform delivery services only for a still-current activation. */
    suspend fun reconcileNotificationDelivery(includeBackgroundAccountModes: Boolean)

    /** Supplies current foreground state at service admission. */
    fun isInForeground(): Boolean
}

/** Captures controller handles before their suspending drain so recomposition cannot replace them. */
internal data class AccountSessionTeardown(
    val restartNotifications: Boolean,
    val invalidateActiveSession: () -> Unit,
    val closeControllers: suspend () -> Unit,
)

/**
 * Tracks accounts currently undergoing sign-out or destructive wipe on one app-state instance,
 * plus whole-device erase-all runs, using reference counts so nested or overlapping brackets
 * always clear on completion or error without suppressing unrelated accounts.
 */
internal class AccountTeardownSuppression {
    private data class Teardowns(
        val byAccount: Map<String, Int> = emptyMap(),
        val everyAccount: Int = 0,
    ) {
        fun covers(accountRef: String): Boolean = everyAccount > 0 || accountRef in byAccount
    }

    private val running = MutableStateFlow(Teardowns())

    /** Marks [accountRef] as tearing down for the duration of [block], always clearing on exit. */
    suspend fun <T> suppressing(
        accountRef: String,
        block: suspend () -> T,
    ): T {
        running.update { it.copy(byAccount = it.byAccount + (accountRef to (it.byAccount[accountRef] ?: 0) + 1)) }
        return try {
            block()
        } finally {
            running.update {
                val remaining = (it.byAccount[accountRef] ?: 1) - 1
                val others = it.byAccount - accountRef
                it.copy(byAccount = if (remaining > 0) others + (accountRef to remaining) else others)
            }
        }
    }

    /** Marks every account as tearing down during a full device erase, always clearing on exit. */
    suspend fun <T> suppressingAll(block: suspend () -> T): T {
        running.update { it.copy(everyAccount = it.everyAccount + 1) }
        return try {
            block()
        } finally {
            running.update { it.copy(everyAccount = (it.everyAccount - 1).coerceAtLeast(0)) }
        }
    }

    /** True while [accountRef] or every account on this runtime has an active teardown bracket. */
    fun isSuppressed(accountRef: String): Boolean = running.value.covers(accountRef)

    /** Returns once no teardown bracket covers [accountRef], whether that teardown finished or failed. */
    suspend fun awaitEnded(accountRef: String) {
        running.first { !it.covers(accountRef) }
    }
}

/**
 * Owns Android account-session ordering. Bootstrap attempts dispatch through [stateDispatcher].
 * Activation, identity publication and teardown inherit the facade caller's state
 * confinement and cancellation context, including its continuation dispatcher. Native startup, one-shot
 * projection handoff and listener cleanup reuse their shipped owners without competing runtime lifetimes.
 */
internal class AppAccountSessionCoordinator(
    private val mutationScope: CoroutineScope,
    private val stateDispatcher: CoroutineDispatcher,
    private val listenerTeardown: () -> AppRuntimeListenerTeardownOwner,
    private val activation: AppAccountSessionActivation,
    /** One selection receipt authority, also consumed by the facade's native projection adapters. */
    val handoff: AccountSwitchLocalSnapshotHandoff = AccountSwitchLocalSnapshotHandoff(),
) {
    private val lifetime = Mutex()
    private val activationWork = ActivationWork()

    /** Serializes native lifetime mutations; callers use owned helpers instead of recursive acquisition. */
    suspend fun <T> withLifetime(block: suspend () -> T): T = lifetime.withLock { block() }

    val bootstrapAttempts = BootstrapAttemptCoordinator()

    /** Outdates work begun for an account's copy once that copy is removed from this device. */
    val copyLifetimes = AccountCopyLifetimes()

    /** Outdates member changes confirmed for an account once it signs out or its copy is removed. */
    val memberChangeLifetimes = AccountCopyLifetimes()

    /** Scopes teardown retry suppression to the departing account(s) without affecting other accounts. */
    val teardownSuppression = AccountTeardownSuppression()

    /** UI cancellation only abandons the wait; the existing mutation scope retains the single bootstrap. */
    suspend fun bootstrapAttempt(start: suspend () -> Unit): Deferred<Unit> =
        withContext(stateDispatcher) {
            bootstrapAttempts.currentOrStart { mutationScope.async { start() } }
        }

    /** Return the generation that published the identity, even when link cleanup outlives this selection. */
    suspend fun publishCreatedIdentity(
        label: String,
        publish: suspend () -> Unit,
    ): Long {
        val generation = handoff.beginRequest(label)
        try {
            withLifetime {
                if (!handoff.isCurrent(generation)) {
                    throw kotlinx.coroutines.CancellationException("Identity publication superseded")
                }
                val previous = activation.activeAccount
                if (previous != null && previous != label) {
                    activation.hidePreviousAccountShortcuts()
                    if (!handoff.isCurrent(generation)) {
                        throw kotlinx.coroutines.CancellationException("Identity publication superseded")
                    }
                }
                publish()
                activation.cancelReplacedLink(previous, label)
            }
            return generation
        } finally {
            handoff.finishRequest(generation)
        }
    }

    /** Retiring selections is part of admitted cleanup, not proof that native sign-out completed. */
    fun retireSelectionsForSignOut(): Long = handoff.beginRequest()

    /** Startup deactivation cannot publish after a later explicit selection wins its lifetime. */
    suspend fun publishSignedOutIdentity(publish: () -> Unit): Boolean {
        val generation = handoff.beginRequest()
        return try {
            withLifetime {
                if (!handoff.isCurrent(generation)) {
                    false
                } else {
                    publish()
                    true
                }
            }
        } finally {
            handoff.finishRequest(generation)
        }
    }

    /** Imported-account UI completion must still belong to the activation after its extra settings read. */
    suspend fun finishImportedIdentity(
        receipt: AccountSessionActivationReceipt,
        refreshSettings: suspend () -> Unit,
        publishReady: () -> Unit,
        warmProfile: suspend () -> Unit,
    ) {
        val isCurrent = {
            handoff.isCurrent(receipt.generation) &&
                activation.activeAccount == receipt.label &&
                activation.canPublish(receipt.label, receipt.runtimeGeneration)
        }
        if (isCurrent()) {
            refreshSettings()
            if (isCurrent()) {
                publishReady()
                warmProfile()
            }
        }
    }

    /** Publishes a latest-wins selection, then admits every deferred refresh against the same runtime. */
    suspend fun activate(
        request: AccountSessionActivationRequest,
        awaitPostActivationWork: suspend () -> Unit = {},
        onActivated: () -> Unit = {},
        beforePrepare: suspend (Long) -> Boolean = { true },
        expectedGeneration: Long? = null,
    ): AccountSessionActivationReceipt? {
        val generation =
            if (expectedGeneration == null) {
                handoff.beginRequest(request.label)
            } else {
                handoff.beginRequestIfCurrent(expectedGeneration, request.label) ?: return null
            }
        return try {
            // Routing may close/join setup commands; keep its original request identity outside the gate.
            if (!beforePrepare(generation)) {
                null
            } else {
                activationWork.activateCurrentRequest(request, generation, awaitPostActivationWork, onActivated)
            }
        } finally {
            handoff.finishRequest(generation)
        }
    }

    /** A newer explicit request wins without being invalidated by automatic logout succession. */
    suspend fun activateAfterSignOutIfCurrent(
        signOutGeneration: Long,
        request: AccountSessionActivationRequest,
        beforePrepare: suspend (Long) -> Boolean = { true },
        onActivated: () -> Unit = {},
        ownerIsCurrent: () -> Boolean,
    ): AccountSessionActivationReceipt? {
        val generation =
            withLifetime {
                if (activation.activeAccount != null || !ownerIsCurrent()) return@withLifetime null
                handoff.beginRequestIfCurrent(signOutGeneration, request.label)
            } ?: return null
        return try {
            if (!beforePrepare(generation)) {
                null
            } else {
                activationWork
                    .commitCurrentRequest(
                        request.copy(shouldActivate = { ownerIsCurrent() && request.shouldActivate() }),
                        generation,
                        {
                            if (handoff.isCurrent(generation) &&
                                activation.activeAccount == request.label &&
                                ownerIsCurrent()
                            ) {
                                onActivated()
                            }
                        },
                    )?.let { committed ->
                        AccountSessionActivationReceipt(request.label, generation, committed.first.runtimeGeneration)
                    }
            }
        } finally {
            handoff.finishRequest(generation)
        }
    }

    /** Optional successor enrichment stays in the original cancellable caller after owned bookkeeping finishes. */
    suspend fun refreshAfterSignOut(receipt: AccountSessionActivationReceipt) {
        activationWork.refreshActivatedAccount(
            AccountSessionActivationRequest(receipt.label),
            receipt.generation,
            receipt.runtimeGeneration,
            switching = true,
        )
    }

    /** Fences the runtime, drains captured controllers, then joins the existing listener owner. */
    suspend fun prepareForAccountTeardown(capture: suspend () -> AccountSessionTeardown): Boolean {
        // Invalidate suspended selections before setup cancellation can suspend inside capture.
        handoff.beginRequest()
        val teardown = capture()
        teardown.invalidateActiveSession()
        teardown.closeControllers()
        stopListenersForAccountTeardown()
        return teardown.restartNotifications
    }

    /** Delegates to the shipped owner, including native subscription close and recovery-job joins. */
    suspend fun stopListenersForAccountTeardown() = listenerTeardown().stopForAccountTeardown()

    private inner class ActivationWork {
        /** Rechecks after shortcut I/O and keeps publication atomic before the caller's frame barrier. */
        @Suppress("ReturnCount") // Preparation failure and each post-suspension fence reject without publication.
        suspend fun activateCurrentRequest(
            request: AccountSessionActivationRequest,
            generation: Long,
            awaitPostActivationWork: suspend () -> Unit,
            onActivated: () -> Unit,
        ): AccountSessionActivationReceipt? {
            val committed = commitCurrentRequest(request, generation, onActivated) ?: return null
            val (prepared, switching) = committed
            awaitPostActivationWork()
            refreshActivatedAccount(request, generation, prepared.runtimeGeneration, switching)
            return AccountSessionActivationReceipt(request.label, generation, prepared.runtimeGeneration)
        }

        /**
         * Owns native restoration and synchronous publication, without optional enrichment. Each holds the lifetime
         * gate, while the local projection read between them does not — a superseded slow read cannot hold the
         * gate a newer selection needs, and publication revalidates the selection afterwards.
         */
        suspend fun commitCurrentRequest(
            request: AccountSessionActivationRequest,
            generation: Long,
            onActivated: () -> Unit,
        ): Pair<PreparedAccountSessionActivation, Boolean>? {
            val (restored, switching) = withLifetime { restoreIfCurrent(request, generation) } ?: return null
            val prepared = activation.loadLocalProjection(request, generation, switching, restored)
            var committed: Pair<PreparedAccountSessionActivation, Boolean>? = null
            do {
                // A superseded projection stands down instead of waiting behind a newer owner's cleanup.
                val preparedForPublication =
                    handoff.isCurrent(generation) && request.publication?.prepare(generation) != false
                if (!preparedForPublication || !handoff.isCurrent(generation) || !request.shouldActivate()) break
                committed = withLifetime { publishIfCurrent(request, generation, switching, prepared, onActivated) }
                // If validation became necessary inside the gate, prepare it and reuse the projection.
            } while (committed == null && request.publication?.ready() == false)
            return committed
        }

        /** Restores a still-current selection inside the gate and records whether it replaces the active account. */
        private suspend fun restoreIfCurrent(
            request: AccountSessionActivationRequest,
            generation: Long,
        ): Pair<PreparedAccountSessionActivation, Boolean>? {
            if (!request.shouldActivate() || !handoff.isCurrent(generation)) return null
            val switching = request.label != activation.activeAccount
            return activation.prepare(request, generation, switching)?.let { it to switching }
        }

        /** Rechecks after the projection read and shortcut I/O, keeping publication atomic inside the gate. */
        private suspend fun publishIfCurrent(
            request: AccountSessionActivationRequest,
            generation: Long,
            switching: Boolean,
            prepared: PreparedAccountSessionActivation,
            onActivated: () -> Unit,
        ): Pair<PreparedAccountSessionActivation, Boolean>? {
            val allowed = {
                handoff.isCurrent(generation) &&
                    request.publication?.ready() != false &&
                    request.publication?.canPublish(generation) != false &&
                    request.shouldActivate() &&
                    activation.canPublish(request.label, prepared.runtimeGeneration)
            }
            if (!allowed()) return null
            if (switching) activation.hidePreviousAccountShortcuts()
            return if (allowed()) {
                val previous = activation.activeAccount
                activation.publish(request.label, generation, switching, prepared)
                // The synchronous local-ready projection belongs to this same accepted publication.
                onActivated()
                handoff.markLandingPublished(generation)
                activation.cancelReplacedLink(previous, request.label)
                prepared to switching
            } else {
                null
            }
        }

        /** Each suspension can replace the account/runtime, so later effects must revalidate ownership. */
        @Suppress("ReturnCount") // Every suspending adapter is a separate stale-owner admission boundary.
        suspend fun refreshActivatedAccount(
            request: AccountSessionActivationRequest,
            generation: Long,
            runtimeGeneration: Int,
            switching: Boolean,
        ) {
            val isCurrent = {
                activation.canPublish(request.label, runtimeGeneration) &&
                    activation.activeAccount == request.label &&
                    handoff.isCurrent(generation)
            }
            if (!isCurrent()) return
            activation.warmAccountProfile(request.label)
            if (!isCurrent()) return
            activation.configurePrivacy()
            if (!isCurrent()) return
            activation.refreshNotificationSettings()
            if (!isCurrent()) return
            val startup = request.preloadPolicy == AccountSwitchPreloadPolicy.STARTUP_RESTORATION
            if (startup && !activation.isInForeground()) return
            activation.reconcileNotificationDelivery(includeBackgroundAccountModes = switching && !startup)
        }
    }
}

/** Finish retiring the previous profile under the lifetime lock even if the account picker closes. */
private suspend fun AppAccountSessionActivation.cancelReplacedLink(
    previous: String?,
    current: String,
) {
    if (previous != null && previous != current) withContext(NonCancellable) { cancelOutgoingDeviceLink(previous) }
}

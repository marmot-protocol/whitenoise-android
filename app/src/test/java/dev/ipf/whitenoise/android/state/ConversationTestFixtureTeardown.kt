package dev.ipf.whitenoise.android.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.job
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.withContext

/** Keeps fixture-owned IO continuations from dispatching after a test replaces Main. */
internal suspend fun clearAndAwaitConversationTestFixture(vararg controllers: ConversationController) {
    val controllerJobs =
        controllers
            .flatMap { controller ->
                listOf(
                    fixtureScopeJob(controller, "controllerScope"),
                    fixtureScopeJob(controller, "inviteStreamScope"),
                    fixtureScopeJob(fixtureField(controller, "attachmentPresentation"), "scope"),
                )
            }
    controllers.forEach { it.onCleared() }
    // Clear may enqueue editor cleanup. Cancel every producer before awaiting
    // any one of them, while runTest can still pump the installed dispatcher.
    cancelAndJoinOwnedScopes(controllers.map { it.appState }.distinct(), controllerJobs)
}

/**
 * The jobs the state's teardown joins: its watcher, its own scopes, and the scopes of the owners it holds. Those are
 * the live mirrors, network recovery, voice notes, the read-aloud history session and auto-read continuation, and each
 * account's stickers. Owners built on first use are left alone when they were never used.
 *
 * Not covered is work in a scope that no field of the state keeps, such as a shared read in [PeerKeyChanges], and work
 * of loaders the whole process shares, such as avatars.
 */
internal fun WhiteNoiseAppState.ownedScopeJobs(): List<Job> {
    val owners =
        listOfNotNull(
            this,
            runtimeMirrors.attention,
            runtimeMirrors.blocks,
            runtimeMirrors.trustedFetch,
            network,
            voiceNotesLazy.valueIfUsed(),
            readAloudOwner("ttsHistorySession").valueIfUsed(),
            readAloudOwner("ttsAutoReadContinuation").valueIfUsed(),
        ) + usedStickers()
    return listOf(ttsAutoReadWatcher) +
        owners.flatMap(ConversationMediaSendFixtures::fixtureScopes).map { it.coroutineContext.job }
}

/** The read-aloud owner that [name] builds on first use, not built by looking it up here. */
internal fun WhiteNoiseAppState.readAloudOwner(name: String): Lazy<Any> {
    @Suppress("UNCHECKED_CAST") // Both properties are declared with `by lazy` and a non-null type.
    return fixtureField(readAloud, "$name\$delegate") as Lazy<Any>
}

/** The value of an owner built on first use, or null when nothing used it. */
private fun <T : Any> Lazy<T>.valueIfUsed(): T? = takeIf { it.isInitialized() }?.value

/** The sticker owner of every account whose stickers were used. */
private fun WhiteNoiseAppState.usedStickers(): List<Any> {
    val accounts = fixtureField(fixtureField(this, "stickers"), "accounts") as Map<*, *>
    return accounts.values.filterNotNull()
}

/**
 * Cancels and joins the state's [ownedScopeJobs], so no I/O continuation resumes onto Main while the
 * test resets it.
 */
internal suspend fun WhiteNoiseAppState.cancelAndJoinScopes() = cancelAndJoinOwnedScopes(listOf(this))

/** Joins every scope of [states] together with the test's [otherJobs], such as those of its controllers. */
internal suspend fun cancelAndJoinOwnedScopes(
    states: List<WhiteNoiseAppState>,
    otherJobs: List<Job> = emptyList(),
) {
    (otherJobs + states.flatMap { it.ownedScopeJobs() }).cancelAndJoinEach()
    // Work that was still finishing above may have been the first to use voice notes, read-aloud or stickers.
    states.flatMap { it.ownedScopeJobs() }.cancelAndJoinEach()
}

/** Cancels every job before awaiting any of them, so no job waits for one that is still running. */
private suspend fun List<Job>.cancelAndJoinEach() {
    forEach { it.cancel() }
    forEach { it.join() }
}

/** Joins every scope of [states] and then resets Main, even when the test failed or its scope was cancelled. */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun joinScopesAndResetMain(vararg states: WhiteNoiseAppState) {
    try {
        withContext(NonCancellable) { states.forEach { it.cancelAndJoinScopes() } }
    } finally {
        Dispatchers.resetMain()
    }
}

/** Reflection stays inside the fixture rather than exposing production lifecycle internals. */
private fun fixtureScopeJob(
    owner: Any,
    name: String,
): Job {
    val scope = fixtureField(owner, name) as CoroutineScope
    return requireNotNull(scope.coroutineContext[Job])
}

/** Follows the production owner when a scope moves out of the facade. */
private fun fixtureField(
    owner: Any,
    name: String,
): Any =
    requireNotNull(
        owner.javaClass
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(owner),
    )

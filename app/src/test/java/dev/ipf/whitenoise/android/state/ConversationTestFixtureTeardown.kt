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
    val jobs =
        controllers
            .flatMap { controller ->
                listOf(
                    controller.appState.ttsAutoReadWatcher,
                    fixtureScopeJob(controller, "controllerScope"),
                    fixtureScopeJob(controller, "inviteStreamScope"),
                    fixtureScopeJob(fixtureField(controller, "attachmentPresentation"), "scope"),
                    requireNotNull(controller.appState.mutationsScope.coroutineContext[Job]),
                    fixtureScopeJob(controller.appState, "profileScope"),
                )
            }.distinct()
    controllers.forEach { it.onCleared() }
    // Clear may enqueue editor cleanup. Cancel every producer before awaiting
    // any one of them, while runTest can still pump the installed dispatcher.
    jobs.forEach { it.cancel() }
    jobs.forEach { it.join() }
}

/**
 * Cancels and joins every coroutine scope the state owns, so no I/O continuation resumes onto Main while the
 * test resets it.
 */
internal suspend fun WhiteNoiseAppState.cancelAndJoinScopes() {
    val scopes = ConversationMediaSendFixtures.fixtureScopes(this)
    val jobs = (listOf(ttsAutoReadWatcher) + scopes.map { it.coroutineContext.job }).distinct()
    jobs.forEach { it.cancel() }
    jobs.forEach { it.join() }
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

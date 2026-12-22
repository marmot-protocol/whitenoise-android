package dev.ipf.whitenoise.android.ui.chats.newchat

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import dev.ipf.whitenoise.android.WhiteNoiseApplication
import dev.ipf.whitenoise.android.state.withMaintenanceWakeLease
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Continues the account's explicit check when Android grants a connected execution window. */
class FriendsOnMarmotWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    /** Skips retired and terminal work before starting the process's native runtime. */
    override suspend fun doWork(): Result {
        val application = applicationContext as? WhiteNoiseApplication ?: return Result.failure()
        val scopeKey = inputData.getString(KEY_ACCOUNT)?.takeIf { ACCOUNT_KEY.matches(it) } ?: return Result.failure()
        val token = inputData.getString(KEY_TOKEN) ?: return Result.failure()
        val store = FriendsOnMarmotRequests(application)
        if (store.read(scopeKey)?.pendingToken != token) return Result.success()
        return withContext(Dispatchers.Main.immediate) {
            val appState = application.appState
            appState.withMaintenanceWakeLease {
                appState.bootstrap()
                val owner = appState.friendsOnMarmot
                when (owner.continueWork(scopeKey, token)) {
                    FriendsOnMarmotWorkResult.Finished -> Result.success()
                    FriendsOnMarmotWorkResult.Retry -> Result.retry()
                }
            }
        }
    }

    internal companion object {
        /** Lets sign-out cancel every scheduled token belonging to this account. */
        fun workTag(scopeKey: String) = "friends-on-marmot:$scopeKey"

        /** An explicit retry can enqueue while the previous token's Worker is completing. */
        fun workName(
            scopeKey: String,
            token: String,
        ) = "${workTag(scopeKey)}:$token"

        /** Lets WorkManager pause the check when the app loses its connection. */
        fun workRequest(
            scopeKey: String,
            token: String,
        ) = OneTimeWorkRequestBuilder<FriendsOnMarmotWorker>()
            .setInputData(workDataOf(KEY_ACCOUNT to scopeKey, KEY_TOKEN to token))
            .addTag(workTag(scopeKey))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_SECONDS, TimeUnit.SECONDS)
            .build()

        /** Acknowledges durable scheduling while concurrent entrances keep the same request. */
        suspend fun enqueue(
            manager: WorkManager,
            scopeKey: String,
            token: String,
        ) {
            manager
                .enqueueUniqueWork(workName(scopeKey, token), ExistingWorkPolicy.KEEP, workRequest(scopeKey, token))
                .await()
        }

        private val ACCOUNT_KEY = Regex("[0-9a-f]{64}")
        private const val KEY_ACCOUNT = "account"
        private const val KEY_TOKEN = "request"
        private const val BACKOFF_SECONDS = 15L
    }
}

internal enum class FriendsOnMarmotWorkResult { Finished, Retry }

internal enum class FriendsOnMarmotRequestPhase { Queued, Running, Done, Failed }

internal data class FriendsOnMarmotRequest(
    val token: String,
    val startedAt: Long,
    val phase: FriendsOnMarmotRequestPhase,
    val recoveryFailures: Int = 0,
) {
    val pendingToken: String?
        get() =
            token.takeIf { phase == FriendsOnMarmotRequestPhase.Queued || phase == FriendsOnMarmotRequestPhase.Running }

    companion object {
        /** Captures the visit cutoff that native-cache reads will reuse after a restart. */
        fun new() =
            FriendsOnMarmotRequest(
                UUID.randomUUID().toString(),
                TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis()),
                FriendsOnMarmotRequestPhase.Queued,
            )
    }
}

/** Stores request identity, phase and bootstrap failures. MDK owns availability rows and check progress. */
internal class FriendsOnMarmotRequests(
    private val context: Context,
) {
    private val prefs by lazy {
        context.applicationContext.getSharedPreferences("friends_on_marmot_requests", Context.MODE_PRIVATE)
    }

    /** A missing or unreadable receipt leaves the Worker without authorization to run. */
    suspend fun read(scopeKey: String): FriendsOnMarmotRequest? =
        withContext(Dispatchers.IO) {
            val parts = prefs.getString(scopeKey, null)?.split('|') ?: return@withContext null
            if (parts.size != RECEIPT_FIELDS && parts.size != RECEIPT_FIELDS + 1) return@withContext null
            val (token, startedAt, phaseName) = parts
            val since = startedAt.toLongOrNull() ?: return@withContext null
            val phase =
                FriendsOnMarmotRequestPhase.entries.firstOrNull { it.name == phaseName } ?: return@withContext null
            val failures = parts.getOrElse(RECEIPT_FIELDS) { "0" }.toIntOrNull() ?: return@withContext null
            if (failures < 0) return@withContext null
            FriendsOnMarmotRequest(token, since, phase, failures)
        }

    /** Lists persisted account scopes so an authoritative account refresh can retire cold receipts. */
    suspend fun scopeKeys(): Set<String> = withContext(Dispatchers.IO) { prefs.all.keys.toSet() }

    /** Waits for disk acknowledgement of the receipt change. */
    suspend fun write(
        scopeKey: String,
        request: FriendsOnMarmotRequest?,
    ) = withContext(Dispatchers.IO) {
        val editor = prefs.edit()
        if (request == null) {
            editor.remove(scopeKey)
        } else {
            val receipt = "${request.token}|${request.startedAt}|${request.phase.name}"
            val stored = if (request.recoveryFailures == 0) receipt else "$receipt|${request.recoveryFailures}"
            editor.putString(scopeKey, stored)
        }
        check(editor.commit()) { "Could not persist follow availability request" }
    }

    private companion object {
        const val RECEIPT_FIELDS = 3
    }
}

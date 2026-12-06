package io.github.leugenea.codexbarmobile

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import io.github.leugenea.codexbarmobile.history.HistoryPartition
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Only WorkManager persists enrollment; its input contains one opaque local lifetime, no secrets. */
internal class PeriodicUsageRefresh(private val manager: WorkManager) {
    fun enrollment(target: BackgroundRefreshTarget, enrolled: Boolean) {
        if (enrolled) manager.enqueueUniquePeriodicWork(name(target), ExistingPeriodicWorkPolicy.KEEP, request(target))
        else manager.cancelUniqueWork(name(target))
    }

    suspend fun cancel(target: BackgroundRefreshTarget) {
        manager.cancelUniqueWork(name(target)).await()
    }

    companion object {
        const val TAG = "periodic-usage-refresh"
        const val LIFETIME = "credential-lifetime"
        const val INTERVAL_MINUTES = 15L
        const val RECENT_SUCCESS_MILLIS = 900_000L

        fun name(target: BackgroundRefreshTarget) = "$TAG:${target.partition.value}"

        fun request(target: BackgroundRefreshTarget): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<PeriodicUsageRefreshWorker>(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setInputData(workDataOf(LIFETIME to target.partition.value.toString()))
                .setConstraints(ordinaryUsageConstraints())
                .setInitialDelay(INTERVAL_MINUTES, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()

        fun target(value: String?): BackgroundRefreshTarget? {
            return canonicalWorkLifetime(value)?.let { BackgroundRefreshTarget(HistoryPartition(it)) }
        }
    }
}

/** Ordinary bounded work: cancellation escapes, expected errors wait for the next period. */
class PeriodicUsageRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val target = PeriodicUsageRefresh.target(inputData.getString(PeriodicUsageRefresh.LIFETIME))
            ?: return Result.failure()
        val outcome = NativeConnection.refreshInBackground(applicationContext,
            target, minimumSuccessAgeMillis = PeriodicUsageRefresh.RECENT_SUCCESS_MILLIS)
        if (outcome is BackgroundRefreshOutcome.Rejected && outcome.reason == BackgroundRefreshRejection.STALE_LIFETIME) {
            WorkManager.getInstance(applicationContext).cancelUniqueWork(PeriodicUsageRefresh.name(target))
        }
        // This acknowledges this scheduler opportunity, NOT endpoint or history success.
        // No Result.retry(): offline, Retry-After and transient failures must not create a 30s loop.
        return Result.success()
    }
}

private fun ordinaryUsageConstraints(): Constraints = Constraints.Builder()
    .setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build()

private fun canonicalWorkLifetime(value: String?): UUID? {
    if (value == null) return null
    val uuid = try { UUID.fromString(value) } catch (_: IllegalArgumentException) { return null }
    return uuid.takeIf { it.toString() == value }
}

/** An immutable Ollama account ID names exactly one protected key lifetime, in its own work namespace. */
internal class PeriodicOllamaRefresh(private val manager: WorkManager) {
    suspend fun enroll(lifetime: UUID) {
        manager.enqueueUniquePeriodicWork(name(lifetime), ExistingPeriodicWorkPolicy.KEEP, request(lifetime)).await()
    }

    suspend fun cancel(lifetime: UUID) {
        manager.cancelUniqueWork(name(lifetime)).await()
    }

    companion object {
        const val TAG = "periodic-ollama-refresh"
        fun name(lifetime: UUID) = "$TAG:$lifetime"
        fun request(lifetime: UUID): PeriodicWorkRequest =
            PeriodicWorkRequestBuilder<PeriodicOllamaRefreshWorker>(PeriodicUsageRefresh.INTERVAL_MINUTES, TimeUnit.MINUTES)
                .setInputData(workDataOf(PeriodicUsageRefresh.LIFETIME to lifetime.toString()))
                .setConstraints(ordinaryUsageConstraints())
                .setInitialDelay(PeriodicUsageRefresh.INTERVAL_MINUTES, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
    }
}

class PeriodicOllamaRefreshWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result {
        val lifetime = canonicalWorkLifetime(inputData.getString(PeriodicUsageRefresh.LIFETIME)) ?: return Result.failure()
        NativeConnection.refreshOllamaInBackground(applicationContext, lifetime)
        // Provider and SQLite settlement are not WorkManager retry requests or output data.
        return Result.success()
    }
}

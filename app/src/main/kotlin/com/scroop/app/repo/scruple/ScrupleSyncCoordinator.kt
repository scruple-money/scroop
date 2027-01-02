package com.scroop.app.repo.scruple

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch

/**
 * Structured outcome of a federation-wide eCash sync pass.
 *
 * Non-empty [failedFederations] indicates at least one joined federation could not be synced
 * so balances may still be stale and callers/UI must not present the refresh as fully successful.
 */
data class ScrupleSyncResult(
    val succeededFederations: Int = 0,
    val failedFederations: Map<String, String> = emptyMap(),
) {
    val isSuccess: Boolean get() = failedFederations.isEmpty()

    fun summaryMessage(): String? {
        if (failedFederations.isEmpty()) return null
        val firstErr = failedFederations.values.firstOrNull().orEmpty().ifBlank { "network error" }
        return if (failedFederations.size == 1) {
            "Sync failed: $firstErr"
        } else {
            "Sync failed for ${failedFederations.size} federations: $firstErr"
        }
    }
}

/**
 * Single tracked lifecycle & coalescing coordinator for all Scruple wallet network syncs
 * (both non-blocking [trigger] and awaited [syncAndAwait]).
 *
 * Guarantees:
 * - At most one sync pass runs at a time, with atomic generation tracking so a finishing sync
 *   from a disconnected or previous account can never publish a stale snapshot.
 * - Triggers arriving while a sync is already in flight are coalesced via a dirty rerun flag
 *   instead of being silently dropped.
 * - [advanceGenerationAndCancel] invalidates the current generation immediately, cancels the
 *   single tracked sync job, and returns it so callers (`disconnectLocked` / `finishClosing`)
 *   can `join()` it before closing the native wallet handle.
 */
internal class ScrupleSyncCoordinator(
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var generation: Long = 0L
    private var activeJob: Job? = null
    private var activeDeferred: CompletableDeferred<ScrupleSyncResult>? = null
    private var pendingDeferred: CompletableDeferred<ScrupleSyncResult>? = null
    private var pendingRerun: Boolean = false

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun isCurrent(gen: Long): Boolean = synchronized(lock) { generation == gen }

    /**
     * Invalidate the current wallet generation immediately and cancel any active sync job.
     * Returns the cancelled job (if any) so suspending teardown paths can `join()` it.
     */
    fun advanceGenerationAndCancel(): Job? {
        val jobToCancel: Job?
        val def1: CompletableDeferred<ScrupleSyncResult>?
        val def2: CompletableDeferred<ScrupleSyncResult>?
        synchronized(lock) {
            generation += 1L
            pendingRerun = false
            jobToCancel = activeJob
            activeJob = null
            def1 = activeDeferred
            activeDeferred = null
            def2 = pendingDeferred
            pendingDeferred = null
        }
        jobToCancel?.cancel()
        def1?.cancel()
        def2?.cancel()
        return jobToCancel
    }

    /** Schedule a non-blocking coalesced sync (sets dirty flag if a sync is already active). */
    fun trigger(runSync: suspend (Long) -> ScrupleSyncResult) {
        synchronized(lock) {
            if (activeJob?.isActive == true) {
                pendingRerun = true
                return
            }
            launchLocked(runSync)
        }
    }

    /**
     * Run or coalesce a tracked sync and suspend until its result is ready.
     * If a sync is already in flight, marks a follow-up pass dirty and awaits that fresh pass.
     */
    suspend fun syncAndAwait(runSync: suspend (Long) -> ScrupleSyncResult): ScrupleSyncResult {
        val deferred = synchronized(lock) {
            if (activeJob?.isActive == true) {
                pendingRerun = true
                pendingDeferred ?: CompletableDeferred<ScrupleSyncResult>().also {
                    pendingDeferred = it
                }
            } else {
                launchLocked(runSync)
            }
        }
        return deferred.await()
    }

    private fun launchLocked(
        runSync: suspend (Long) -> ScrupleSyncResult,
    ): CompletableDeferred<ScrupleSyncResult> {
        val launchedGen = generation
        var currentDeferred = CompletableDeferred<ScrupleSyncResult>()
        activeDeferred = currentDeferred
        pendingDeferred = null
        pendingRerun = false

        activeJob = scope.launch {
            val myJob = currentCoroutineContext()[Job]
            try {
                while (true) {
                    val result = runSync(launchedGen)
                    currentDeferred.complete(result)

                    val nextDeferred: CompletableDeferred<ScrupleSyncResult>? = synchronized(lock) {
                        if (generation == launchedGen && pendingRerun) {
                            pendingRerun = false
                            val promoted = pendingDeferred ?: CompletableDeferred()
                            activeDeferred = promoted
                            pendingDeferred = null
                            promoted
                        } else {
                            if (activeJob === myJob) {
                                activeJob = null
                                activeDeferred = null
                                pendingDeferred?.cancel()
                                pendingDeferred = null
                            }
                            null
                        }
                    }
                    if (nextDeferred == null) break
                    currentDeferred = nextDeferred
                }
            } catch (e: CancellationException) {
                currentDeferred.cancel(e)
                throw e
            } catch (t: Throwable) {
                currentDeferred.completeExceptionally(t)
                synchronized(lock) {
                    if (activeJob === myJob) {
                        pendingDeferred?.completeExceptionally(t)
                    }
                }
                throw t
            } finally {
                synchronized(lock) {
                    if (activeJob === myJob) {
                        activeJob = null
                        activeDeferred?.cancel()
                        activeDeferred = null
                        pendingDeferred?.cancel()
                        pendingDeferred = null
                        pendingRerun = false
                    }
                }
            }
        }
        return currentDeferred
    }
}

package com.scroop.app.repo

import com.scroop.app.repo.scruple.ScrupleSyncCoordinator
import com.scroop.app.repo.scruple.ScrupleSyncResult
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrupleSyncCoordinatorTest {

    @Test
    fun `trigger while sync active coalesces dirty flag and runs follow-up pass`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ScrupleSyncCoordinator(scope)
            val runs = AtomicInteger(0)
            val firstStarted = CompletableDeferred<Unit>()
            val allowFirstToFinish = CompletableDeferred<Unit>()
            val secondFinished = CompletableDeferred<Unit>()

            val runSync: suspend (Long) -> ScrupleSyncResult = {
                val n = runs.incrementAndGet()
                if (n == 1) {
                    firstStarted.complete(Unit)
                    allowFirstToFinish.await()
                } else if (n == 2) {
                    secondFinished.complete(Unit)
                }
                ScrupleSyncResult(succeededFederations = 1)
            }

            withTimeout(5_000L) {
                coordinator.trigger(runSync)
                firstStarted.await()

                // Multiple triggers while pass 1 is active must coalesce into a single follow-up pass.
                coordinator.trigger(runSync)
                coordinator.trigger(runSync)
                coordinator.trigger(runSync)

                allowFirstToFinish.complete(Unit)
                secondFinished.await()
                delay(50L)
                assertEquals(2, runs.get())
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `advanceGenerationAndCancel invalidates stale snapshot publication and cancels active sync`() =
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val coordinator = ScrupleSyncCoordinator(scope)
                val published = AtomicReference<String?>(null)
                val syncEntered = CompletableDeferred<Unit>()
                val sawCancellation = CompletableDeferred<Boolean>()

                val waiter = async {
                    try {
                        coordinator.syncAndAwait { gen ->
                            syncEntered.complete(Unit)
                            try {
                                delay(10_000L)
                            } catch (e: CancellationException) {
                                sawCancellation.complete(true)
                                throw e
                            }
                            if (coordinator.isCurrent(gen)) {
                                published.set("old-account-snapshot")
                            }
                            ScrupleSyncResult(succeededFederations = 1)
                        }
                    } catch (_: CancellationException) {
                        null
                    }
                }

                withTimeout(5_000L) {
                    syncEntered.await()
                    val oldGen = coordinator.currentGeneration()
                    val cancelledJob = coordinator.advanceGenerationAndCancel()
                    assertNotNull(cancelledJob)
                    cancelledJob?.join()
                    assertFalse(coordinator.isCurrent(oldGen))
                    assertTrue(sawCancellation.await())
                    assertNull(published.get())
                    assertNull(waiter.await())
                }
            } finally {
                scope.cancel()
            }
        }

    @Test
    fun `syncResult reports per-federation failures instead of presenting success`() {
        val ok = ScrupleSyncResult(succeededFederations = 2)
        assertTrue(ok.isSuccess)
        assertNull(ok.summaryMessage())

        val oneFail = ScrupleSyncResult(
            succeededFederations = 1,
            failedFederations = mapOf("fed_a" to "timeout"),
        )
        assertFalse(oneFail.isSuccess)
        assertEquals("Sync failed: timeout", oneFail.summaryMessage())

        val multiFail = ScrupleSyncResult(
            succeededFederations = 0,
            failedFederations = linkedMapOf("fed_a" to "timeout", "fed_b" to "offline"),
        )
        assertFalse(multiFail.isSuccess)
        assertEquals("Sync failed for 2 federations: timeout", multiFail.summaryMessage())
    }
}

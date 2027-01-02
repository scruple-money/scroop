package com.scroop.app.repo

import com.scroop.app.repo.scruple.ConsolidationState
import com.scroop.app.repo.scruple.ConsolidationTokenStore
import com.scroop.app.repo.scruple.MAX_MELT_INPUTS
import com.scroop.app.repo.scruple.bestSingleTreeTop4
import com.scroop.app.repo.scruple.computeWithdrawPlan
import com.scroop.app.repo.scruple.computeWithdrawPlanFromNotes
import com.scroop.app.repo.scruple.consolidateForMelt
import com.scroop.app.repo.scruple.consolidationStateFromSnapshot
import com.scroop.app.repo.scruple.defaultWithdrawFederationId
import com.scroop.app.repo.scruple.estimateConsolidationRounds
import com.scroop.app.repo.scruple.nextConsolidationSendAmount
import com.scroop.app.repo.scruple.recoverConsolidationTokens
import com.scroop.app.repo.scruple.resolveFederationIdForWithdraw
import com.scroop.app.repo.scruple.withdrawAmountError
import kotlinx.coroutines.runBlocking
import money.scruple.ecash.CustodyMode
import money.scruple.ecash.FederationBalance
import money.scruple.ecash.FederationInfo
import money.scruple.ecash.FederationStatus
import money.scruple.ecash.Grains
import money.scruple.ecash.NoteState
import money.scruple.ecash.RetiredTreeInfo
import money.scruple.ecash.ScrupleNetwork
import money.scruple.ecash.WalletNote
import money.scruple.ecash.WalletSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ScrupleWithdrawTest {

    private fun planFor(
        activeNotes: List<Long>,
        retiredByTree: Map<Int, List<Long>> = emptyMap(),
        activeTreeId: Int = 1,
        meltFeeReserve: Long = 5_000L,
        swapFee: Long = 1L,
        minMelt: Long = 5_000L,
        maxMelt: Long = 50_000_000_000L,
    ) = computeWithdrawPlanFromNotes(
        federationId = "fed1",
        activeTreeId = activeTreeId,
        retiredTreeIds = retiredByTree.keys.toList(),
        unspentNotesByTree = retiredByTree + (activeTreeId to activeNotes),
        reportedBalanceGrains = (activeNotes + retiredByTree.values.flatten()).sum(),
        meltFeeReserveGrains = meltFeeReserve,
        swapFeeGrains = swapFee,
        minMeltGrains = minMelt,
        maxMeltGrains = maxMelt,
    )

    private fun fedSummary(
        id: String,
        activeTreeId: Int = 1,
        retiredTreeIds: List<Int> = emptyList(),
        meltFeeReserve: Long = 5_000L,
        swapFee: Long = 1L,
        minMelt: Long = 5_000L,
        maxMelt: Long = 50_000_000_000L,
    ) = money.scruple.ecash.FederationSummary(
        info = FederationInfo(
            federationId = id,
            network = ScrupleNetwork.MAINNET,
            suiteId = 1,
            status = FederationStatus.ACTIVE,
            migrationTargetFedId = null,
            migrationDeadlineUnix = null,
            custodyMode = CustodyMode.FEDERATED_XSL2_TIERED,
            threshold = 2,
            guardiansTotal = 3,
            guardians = emptyList(),
            activeTreeId = activeTreeId,
            retiredTrees = retiredTreeIds.map { RetiredTreeInfo(it, 1024L, 1L, 0L) },
            swapFee = Grains(swapFee),
            minMeltFeeReserve = Grains(meltFeeReserve),
            minMint = Grains(5_000L),
            maxMint = Grains(50_000_000_000L),
            minMelt = Grains(minMelt),
            maxMelt = Grains(maxMelt),
            standardConfirmations = 6L,
            meltBatchIntervalSecs = 120L,
            meltTimeoutSecs = 3_600L,
            epochId = 1L,
            epochTimestamp = 1_000L,
        ),
        guardianUrls = listOf("https://mint.$id.example"),
        softBalanceCap = Grains(100_000_000_000L),
        lastAttestedEpochId = 1L,
        lastAttestedEpochTimestamp = 1_000L,
    )

    private fun note(
        id: String,
        fedId: String,
        amount: Long,
        treeId: Int = 1,
        state: NoteState = NoteState.Unspent,
    ) = WalletNote(
        id = id,
        federationId = fedId,
        treeId = treeId,
        leafIndex = 0L,
        amount = Grains(amount),
        isHdDerived = true,
        state = state,
    )

    private fun snapshotOf(
        feds: List<money.scruple.ecash.FederationSummary>,
        notes: List<WalletNote>,
    ): WalletSnapshot {
        val balances = feds.map { f ->
            val unspent = notes
                .filter { it.federationId == f.federationId && it.state == NoteState.Unspent }
                .sumOf { it.amount.value }
            FederationBalance(
                federationId = f.federationId,
                network = ScrupleNetwork.MAINNET,
                unspent = Grains(unspent),
                pendingSend = Grains.ZERO,
                pendingMelt = Grains.ZERO,
                softBalanceCap = Grains(100_000_000_000L),
                unspentNoteCount = notes.count { it.federationId == f.federationId && it.state == NoteState.Unspent }.toLong(),
                retiredTreeNoteCount = 0L,
                retiredTreeBalance = Grains.ZERO,
                guardianUrls = f.guardianUrls,
            )
        }
        return WalletSnapshot(
            network = ScrupleNetwork.MAINNET,
            sqisignPubkeyHex = "00",
            totalUnspent = Grains(balances.sumOf { it.unspent.value }),
            totalPendingSend = Grains.ZERO,
            totalPendingMelt = Grains.ZERO,
            totalRetiredTree = Grains.ZERO,
            federations = feds,
            balances = balances,
            notes = notes,
            pendingMints = emptyList(),
            pendingSends = emptyList(),
            pendingReceives = emptyList(),
            pendingMelts = emptyList(),
        )
    }

    // ---- Max payout calculation ----

    @Test
    fun `single note and up to four notes withdraw full balance minus melt fee with no consolidation`() {
        val single = planFor(listOf(100_000L))
        assertTrue(single.canWithdraw)
        assertEquals(100_000L, single.availableGrains)
        assertEquals(95_000L, single.maxPayoutGrains)
        assertFalse(single.needsConsolidation)
        assertEquals(0L, single.consolidationFeeGrains)
        assertEquals(5_000L, single.totalFeeGrains)

        val four = planFor(listOf(25_000L, 25_000L, 25_000L, 25_000L))
        assertTrue(four.canWithdraw)
        assertEquals(95_000L, four.maxPayoutGrains)
        assertFalse(four.needsConsolidation)
        assertEquals(0, four.consolidationRounds)
    }

    @Test
    fun `balances below minimum withdrawal plus fee cannot withdraw`() {
        val empty = planFor(emptyList())
        assertFalse(empty.canWithdraw)
        assertEquals(0L, empty.maxPayoutGrains)

        val belowFee = planFor(listOf(4_000L))
        assertFalse(belowFee.canWithdraw)
        assertEquals(0L, belowFee.maxPayoutGrains)

        val belowDustAfterFee = planFor(listOf(9_999L))
        assertFalse(belowDustAfterFee.canWithdraw)
        assertEquals(0L, belowDustAfterFee.maxPayoutGrains)

        val exactMin = planFor(listOf(10_000L))
        assertTrue(exactMin.canWithdraw)
        assertEquals(5_000L, exactMin.maxPayoutGrains)
    }

    @Test
    fun `dust floor enforces at least 5000 grains even if mint minMelt is smaller`() {
        val plan = planFor(listOf(9_999L), minMelt = 1_000L)
        assertEquals(Grains.DUST_FLOOR_VALUE, plan.minMeltGrains)
        assertFalse(plan.canWithdraw)
    }

    @Test
    fun `more than four notes plans exact consolidation rounds to drain whole balance`() {
        // 5 notes of 20k = 100k -> 1 round costs 2 grains -> max payout = 100k - 2 - 5k = 94,998.
        val five = planFor(List(5) { 20_000L })
        assertTrue(five.canWithdraw)
        assertTrue(five.needsConsolidation)
        assertEquals(1, five.consolidationRounds)
        assertEquals(2L, five.consolidationFeeGrains)
        assertEquals(94_998L, five.maxPayoutGrains)
        assertEquals(5_002L, five.totalFeeGrains)

        // 10 notes of 10k = 100k -> 2 rounds (10 -> 7 -> 4) cost 4 grains -> max payout = 94,996.
        val ten = planFor(List(10) { 10_000L })
        assertTrue(ten.canWithdraw)
        assertEquals(2, ten.consolidationRounds)
        assertEquals(4L, ten.consolidationFeeGrains)
        assertEquals(94_996L, ten.maxPayoutGrains)

        // 10 small tips of 2k = 20k (top 4 = 8k, unwithdrawable without combining) -> 14,996!
        val smallTips = planFor(List(10) { 2_000L })
        assertTrue(smallTips.canWithdraw)
        assertEquals(2, smallTips.consolidationRounds)
        assertEquals(14_996L, smallTips.maxPayoutGrains)
    }

    @Test
    fun `unprofitable dust beyond top four notes does not burn swap fees`() {
        // 5th note is 1 grain while consolidating costs 2 grains (2 * swapFee).
        val plan = planFor(listOf(100_000L, 10_000L, 5_000L, 5_000L, 1L), swapFee = 1L)
        assertTrue(plan.canWithdraw)
        assertFalse(plan.needsConsolidation)
        assertEquals(0, plan.consolidationRounds)
        assertEquals(115_000L, plan.maxPayoutGrains)
    }

    @Test
    fun `fragmented notes whose consolidation fees push payout below minimum report cannot withdraw`() {
        // 100 notes of 100 grains = 10,000 total, but 32 rounds cost 64 grains -> 4,936 < 5,000.
        val fragmented = planFor(List(100) { 100L })
        assertFalse(fragmented.canWithdraw)
        assertEquals(0L, fragmented.maxPayoutGrains)
        assertEquals(10_000L, fragmented.availableGrains)
    }

    @Test
    fun `maxMelt clamps max payout and avoids unnecessary consolidation when top four already reach cap`() {
        val cappedSingle = planFor(listOf(100_000L), maxMelt = 50_000L)
        assertTrue(cappedSingle.canWithdraw)
        assertEquals(50_000L, cappedSingle.maxPayoutGrains)
        assertTrue(cappedSingle.cappedByMaxMelt)
        assertFalse(cappedSingle.needsConsolidation)

        // 6 notes of 20k: top 4 = 80k already covers maxMelt (50k) + fee (5k) = 55k.
        val cappedMany = planFor(List(6) { 20_000L }, maxMelt = 50_000L)
        assertTrue(cappedMany.canWithdraw)
        assertEquals(50_000L, cappedMany.maxPayoutGrains)
        assertTrue(cappedMany.cappedByMaxMelt)
        assertFalse(cappedMany.needsConsolidation)
    }

    @Test
    fun `retired tree notes melt directly when alone, or migrate when split across trees`() {
        // All funds in a single retired tree with <= 4 notes: direct melt, no migration fee.
        val retiredOnly = planFor(activeNotes = emptyList(), retiredByTree = mapOf(0 to listOf(100_000L)))
        assertTrue(retiredOnly.canWithdraw)
        assertFalse(retiredOnly.needsMigration)
        assertEquals(95_000L, retiredOnly.maxPayoutGrains)
        assertEquals(0L, retiredOnly.consolidationFeeGrains)

        // Funds split across retired tree (30k) and active tree (30k): migrate (1 grain) -> 59,999 -> payout 54,999.
        val split = planFor(activeNotes = listOf(30_000L), retiredByTree = mapOf(0 to listOf(30_000L)))
        assertTrue(split.canWithdraw)
        assertTrue(split.needsMigration)
        assertEquals(0, split.consolidationRounds)
        assertEquals(1L, split.consolidationFeeGrains)
        assertEquals(54_999L, split.maxPayoutGrains)

        // Dust retired note <= swapFee is ignored without failing.
        val dustRetired = planFor(activeNotes = listOf(50_000L), retiredByTree = mapOf(0 to listOf(1L)), swapFee = 1L)
        assertFalse(dustRetired.needsMigration)
        assertEquals(45_000L, dustRetired.maxPayoutGrains)
    }

    // ---- Snapshot & multi-federation helpers ----

    @Test
    fun `computeWithdrawPlan ignores spent and pending notes and picks highest balance default federation`() {
        val fedA = fedSummary("fedA")
        val fedB = fedSummary("fedB")
        val snap = snapshotOf(
            feds = listOf(fedA, fedB),
            notes = listOf(
                note("a1", "fedA", 20_000L, state = NoteState.Unspent),
                note("a2", "fedA", 50_000L, state = NoteState.PendingMelt("q1")),
                note("a3", "fedA", 99_000L, state = NoteState.Spent),
                note("b1", "fedB", 80_000L, state = NoteState.Unspent),
            )
        )

        assertEquals("fedB", defaultWithdrawFederationId(snap))
        val planA = computeWithdrawPlan(snap, "fedA")
        assertNotNull(planA)
        assertEquals(20_000L, planA!!.availableGrains)
        assertEquals(15_000L, planA.maxPayoutGrains)

        val planB = computeWithdrawPlan(snap, "fedB")
        assertNotNull(planB)
        assertEquals(80_000L, planB!!.availableGrains)
        assertEquals(75_000L, planB.maxPayoutGrains)

        assertEquals("fedA", resolveFederationIdForWithdraw(snap, "fedA"))
        val ambiguous = runCatching { resolveFederationIdForWithdraw(snap, null) }
        assertTrue(ambiguous.isFailure)
    }

    // ---- Validation messages ----

    @Test
    fun `withdrawAmountError validates min, max, balance, and fragmented edge cases`() {
        val plan = planFor(listOf(100_000L), maxMelt = 500_000L)
        assertNull(withdrawAmountError(null, plan))
        assertNull(withdrawAmountError(0L, plan))
        assertNull(withdrawAmountError(5_000L, plan))
        assertNull(withdrawAmountError(95_000L, plan))

        assertTrue(withdrawAmountError(4_999L, plan)!!.contains("Minimum"))
        assertTrue(withdrawAmountError(95_001L, plan)!!.contains("95,000"))
        assertTrue(withdrawAmountError(600_000L, plan)!!.contains("Maximum single"))

        val tiny = planFor(listOf(8_000L))
        assertTrue(withdrawAmountError(5_000L, tiny)!!.contains("10,000"))

        val fragmented = planFor(List(100) { 100L })
        val fragMsg = withdrawAmountError(5_000L, fragmented)!!
        assertTrue(fragMsg.contains("after fees"))
        assertFalse(fragMsg.contains("Need at least 10,000"))
    }

    // ---- Consolidation execution & crash recovery ----

    @Test
    fun `consolidateForMelt skips work when direct top four already satisfy target`() = runBlocking {
        var migrated = false
        var sends = 0
        consolidateForMelt(
            targetInputGrains = 80_000L,
            readState = {
                ConsolidationState(
                    bestDirectInputGrains = 100_000L,
                    activeNotesDesc = listOf(100_000L),
                    hasMigratableRetiredNotes = true,
                    swapFeeGrains = 1L,
                )
            },
            migrateRetired = { migrated = true },
            sendForConsolidation = { sends++; "tok" },
            saveConsolidationToken = { _, _ -> true },
            receiveConsolidationToken = {},
            removeConsolidationToken = {},
        )
        assertFalse(migrated)
        assertEquals(0, sends)
    }

    @Test
    fun `consolidateForMelt migrates retired notes and merges exact 4-note batches until target met`() = runBlocking {
        val swapFee = 1L
        val activeNotes = MutableList(10) { 10_000L }
        val retiredNotes = mutableListOf(20_000L)
        val persistedTokens = LinkedHashMap<String, String>()
        val statuses = mutableListOf<String>()
        var nextKey = 0

        fun currentState(): ConsolidationState {
            val byTree = buildMap<Int, List<Long>> {
                if (retiredNotes.isNotEmpty()) put(0, retiredNotes.toList())
                if (activeNotes.isNotEmpty()) put(1, activeNotes.toList())
            }
            return ConsolidationState(
                bestDirectInputGrains = bestSingleTreeTop4(byTree),
                activeNotesDesc = activeNotes.sortedDescending(),
                hasMigratableRetiredNotes = retiredNotes.sum() > swapFee,
                swapFeeGrains = swapFee,
            )
        }

        // Max target after migrating 20k -> 19,999 (11 active notes = 119,999) and 3 rounds (-6) = 119,993.
        val plan = planFor(activeNotes = activeNotes.toList(), retiredByTree = mapOf(0 to retiredNotes.toList()))
        val targetInput = plan.maxPayoutGrains + plan.meltFeeReserveGrains

        consolidateForMelt(
            targetInputGrains = targetInput,
            readState = ::currentState,
            migrateRetired = {
                val sum = retiredNotes.sum()
                retiredNotes.clear()
                activeNotes.add(sum - swapFee)
            },
            sendForConsolidation = { sendAmount ->
                // Mirror wallet.rs select_unspent_bearer_notes for target = sendAmount + swapFee.
                val needed = sendAmount + swapFee
                activeNotes.sortDescending()
                val chosen = activeNotes.take(MAX_MELT_INPUTS)
                assertEquals("Must consume exact top 4 with zero change", needed, chosen.sum())
                repeat(MAX_MELT_INPUTS) { activeNotes.removeAt(0) }
                "tok:$sendAmount"
            },
            saveConsolidationToken = { k, t -> persistedTokens[k] = t; true },
            receiveConsolidationToken = { token ->
                val amount = token.removePrefix("tok:").toLong()
                activeNotes.add(amount - swapFee)
            },
            removeConsolidationToken = { k -> persistedTokens.remove(k) },
            onStatus = { statuses.add(it) },
            keyGenerator = { "k${++nextKey}" },
        )

        assertTrue(retiredNotes.isEmpty())
        assertTrue(activeNotes.size <= MAX_MELT_INPUTS)
        assertEquals(targetInput, activeNotes.sum())
        assertTrue("All intermediate tokens must be cleared after receive", persistedTokens.isEmpty())
        assertEquals(
            listOf(
                "Migrating retired notes…",
                "Combining notes (1/3)…",
                "Combining notes (2/3)…",
                "Combining notes (3/3)…",
            ),
            statuses
        )
    }

    @Test
    fun `consolidateForMelt stops early for partial withdrawal once top four cover target`() = runBlocking {
        val activeNotes = MutableList(10) { 20_000L } // 200k total, top 4 = 80k
        var roundsExecuted = 0

        consolidateForMelt(
            targetInputGrains = 90_000L, // needs only 1 round (top 4 becomes 79,998 + 60k = 139,998)
            readState = {
                ConsolidationState(
                    bestDirectInputGrains = activeNotes.sortedDescending().take(MAX_MELT_INPUTS).sum(),
                    activeNotesDesc = activeNotes.sortedDescending(),
                    hasMigratableRetiredNotes = false,
                    swapFeeGrains = 1L,
                )
            },
            migrateRetired = { error("no retired notes") },
            sendForConsolidation = { amount ->
                roundsExecuted++
                activeNotes.sortDescending()
                repeat(MAX_MELT_INPUTS) { activeNotes.removeAt(0) }
                "tok:$amount"
            },
            saveConsolidationToken = { _, _ -> true },
            receiveConsolidationToken = { tok ->
                activeNotes.add(tok.removePrefix("tok:").toLong() - 1L)
            },
            removeConsolidationToken = {},
        )

        assertEquals(1, roundsExecuted)
        assertEquals(7, activeNotes.size)
        assertTrue(activeNotes.sortedDescending().take(MAX_MELT_INPUTS).sum() >= 90_000L)
    }

    @Test
    fun `network failure during consolidation receive preserves token for later recovery`() = runBlocking {
        val saved = LinkedHashMap<String, String>()
        val activeNotes = MutableList(5) { 20_000L }

        val err = runCatching {
            consolidateForMelt(
                targetInputGrains = 99_998L,
                readState = {
                    ConsolidationState(
                        bestDirectInputGrains = activeNotes.sortedDescending().take(MAX_MELT_INPUTS).sum(),
                        activeNotesDesc = activeNotes.sortedDescending(),
                        hasMigratableRetiredNotes = false,
                        swapFeeGrains = 1L,
                    )
                },
                migrateRetired = {},
                sendForConsolidation = { amount ->
                    activeNotes.sortDescending()
                    repeat(MAX_MELT_INPUTS) { activeNotes.removeAt(0) }
                    "scashA_stranded_$amount"
                },
                saveConsolidationToken = { k, t -> saved[k] = t; true },
                receiveConsolidationToken = { throw IOException("network dropped") },
                removeConsolidationToken = { k -> saved.remove(k) },
                keyGenerator = { "c1" },
            )
        }

        assertTrue(err.isFailure)
        assertEquals(mapOf("c1" to "scashA_stranded_79999"), saved)

        // Later recovery reclaims the stranded token and removes it from persistence.
        val reclaimed = mutableListOf<String>()
        val recoveredCount = recoverConsolidationTokens(
            tokens = saved.toMap(),
            receive = { reclaimed.add(it) },
            remove = { saved.remove(it) },
        )
        assertEquals(1, recoveredCount)
        assertEquals(listOf("scashA_stranded_79999"), reclaimed)
        assertTrue(saved.isEmpty())
    }

    @Test
    fun `recoverConsolidationTokens drops already-spent tokens and keeps transient failures`() = runBlocking {
        val saved = linkedMapOf(
            "spent" to "tok_spent",
            "offline" to "tok_offline",
            "ok" to "tok_ok",
        )
        val failures = mutableListOf<String>()
        val recovered = recoverConsolidationTokens(
            tokens = saved.toMap(),
            receive = { token ->
                when (token) {
                    "tok_spent" -> throw IllegalStateException("already spent")
                    "tok_offline" -> throw IOException("timeout")
                    "tok_ok" -> Unit
                }
            },
            remove = { saved.remove(it) },
            isTokenAlreadySpent = { it is IllegalStateException },
            onFailure = { key, _ -> failures.add(key) },
        )

        assertEquals(1, recovered)
        assertEquals(listOf("offline"), failures)
        assertEquals(mapOf("offline" to "tok_offline"), saved)
    }

    @Test
    fun `consolidateForMelt aborts instead of looping if note count does not decrease`() = runBlocking {
        val err = runCatching {
            consolidateForMelt(
                targetInputGrains = 100_000L,
                readState = {
                    ConsolidationState(
                        bestDirectInputGrains = 40_000L,
                        activeNotesDesc = List(5) { 10_000L },
                        hasMigratableRetiredNotes = false,
                        swapFeeGrains = 1L,
                    )
                },
                migrateRetired = {},
                sendForConsolidation = { "tok" },
                saveConsolidationToken = { _, _ -> true },
                receiveConsolidationToken = {},
                removeConsolidationToken = {},
            )
        }
        assertTrue(err.isFailure)
    }

    @Test
    fun `ConsolidationTokenStore persists per account pubkey and supports reload and clear`() {
        val backed = mutableMapOf<String?, FakeSharedPreferences>()
        val store = ConsolidationTokenStore { pk -> backed.getOrPut(pk) { FakeSharedPreferences() } }

        assertTrue(store.isReady())
        assertFalse(store.hasAny())
        store.reload("alice")
        assertTrue(store.save("k1", "tok1"))
        assertTrue(store.hasAny())
        assertEquals(mapOf("k1" to "tok1"), store.all())

        store.reload("bob")
        assertFalse(store.hasAny())

        store.reload("alice")
        assertEquals(mapOf("k1" to "tok1"), store.all())
        store.remove(listOf("k1"))
        assertFalse(store.hasAny())

        store.save("k2", "tok2")
        store.clear()
        assertFalse(store.hasAny())
    }

    @Test
    fun `helper functions compute exact send amount, round estimates, and snapshot state`() {
        assertNull(nextConsolidationSendAmount(listOf(10_000L, 10_000L, 10_000L, 10_000L), 1L))
        assertEquals(39_999L, nextConsolidationSendAmount(List(5) { 10_000L }, 1L))
        assertNull(nextConsolidationSendAmount(List(5) { 1L }, 2L)) // sum4 = 4 <= 2 * 2

        assertEquals(0, estimateConsolidationRounds(List(4) { 10_000L }, 1L, 40_000L))
        assertEquals(1, estimateConsolidationRounds(List(5) { 10_000L }, 1L, 49_998L))
        assertEquals(2, estimateConsolidationRounds(List(10) { 10_000L }, 1L, 99_996L))

        val fed = fedSummary("fed1", activeTreeId = 1, retiredTreeIds = listOf(0))
        val snap = snapshotOf(
            feds = listOf(fed),
            notes = listOf(
                note("r1", "fed1", 10_000L, treeId = 0),
                note("a1", "fed1", 20_000L, treeId = 1),
                note("a2", "fed1", 30_000L, treeId = 1),
            )
        )
        val state = consolidationStateFromSnapshot(snap, "fed1")
        assertTrue(state.hasMigratableRetiredNotes)
        assertEquals(50_000L, state.bestDirectInputGrains)
        assertEquals(listOf(30_000L, 20_000L), state.activeNotesDesc)
    }
}

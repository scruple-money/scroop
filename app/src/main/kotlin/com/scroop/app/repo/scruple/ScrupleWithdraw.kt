package com.scroop.app.repo.scruple

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import money.scruple.ecash.Grains
import money.scruple.ecash.NoteState
import money.scruple.ecash.WalletSnapshot

/**
 * Maximum notes a single SIP-0002 swap or melt STARK proof can consume (`MAX_SWAP_INPUTS` in
 * `scruple-cash-core`), all from a single Merkle tree.
 */
internal const val MAX_MELT_INPUTS = 4

/**
 * Precomputed L1 withdrawal bounds and fee breakdown for one federation.
 *
 * A Scruple L1 melt burns `payout + meltFeeReserve` from up to [MAX_MELT_INPUTS] notes in a single
 * Merkle tree. When a wallet holds more than [MAX_MELT_INPUTS] notes (e.g. after receiving several
 * tips) or notes split across retired trees, withdrawing the full balance first migrates retired
 * notes and consolidates 4-note batches so the user can empty their wallet in one withdrawal.
 */
data class ScrupleWithdrawPlan(
    val federationId: String,
    val availableGrains: Long,
    val maxPayoutGrains: Long,
    val meltFeeReserveGrains: Long,
    val swapFeeGrains: Long,
    val minMeltGrains: Long,
    val maxMeltGrains: Long,
    val directMaxInputGrains: Long,
    val needsMigration: Boolean,
    val consolidationRounds: Int,
    val consolidationFeeGrains: Long,
    val cappedByMaxMelt: Boolean,
) {
    /** Whether at least [minMeltGrains] can be withdrawn on-chain after fees. */
    val canWithdraw: Boolean get() = maxPayoutGrains >= minMeltGrains

    /** Whether withdrawing [maxPayoutGrains] requires migrating or combining notes first. */
    val needsConsolidation: Boolean get() = needsMigration || consolidationRounds > 0

    /** Combined network melt fee reserve plus any swap fees needed to combine notes. */
    val totalFeeGrains: Long get() = saturatingAdd(meltFeeReserveGrains, consolidationFeeGrains)

    /** Minimum balance needed to perform the smallest allowed direct withdrawal. */
    val minBalanceToWithdrawGrains: Long get() = saturatingAdd(minMeltGrains, meltFeeReserveGrains)
}

/** Pick a default federation for the Withdraw screen (highest unspent balance when multiple are joined). */
internal fun defaultWithdrawFederationId(snapshot: WalletSnapshot?): String? {
    val feds = snapshot?.federations.orEmpty()
    if (feds.isEmpty()) return null
    if (feds.size == 1) return feds[0].federationId
    val balanceByFed = snapshot?.balances.orEmpty().associate {
        it.federationId.lowercase() to it.unspent.value
    }
    return feds.maxByOrNull { balanceByFed[it.federationId.lowercase()] ?: 0L }?.federationId
}

/** Resolve the federation to withdraw from, refusing ambiguity when multiple are joined. */
internal fun resolveFederationIdForWithdraw(snapshot: WalletSnapshot, explicit: String?): String {
    if (!explicit.isNullOrBlank()) return explicit.trim()
    val feds = snapshot.federations
    return when (feds.size) {
        0 -> throw IllegalStateException("No federation joined")
        1 -> feds[0].federationId
        else -> throw IllegalArgumentException("Select a federation to withdraw from")
    }
}

/** Compute the withdrawal plan for [federationId] from [snapshot], or null if not joined. */
internal fun computeWithdrawPlan(
    snapshot: WalletSnapshot,
    federationId: String,
): ScrupleWithdrawPlan? {
    val fed = snapshot.federations.firstOrNull {
        it.federationId.equals(federationId, ignoreCase = true)
    } ?: return null
    val info = fed.info
    val unspentNotes = snapshot.notes.filter {
        it.federationId.equals(fed.federationId, ignoreCase = true) &&
            it.state == NoteState.Unspent &&
            it.amount.value > 0L
    }
    val reportedBalance = snapshot.balances
        .firstOrNull { it.federationId.equals(fed.federationId, ignoreCase = true) }
        ?.unspent?.value ?: 0L
    return computeWithdrawPlanFromNotes(
        federationId = fed.federationId,
        activeTreeId = info.activeTreeId,
        retiredTreeIds = info.retiredTrees.map { it.treeId }.filter { it != info.activeTreeId },
        unspentNotesByTree = unspentNotes.groupBy({ it.treeId }, { it.amount.value }),
        reportedBalanceGrains = reportedBalance,
        meltFeeReserveGrains = info.minMeltFeeReserve.value.coerceAtLeast(0L),
        swapFeeGrains = info.swapFee.value.coerceAtLeast(0L),
        minMeltGrains = maxOf(info.minMelt.value, Grains.DUST_FLOOR_VALUE),
        maxMeltGrains = info.maxMelt.value.coerceAtLeast(0L),
    )
}

/** Pure planner behind [computeWithdrawPlan], free of SDK snapshot construction for unit tests. */
internal fun computeWithdrawPlanFromNotes(
    federationId: String,
    activeTreeId: Int,
    retiredTreeIds: List<Int>,
    unspentNotesByTree: Map<Int, List<Long>>,
    reportedBalanceGrains: Long,
    meltFeeReserveGrains: Long,
    swapFeeGrains: Long,
    minMeltGrains: Long,
    maxMeltGrains: Long,
): ScrupleWithdrawPlan {
    val sanitizedByTree = unspentNotesByTree
        .mapValues { (_, list) -> list.filter { it > 0L } }
        .filterValues { it.isNotEmpty() }
    val effectiveByTree = if (sanitizedByTree.isEmpty() && reportedBalanceGrains > 0L) {
        mapOf(activeTreeId to listOf(reportedBalanceGrains))
    } else {
        sanitizedByTree
    }
    val available = effectiveByTree.values.fold(0L) { acc, treeNotes ->
        treeNotes.fold(acc, ::saturatingAdd)
    }
    val effectiveMinMelt = maxOf(minMeltGrains, Grains.DUST_FLOOR_VALUE)
    val maxMeltCap = if (maxMeltGrains > 0L) maxMeltGrains else Long.MAX_VALUE
    val maxNeededInput = if (maxMeltCap == Long.MAX_VALUE) {
        Long.MAX_VALUE
    } else {
        saturatingAdd(maxMeltCap, meltFeeReserveGrains)
    }

    // Candidate 1: melt directly from the single tree with the largest top-4 sum (zero extra fees).
    val directMaxInput = bestSingleTreeTop4(effectiveByTree)
    val directPayoutRaw = (directMaxInput - meltFeeReserveGrains).coerceAtLeast(0L)
    val directPayout = minOf(directPayoutRaw, maxMeltCap)

    // Candidate 2: migrate any retired trees into activeTreeId (mirroring wallet.rs M12 batching),
    // then run profitable 4-to-1 consolidation rounds in activeTreeId.
    val activeNotes = effectiveByTree[activeTreeId].orEmpty().toMutableList()
    var migrationFee = 0L
    var didMigrate = false
    for (tid in retiredTreeIds.distinct()) {
        if (tid == activeTreeId) continue
        val pool = effectiveByTree[tid].orEmpty().sortedDescending().toMutableList()
        while (pool.isNotEmpty()) {
            val batch = mutableListOf<Long>()
            batch.add(pool.removeAt(0))
            while (batch.size < MAX_MELT_INPUTS && pool.isNotEmpty()) {
                batch.add(pool.removeAt(pool.lastIndex))
            }
            val totalIn = batch.fold(0L, ::saturatingAdd)
            if (totalIn <= swapFeeGrains) break
            activeNotes.add(totalIn - swapFeeGrains)
            migrationFee = saturatingAdd(migrationFee, swapFeeGrains)
            didMigrate = true
        }
    }

    val roundCost = saturatingAdd(swapFeeGrains, swapFeeGrains)
    var rounds = 0
    var activeConsolidationFee = 0L
    while (true) {
        activeNotes.sortDescending()
        val currentTop4 = activeNotes.take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd)
        if (currentTop4 >= maxNeededInput) break
        if (activeNotes.size <= MAX_MELT_INPUTS) break
        if (currentTop4 <= roundCost) break
        // Merging the top 4 notes into 1 frees 3 slots for the next largest notes. Only do the
        // round if those newly reachable notes strictly exceed the 2 * swapFee cost of the round.
        val nextGain = activeNotes.drop(MAX_MELT_INPUTS).take(MAX_MELT_INPUTS - 1)
            .fold(0L, ::saturatingAdd)
        if (nextGain <= roundCost) break
        val merged = currentTop4 - roundCost
        repeat(MAX_MELT_INPUTS) { activeNotes.removeAt(0) }
        activeNotes.add(merged)
        rounds++
        activeConsolidationFee = saturatingAdd(activeConsolidationFee, roundCost)
    }

    activeNotes.sortDescending()
    val consolidatedInput = activeNotes.take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd)
    val consolidatedPayoutRaw = (consolidatedInput - meltFeeReserveGrains).coerceAtLeast(0L)
    val consolidatedPayout = minOf(consolidatedPayoutRaw, maxMeltCap)

    val useConsolidated = consolidatedPayout > directPayout
    val chosenPayout = if (useConsolidated) consolidatedPayout else directPayout
    if (chosenPayout < effectiveMinMelt) {
        return ScrupleWithdrawPlan(
            federationId = federationId,
            availableGrains = available,
            maxPayoutGrains = 0L,
            meltFeeReserveGrains = meltFeeReserveGrains,
            swapFeeGrains = swapFeeGrains,
            minMeltGrains = effectiveMinMelt,
            maxMeltGrains = maxMeltGrains,
            directMaxInputGrains = directMaxInput,
            needsMigration = false,
            consolidationRounds = 0,
            consolidationFeeGrains = 0L,
            cappedByMaxMelt = false,
        )
    }

    return ScrupleWithdrawPlan(
        federationId = federationId,
        availableGrains = available,
        maxPayoutGrains = chosenPayout,
        meltFeeReserveGrains = meltFeeReserveGrains,
        swapFeeGrains = swapFeeGrains,
        minMeltGrains = effectiveMinMelt,
        maxMeltGrains = maxMeltGrains,
        directMaxInputGrains = directMaxInput,
        needsMigration = useConsolidated && didMigrate,
        consolidationRounds = if (useConsolidated) rounds else 0,
        consolidationFeeGrains = if (useConsolidated) saturatingAdd(migrationFee, activeConsolidationFee) else 0L,
        cappedByMaxMelt = if (useConsolidated) consolidatedPayoutRaw > maxMeltCap else directPayoutRaw > maxMeltCap,
    )
}

/** Inline validation message for the withdraw amount field, or null when valid or blank. */
internal fun withdrawAmountError(amountGrains: Long?, plan: ScrupleWithdrawPlan?): String? {
    if (amountGrains == null || amountGrains <= 0L || plan == null) return null
    if (amountGrains < plan.minMeltGrains) {
        return "Minimum withdrawal is ${formatGrains(plan.minMeltGrains)}."
    }
    if (plan.maxMeltGrains > 0L && amountGrains > plan.maxMeltGrains) {
        return "Maximum single withdrawal is ${formatGrains(plan.maxMeltGrains)}."
    }
    if (!plan.canWithdraw) {
        return if (plan.availableGrains < plan.minBalanceToWithdrawGrains) {
            "Need at least ${formatGrains(plan.minBalanceToWithdrawGrains)} to withdraw " +
                "(${formatGrains(plan.minMeltGrains)} minimum + ${formatGrains(plan.meltFeeReserveGrains)} fee)."
        } else {
            "Balance after fees is below the ${formatGrains(plan.minMeltGrains)} minimum withdrawal."
        }
    }
    if (amountGrains > plan.maxPayoutGrains) {
        return "Max withdrawable is ${formatGrains(plan.maxPayoutGrains)} after fees."
    }
    return null
}

/** Highest sum selectable by a single melt from any one Merkle tree. */
internal fun bestSingleTreeTop4(unspentNotesByTree: Map<Int, List<Long>>): Long =
    unspentNotesByTree.values.maxOfOrNull { treeNotes ->
        treeNotes.sortedDescending().take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd)
    } ?: 0L

/**
 * Live per-federation note layout inspected between consolidation steps.
 *
 * [activeNotesDesc] must contain all unspent note amounts in the federation's active tree sorted
 * descending.
 */
internal data class ConsolidationState(
    val bestDirectInputGrains: Long,
    val activeNotesDesc: List<Long>,
    val hasMigratableRetiredNotes: Boolean,
    val swapFeeGrains: Long,
)

internal fun consolidationStateFromSnapshot(
    snapshot: WalletSnapshot,
    federationId: String,
): ConsolidationState {
    val fed = snapshot.federations.firstOrNull {
        it.federationId.equals(federationId, ignoreCase = true)
    } ?: return ConsolidationState(0L, emptyList(), false, 0L)
    val info = fed.info
    val swapFee = info.swapFee.value.coerceAtLeast(0L)
    val byTree = snapshot.notes
        .filter {
            it.federationId.equals(fed.federationId, ignoreCase = true) &&
                it.state == NoteState.Unspent &&
                it.amount.value > 0L
        }
        .groupBy({ it.treeId }, { it.amount.value })

    val retiredIds = info.retiredTrees.map { it.treeId }.filter { it != info.activeTreeId }.toSet()
    val hasMigratableRetired = retiredIds.any { tid ->
        val pool = byTree[tid].orEmpty().sortedDescending()
        if (pool.isEmpty()) {
            false
        } else {
            val top = pool[0]
            val tail = pool.drop(1).takeLast(MAX_MELT_INPUTS - 1)
            tail.fold(top, ::saturatingAdd) > swapFee
        }
    }

    return ConsolidationState(
        bestDirectInputGrains = bestSingleTreeTop4(byTree),
        activeNotesDesc = byTree[info.activeTreeId].orEmpty().sortedDescending(),
        hasMigratableRetiredNotes = hasMigratableRetired,
        swapFeeGrains = swapFee,
    )
}

/**
 * Exact `send()` amount that causes `select_unspent_bearer_notes` to consume the top
 * [MAX_MELT_INPUTS] notes in the active tree with zero change, or null if not possible.
 */
internal fun nextConsolidationSendAmount(
    activeNotesDesc: List<Long>,
    swapFeeGrains: Long,
): Long? {
    if (activeNotesDesc.size <= MAX_MELT_INPUTS) return null
    val sum4 = activeNotesDesc.take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd)
    val roundCost = saturatingAdd(swapFeeGrains, swapFeeGrains)
    // SDK send() requires amount > swapFee, i.e. (sum4 - swapFee) > swapFee.
    if (sum4 <= roundCost) return null
    return sum4 - swapFeeGrains
}

/** Number of 4-to-1 active-tree rounds needed to reach [targetInputGrains]. */
internal fun estimateConsolidationRounds(
    activeNotesDesc: List<Long>,
    swapFeeGrains: Long,
    targetInputGrains: Long,
): Int {
    val notes = activeNotesDesc.sortedDescending().toMutableList()
    val roundCost = saturatingAdd(swapFeeGrains, swapFeeGrains)
    var rounds = 0
    while (notes.take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd) < targetInputGrains) {
        if (notes.size <= MAX_MELT_INPUTS) break
        val sum4 = notes.take(MAX_MELT_INPUTS).fold(0L, ::saturatingAdd)
        if (sum4 <= roundCost) break
        val merged = sum4 - roundCost
        repeat(MAX_MELT_INPUTS) { notes.removeAt(0) }
        notes.add(merged)
        notes.sortDescending()
        rounds++
    }
    return rounds
}

/**
 * Prepares the wallet so a single `melt()` can consume [targetInputGrains] (`payout + feeReserve`)
 * in one tree using at most [MAX_MELT_INPUTS] notes.
 *
 * Does nothing when a single tree's top [MAX_MELT_INPUTS] notes already cover [targetInputGrains].
 * Otherwise migrates retired notes first (required because note selection checks retired trees
 * before the active tree) and then merges the minimum number of 4-note batches in the active tree,
 * persisting each intermediate bearer token before calling receive so interrupted swaps are
 * recovered automatically.
 */
internal suspend fun consolidateForMelt(
    targetInputGrains: Long,
    readState: () -> ConsolidationState,
    migrateRetired: suspend () -> Unit,
    sendForConsolidation: suspend (amountGrains: Long) -> String,
    saveConsolidationToken: (key: String, token: String) -> Boolean,
    receiveConsolidationToken: suspend (token: String) -> Unit,
    removeConsolidationToken: (key: String) -> Unit,
    isTokenAlreadySpent: (Throwable) -> Boolean = ::isAlreadySpent,
    onStatus: (String) -> Unit = {},
    keyGenerator: () -> String = { "consolidate-${System.nanoTime()}" },
) {
    var state = readState()
    if (state.bestDirectInputGrains >= targetInputGrains) return

    if (state.hasMigratableRetiredNotes) {
        onStatus("Migrating retired notes…")
        migrateRetired()
        state = readState()
        if (state.bestDirectInputGrains >= targetInputGrains) return
    }

    val estimatedTotal = estimateConsolidationRounds(
        activeNotesDesc = state.activeNotesDesc,
        swapFeeGrains = state.swapFeeGrains,
        targetInputGrains = targetInputGrains,
    ).coerceAtLeast(1)
    var round = 0

    while (state.bestDirectInputGrains < targetInputGrains) {
        val sendAmount = nextConsolidationSendAmount(state.activeNotesDesc, state.swapFeeGrains)
            ?: throw IllegalStateException("Insufficient spendable balance for withdrawal")
        val beforeCount = state.activeNotesDesc.size
        round++
        onStatus(
            if (estimatedTotal == 1 || round > estimatedTotal) "Combining notes…"
            else "Combining notes ($round/$estimatedTotal)…"
        )

        val token = sendForConsolidation(sendAmount)
        withContext(NonCancellable) {
            val key = keyGenerator()
            saveConsolidationToken(key, token)
            try {
                receiveConsolidationToken(token)
                removeConsolidationToken(key)
            } catch (e: Exception) {
                if (isTokenAlreadySpent(e)) {
                    removeConsolidationToken(key)
                } else {
                    throw e
                }
            }
        }

        state = readState()
        if (state.bestDirectInputGrains < targetInputGrains && state.activeNotesDesc.size >= beforeCount) {
            throw IllegalStateException("Could not combine notes for withdrawal")
        }
    }
}

/**
 * Reclaims any persisted consolidation bearer tokens left behind by a crash or network drop
 * between `send()` and `receive()`.
 */
internal suspend fun recoverConsolidationTokens(
    tokens: Map<String, String>,
    receive: suspend (String) -> Unit,
    remove: (String) -> Unit,
    isTokenAlreadySpent: (Throwable) -> Boolean = ::isAlreadySpent,
    onFailure: (String, Exception) -> Unit = { _, _ -> },
): Int {
    var recovered = 0
    for ((key, rawToken) in tokens) {
        val token = rawToken.trim()
        if (token.isEmpty()) {
            remove(key)
            continue
        }
        try {
            receive(token)
            remove(key)
            recovered++
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isTokenAlreadySpent(e)) {
                remove(key)
            } else {
                onFailure(key, e)
            }
        }
    }
    return recovered
}

/**
 * Crash-recovery store for intermediate bearer tokens created while combining notes for an L1
 * withdrawal. Encrypted because anyone holding the token can spend it.
 */
internal class ConsolidationTokenStore(private val open: (pubkeyHex: String?) -> SharedPreferences) {
    constructor(context: Context) : this({ pubkeyHex ->
        EncryptedSharedPreferences.create(
            context,
            "wisp_scruple_consolidation_tokens_${pubkeyHex.orEmpty()}",
            MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    })

    private var pubkeyHex: String? = null
    private var prefs: SharedPreferences? = null

    @Synchronized
    fun reload(pubkeyHex: String?) {
        this.pubkeyHex = pubkeyHex
        prefs = null
    }

    @Synchronized
    private fun prefs() = prefs ?: open(pubkeyHex).also { prefs = it }

    fun isReady(): Boolean = try {
        prefs()
        true
    } catch (_: Exception) {
        false
    }

    fun save(key: String, token: String): Boolean = try {
        prefs().edit().putString(key, token).commit()
    } catch (_: Exception) {
        false
    }

    fun all(): Map<String, String> = try {
        prefs().all.mapNotNull { (k, v) ->
            val token = v as? String
            if (token != null) k to token else null
        }.toMap()
    } catch (_: Exception) {
        emptyMap()
    }

    fun hasAny(): Boolean = all().isNotEmpty()

    fun remove(keys: Collection<String>) {
        if (keys.isEmpty()) return
        try {
            prefs().edit().apply { keys.forEach { remove(it) } }.commit()
        } catch (_: Exception) {
        }
    }

    fun clear() {
        try {
            prefs().edit().clear().commit()
        } catch (_: Exception) {
        }
    }
}

internal fun saturatingAdd(a: Long, b: Long): Long =
    if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b

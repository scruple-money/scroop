package com.scroop.app.repo

import android.content.Context
import android.content.SharedPreferences
import com.scroop.app.nostr.MuteList
import com.scroop.app.nostr.Nip51
import com.scroop.app.nostr.NostrEvent
import com.scroop.app.nostr.NostrSigner
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class MuteRepository(private val context: Context, pubkeyHex: String? = null) {
    private var prefs: SharedPreferences =
        context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)

    private val _blockedPubkeys = MutableStateFlow<Set<String>>(emptySet())
    val blockedPubkeys: StateFlow<Set<String>> = _blockedPubkeys

    private val _mutedWords = MutableStateFlow<Set<String>>(emptySet())
    val mutedWords: StateFlow<Set<String>> = _mutedWords

    private val _mutedThreads = MutableStateFlow<Set<String>>(emptySet())
    val mutedThreads: StateFlow<Set<String>> = _mutedThreads

    private var blockedSet = HashSet<String>()
    private var wordSet = HashSet<String>()
    private var threadSet = HashSet<String>()

    /** Hashtags on the list. The app mutes them as "#words", so these are only kept for republishing. */
    private var hashtagSet = HashSet<String>()
    private var lastUpdated: Long = 0

    init {
        loadFromPrefs()
    }

    /** created_at of the mute list this copy was built from; 0 when none. */
    fun lastUpdatedAt(): Long = lastUpdated

    fun loadFromEvent(event: NostrEvent) {
        if (event.kind != Nip51.KIND_MUTE_LIST) return
        if (event.created_at <= lastUpdated) return
        applyMutes(event.created_at, Nip51.parseMuteList(event), MuteList())
    }

    suspend fun loadFromEvent(event: NostrEvent, signer: NostrSigner) {
        if (event.kind != Nip51.KIND_MUTE_LIST) return
        if (event.created_at <= lastUpdated) return
        val privateMutes = if (event.content.isNotBlank()) {
            try {
                val decrypted = signer.nip44Decrypt(event.content, signer.pubkeyHex)
                Nip51.parsePrivateTags(decrypted)
            } catch (_: Exception) {
                MuteList()
            }
        } else MuteList()
        applyMutes(event.created_at, Nip51.parseMuteList(event), privateMutes)
    }

    /** Loads a list whose private items are already decrypted, so the signer isn't asked again. */
    fun loadFromEvent(event: NostrEvent, privateTags: List<List<String>>) {
        if (event.kind != Nip51.KIND_MUTE_LIST) return
        if (event.created_at <= lastUpdated) return
        applyMutes(event.created_at, Nip51.parseMuteList(event), Nip51.parseMuteTags(privateTags))
    }

    private fun applyMutes(createdAt: Long, publicMutes: MuteList, privateMutes: MuteList) {
        blockedSet = HashSet(publicMutes.pubkeys + privateMutes.pubkeys)
        wordSet = HashSet(publicMutes.words + privateMutes.words)
        // Threads muted here before they were published with the list are only on this device.
        threadSet = HashSet(threadSet + publicMutes.threads + privateMutes.threads)
        hashtagSet = HashSet(publicMutes.hashtags + privateMutes.hashtags)
        _blockedPubkeys.value = blockedSet.toSet()
        _mutedWords.value = wordSet.toSet()
        _mutedThreads.value = threadSet.toSet()
        lastUpdated = createdAt
        saveToPrefs()
    }

    fun blockUser(pubkey: String) {
        blockedSet.add(pubkey)
        _blockedPubkeys.value = blockedSet.toSet()
        saveToPrefs()
    }

    fun unblockUser(pubkey: String) {
        blockedSet.remove(pubkey)
        _blockedPubkeys.value = blockedSet.toSet()
        saveToPrefs()
    }

    fun isBlocked(pubkey: String): Boolean = blockedSet.contains(pubkey)

    fun addMutedWord(word: String) {
        wordSet.add(word.lowercase())
        _mutedWords.value = wordSet.toSet()
        saveToPrefs()
    }

    fun removeMutedWord(word: String) {
        wordSet.remove(word.lowercase())
        _mutedWords.value = wordSet.toSet()
        saveToPrefs()
    }

    /**
     * True if [event] matches any muted word or hashtag rule:
     *  - a muted word entered with a leading "#" matches the event's lowercase
     *    `t` tag values (the "#" stripped), or appears literally in the content;
     *  - any other muted word is matched as a case-insensitive substring of the
     *    content.
     *
     * Hashtags are usually carried in `t` tags rather than the raw text, so
     * checking the content alone misses tag-based hashtags like "#657".
     */
    fun isEventMuted(event: NostrEvent): Boolean {
        if (wordSet.isEmpty()) return false
        val lowerContent = event.content.lowercase()
        val hashtags: Set<String> =
            if (wordSet.any { it.startsWith("#") }) {
                event.tags.asSequence()
                    .filter { it.size >= 2 && it[0] == "t" }
                    .mapTo(HashSet()) { it[1].lowercase() }
            } else {
                emptySet()
            }
        for (word in wordSet) {
            if (word.startsWith("#")) {
                val tag = word.substring(1)
                if (tag.isNotEmpty() && tag in hashtags) return true
                if (lowerContent.contains(word)) return true
            } else if (lowerContent.contains(word)) {
                return true
            }
        }
        return false
    }

    fun muteThread(rootEventId: String) {
        threadSet.add(rootEventId)
        _mutedThreads.value = threadSet.toSet()
        saveToPrefs()
    }

    fun unmuteThread(rootEventId: String) {
        threadSet.remove(rootEventId)
        _mutedThreads.value = threadSet.toSet()
        saveToPrefs()
    }

    fun isThreadMuted(rootEventId: String): Boolean = threadSet.contains(rootEventId)

    fun getBlockedPubkeys(): Set<String> = blockedSet.toSet()

    fun getMutedWords(): Set<String> = wordSet.toSet()

    fun getMutedThreads(): Set<String> = threadSet.toSet()

    fun getMutedHashtags(): Set<String> = hashtagSet.toSet()

    fun clear(clearPersisted: Boolean = true) {
        // The sets go first, because observers of the flows look things up in them.
        blockedSet = HashSet()
        wordSet = HashSet()
        threadSet = HashSet()
        hashtagSet = HashSet()
        _blockedPubkeys.value = emptySet()
        _mutedWords.value = emptySet()
        _mutedThreads.value = emptySet()
        lastUpdated = 0
        if (clearPersisted) prefs.edit().clear().apply()
    }

    fun reload(pubkeyHex: String?) {
        clear(clearPersisted = false)
        prefs = context.getSharedPreferences(prefsName(pubkeyHex), Context.MODE_PRIVATE)
        loadFromPrefs()
    }

    private fun saveToPrefs() {
        prefs.edit()
            .putStringSet("blocked_pubkeys", blockedSet.toSet())
            .putStringSet("muted_words", wordSet.toSet())
            .putStringSet("muted_threads", threadSet.toSet())
            .putStringSet("muted_hashtags", hashtagSet.toSet())
            .putLong("mute_updated", lastUpdated)
            .apply()
    }

    private fun loadFromPrefs() {
        lastUpdated = prefs.getLong("mute_updated", 0)
        val pubkeys = prefs.getStringSet("blocked_pubkeys", null)
        if (pubkeys != null) {
            blockedSet = HashSet(pubkeys)
            _blockedPubkeys.value = blockedSet.toSet()
        }
        val words = prefs.getStringSet("muted_words", null)
        if (words != null) {
            wordSet = HashSet(words)
            _mutedWords.value = wordSet.toSet()
        }
        prefs.getStringSet("muted_hashtags", null)?.let { hashtagSet = HashSet(it) }
        val threads = prefs.getStringSet("muted_threads", null)
        if (threads != null) {
            threadSet = HashSet(threads)
            _mutedThreads.value = threadSet.toSet()
        }
    }

    companion object {
        private fun prefsName(pubkeyHex: String?): String =
            if (pubkeyHex != null) "wisp_mutes_$pubkeyHex" else "wisp_mutes"
    }
}

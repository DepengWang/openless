package com.openless.app

import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * English word-completion candidates for the ABC keyboard layout. Same
 * architecture as StrokePhraseRepository (lazy asset load off a dedicated
 * background thread, a per-prefix index, base weight
 * re-ranked by a UserFrequency store at query time) — deliberately reused
 * rather than inventing a second indexing scheme, since it already satisfies
 * this feature's own "no full-dictionary scan per keystroke" requirement.
 *
 * [LOCAL-ONLY] The index is compiled at build time and memory-mapped
 * (english.bin): every prefix holds its own top-N words by base frequency,
 * so a query is one lookup, not a subtree walk.
 */
internal class EnglishCandidateProvider(context: Context) {
    private val appContext = context.applicationContext
    private val userFrequency = EnglishUserFrequency(context)
    // [LOCAL-ONLY, from mainline #1533] One worker; a newer lookup replaces a
    // queued older one instead of queueing behind it (writes are never dropped).
    private val executor = LatestCandidateQuery()

    private data class Entry(val word: String, val baseWeight: Int)

    // [LOCAL-ONLY] The bundled word list, compiled and memory-mapped
    // (english.bin, see ImeDictionaryFiles.kt); null if it cannot be opened.
    private var dictionary: EnglishDictionary? = null
    // Words only the user's own typing added, in the order they were added:
    // they rank behind the bundled words of the same prefix, exactly where
    // the old trie appended them. Only ever touched from executor's thread.
    private val customEntries = ArrayList<Entry>()
    private val customIndexed = HashSet<String>()
    // Words long-pressed away via forgetCustomWord() — the index itself has
    // no live-removal (only insertion; see insert()/walk()), so this is a
    // cheap post-filter instead of rebuilding the index. Only ever touched
    // from executor's thread, same as customEntries/loaded.
    private val excludedWords = HashSet<String>()
    private var loaded = false

    /** Off the caller's thread; posts [callback] back to the main looper. */
    fun queryTopN(prefix: String, limit: Int = 3, callback: (List<String>) -> Unit) {
        val normalized = prefix.trim().lowercase()
        if (normalized.isEmpty()) {
            cancelPendingQuery()
            callback(emptyList())
            return
        }
        executor.lookup {
            ensureLoaded()
            val candidates = imeStage("OL.ime.englishLookup") { walk(normalized) }
            val ranked = candidates
                .asSequence()
                .filter { it.word !in excludedWords }
                .sortedByDescending { it.baseWeight + userFrequency.score(it.word) }
                .map { it.word }
                .distinct()
                .take(limit)
                .toList()
            Handler(Looper.getMainLooper()).post { callback(ranked) }
        }
    }

    /** True only for a word the user's own typing added (see recordCommit()) — the bundled base dictionary isn't user-removable. */
    fun isCustomWord(word: String): Boolean = userFrequency.hasCustomWord(word)

    /**
     * "Forget" a word this keyboard only knows because the user typed it
     * once (long-press on an English candidate — see
     * OpenLessImeService.forgetEnglishCandidate()). Un-marks it as custom
     * (so a future cold start's ensureLoaded() won't re-index it) and hides
     * it from this session's own suggestions immediately, without needing
     * to rebuild the index.
     */
    fun forgetCustomWord(word: String) {
        val normalized = word.trim().lowercase()
        if (normalized.isEmpty()) return
        executor.execute {
            userFrequency.removeCustomWord(normalized)
            excludedWords.add(normalized)
        }
    }

    /**
     * Call once a word is actually committed (typed to completion and
     * followed by a boundary, or tapped from the candidate bar) — boosts its
     * ranking for next time, and — if it wasn't already indexed at all —
     * inserts it as an implicit custom word so future prefixes of it can
     * find it, which is what makes "user custom words" work without a
     * separate explicit add step.
     */
    fun recordCommit(word: String) {
        val normalized = word.trim().lowercase()
        if (normalized.length < 2) return
        executor.execute {
            ensureLoaded()
            userFrequency.record(normalized)
            if (normalized !in customIndexed && dictionary?.contains(normalized) != true) {
                userFrequency.addCustomWord(normalized)
                insert(normalized, CUSTOM_WORD_BASE_WEIGHT)
            }
        }
    }

    /** Drops a lookup that has not started yet (its result would be stale). */
    fun cancelPendingQuery() = executor.cancelPending()

    fun shutdown() {
        cancelPendingQuery()
        executor.shutdown()
    }

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            dictionary = runCatching { EnglishDictionary.open(appContext) }
                .onFailure { android.util.Log.w("OpenLessEnglish", "english.bin unavailable", it) }
                .getOrNull()
            // User-added custom words from a previous session are re-added
            // on every fresh load, not just remembered as a set.
            runCatching {
                userFrequency.customWords().forEach { word -> insert(word, CUSTOM_WORD_BASE_WEIGHT) }
            }
            loaded = true
        }
    }

    /** Adds a custom word unless it is already known (bundled or custom). */
    private fun insert(word: String, baseWeight: Int) {
        if (dictionary?.contains(word) == true || !customIndexed.add(word)) return
        customEntries += Entry(word, baseWeight)
    }

    /**
     * The prefix's bundled words, then custom words with that prefix, capped
     * at NODE_TOP_N together — the old trie node's list. Frequencies in the
     * source span many orders of magnitude; bucketWeight() keeps baseWeight
     * comparable in scale to userFrequency's score().
     */
    private fun walk(prefix: String): List<Entry> {
        val bundled = dictionary?.top(prefix)?.map { (word, count) -> Entry(word, bucketWeight(count)) } ?: emptyList()
        if (bundled.size >= NODE_TOP_N || customEntries.isEmpty()) return bundled
        return bundled + customEntries.asSequence().filter { it.word.startsWith(prefix) }.take(NODE_TOP_N - bundled.size)
    }

    /** Roughly log-scaled: millions -> ~140, thousands -> ~90, hundreds -> ~60. */
    private fun bucketWeight(rawCount: Int): Int = (kotlin.math.ln(rawCount.toDouble()) * 10).toInt()

    private companion object {
        const val NODE_TOP_N = 20
        const val CUSTOM_WORD_BASE_WEIGHT = 70
    }
}

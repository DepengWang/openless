package com.openless.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.LinkedHashMap
import java.util.concurrent.Executors

/** Independent confirmed-text -> phrase predictor; it never reads stroke codes. */
internal class StrokePhraseRepository(context: Context) {
    data class Candidate(val text: String, val baseWeight: Int, val matchedPrefix: String)


    private val appContext = context.applicationContext
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "openless-phrase-query").apply { isDaemon = true }
    }
    // [LOCAL-ONLY] The compiled, memory-mapped phrase dictionary (phrases.bin,
    // see ImeDictionaryFiles.kt): per phrase prefix, what used to be that trie
    // node's top phrases. Null when it could not be opened (no associations).
    @Volatile private var dictionary: PhraseDictionary? = null
    private val cache = object : LinkedHashMap<String, List<Candidate>>(CACHE_SIZE, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Candidate>>?) = size > CACHE_SIZE
    }
    private var loaded = false

    /**
     * [LOCAL-ONLY] Maps phrases.bin off the main thread (the first launch after
     * an update also extracts it from the APK once); mapping itself is cheap.
     */
    fun preloadAsync() {
        executor.execute { ensureLoaded() }
    }

    fun searchAsync(prefix: String, callback: (List<Candidate>) -> Unit) {
        if (prefix.isEmpty()) return callback(emptyList())
        executor.execute {
            val startedAt = android.os.SystemClock.elapsedRealtime()
            ensureLoaded()
            val result = rankAssociations(findLongestSuffix(prefix)) {
                userFrequency.score(it.matchedPrefix.ifEmpty { prefix }, it.text)
            }
            // Temporary-diagnostic-grade, not removed after: cheap (one
            // log line per commit) and directly answers "is this slow
            // because of the cold trie build, the query itself, or is it
            // not finding anything at all" without guessing — see
            // openless-all/android README for how to read it via
            // logcat while reproducing a report of slow/missing
            // associations.
            android.util.Log.d(
                "OpenLessPhrase",
                "query prefix=\"$prefix\" results=${result.size} elapsed=${android.os.SystemClock.elapsedRealtime() - startedAt}ms",
            )
            Handler(Looper.getMainLooper()).post { callback(result) }
        }
    }

    /** Records that `candidate` was committed after `context`, off the caller's thread. */
    fun recordUsage(context: String, candidate: String) {
        executor.execute { userFrequency.record(context, candidate) }
    }

    /** Records completed associations across one or more successful editor commits. */
    fun recordTypedContinuation(continuations: List<TypedContinuation>) {
        if (continuations.isEmpty()) return
        executor.execute {
            ensureLoaded()
            continuations.mapNotNull { typedContinuation(it.contextBefore, it.word, ::find) }
                .distinctBy { it.matchedPrefix to it.text }
                .forEach { userFrequency.record(it.matchedPrefix, it.text) }
        }
    }

    /**
     * [LOCAL-ONLY] What usually follows [context]: the association phrases'
     * remaining text, by corpus weight. Blocking and thread-safe (the
     * dictionary is read-only and find() caches under a lock), for a
     * candidate worker thread.
     */
    fun continuationsBlocking(context: String): List<String> {
        if (context.isEmpty()) return emptyList()
        ensureLoaded()
        return findLongestSuffix(context).map { it.text.removePrefix(it.matchedPrefix) }.filter { it.isNotEmpty() }
    }

    /** [continuationsBlocking] then [promoteByContext] on this repository's thread; [callback] on the main thread. */
    fun rankByContextAsync(context: String, rows: List<String>, callback: (List<String>) -> Unit) {
        if (context.isEmpty() || rows.size < 3) return callback(rows)
        executor.execute {
            val ranked = runCatching { promoteByContext(rows, continuationsBlocking(context)) }.getOrDefault(rows)
            Handler(Looper.getMainLooper()).post { callback(ranked) }
        }
    }

    fun shutdown() = executor.shutdownNow()

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val startedAt = android.os.SystemClock.elapsedRealtime()
            dictionary = runCatching { PhraseDictionary.open(appContext) }
                .onFailure { android.util.Log.w("OpenLessPhrase", "phrases.bin unavailable, associations off", it) }
                .getOrNull()
            loaded = true
            android.util.Log.i(
                "OpenLessPhrase",
                "phrases.bin mapped=${dictionary != null} elapsed=${android.os.SystemClock.elapsedRealtime() - startedAt}ms",
            )
        }
    }

    /**
     * Memoized per suffix length actually tried, not per full (rolling)
     * caller-supplied prefix — findLongestSuffix() below tries decreasing
     * suffix lengths of `prefix` until one matches, and during continuous
     * typing the full rolling prefix is different on almost every call
     * while its trailing few characters (the substrings actually looked up
     * here) recur constantly, so caching at this level is what actually
     * gets hit. Behavior is unchanged either way — this only memoizes each
     * find() call findLongestSuffix() would have made anyway, in the same
     * longest-first order.
     */
    private fun find(prefix: String): List<Candidate> {
        synchronized(cache) { cache[prefix] }?.let { return it }
        val result = (dictionary?.top(prefix) ?: emptyList()).map { it.copy(matchedPrefix = prefix) }
        synchronized(cache) { cache[prefix] = result }
        return result
    }

    private fun findLongestSuffix(prefix: String): List<Candidate> = longestSuffixExtensions(prefix, ::find)

    private companion object {
        // Bumped from 64 now that the cache is keyed by short trailing
        // substrings (bounded cardinality — common 1-3 character endings)
        // instead of the full rolling context, so it holds far more useful
        // distinct entries for the same memory budget.
        const val CACHE_SIZE = 256
    }

    private val userFrequency = StrokeUserFrequency.associations(context)
}

/**
 * Association candidates for [context]: the phrases under its longest
 * trailing substring that [lookup] knows, minus the phrase that substring
 * already completes. Every phrase sits in the trie node of its own last
 * character too, so once a whole phrase is on screen the lookup returns it
 * again — a candidate with nothing left to commit, which tapping can't
 * clear. When that phrase is all there is, the result is empty rather than
 * a retry with a shorter substring: the row should clear, not jump to
 * phrases that only share the last character or two.
 */
internal fun longestSuffixExtensions(
    context: String,
    lookup: (String) -> List<StrokePhraseRepository.Candidate>,
): List<StrokePhraseRepository.Candidate> {
    for (length in context.length downTo 1) {
        val result = lookup(context.takeLast(length))
        if (result.isNotEmpty()) return result.filter { it.text != it.matchedPrefix }
    }
    return emptyList()
}

/**
 * Order for the association row: phrases the user has picked before (a
 * positive [userScore]) first, by that score, then the rest by corpus
 * weight. Corpus weights run from 1 to several hundred thousand while a
 * user score stays in the hundreds, so adding the two — the old order —
 * let a habit move only rare phrases; same reasoning as the stroke
 * candidate order in StrokeInputRepository.searchAsync().
 */
internal fun rankAssociations(
    candidates: List<StrokePhraseRepository.Candidate>,
    userScore: (StrokePhraseRepository.Candidate) -> Double,
): List<StrokePhraseRepository.Candidate> = candidates
    .map { it to userScore(it) }
    .sortedWith(
        compareByDescending<Pair<StrokePhraseRepository.Candidate, Double>> { it.second }
            .thenByDescending { it.first.baseWeight },
    )
    .map { it.first }

/** The association offered for [contextBefore] that [word], typed right after it, completes exactly — or null. */
internal fun typedContinuation(
    contextBefore: String,
    word: String,
    lookup: (String) -> List<StrokePhraseRepository.Candidate>,
): StrokePhraseRepository.Candidate? =
    longestSuffixExtensions(contextBefore, lookup).firstOrNull { it.text == it.matchedPrefix + word }

internal data class TypedContinuation(val contextBefore: String, val word: String)

/** Main-thread commit boundaries; background lookups receive immutable snapshots. */
internal class TypedContinuationHistory {
    private var expectedContext: String? = null
    private var continuations = emptyList<TypedContinuation>()

    fun reset() {
        expectedContext = null
        continuations = emptyList()
    }

    fun advance(contextBefore: String, word: String): List<TypedContinuation> {
        if (word.isEmpty()) return emptyList()
        if (contextBefore != expectedContext) reset()
        val starts = continuations + if (contextBefore.isNotEmpty()) {
            listOf(TypedContinuation(contextBefore, ""))
        } else emptyList()
        continuations = starts.map { it.copy(word = it.word + word) }
            .filter { it.word.length < StrokeInputController.MAX_ASSOCIATION_CONTEXT }
        expectedContext = (contextBefore + word).takeLast(StrokeInputController.MAX_ASSOCIATION_CONTEXT)
        return continuations
    }
}

/**
 * [LOCAL-ONLY, idea from mainline's RimePrediction] Typed candidates in the
 * order the text before the caret suggests: rows that start one of
 * [continuations] (best first) move up, the rest keep their order. The first
 * row stays first because Space commits it; only the first [window] rows are
 * looked at.
 */
internal fun promoteByContext(rows: List<String>, continuations: List<String>, window: Int = 30): List<String> {
    if (rows.size < 3 || continuations.isEmpty()) return rows
    val head = rows.take(window)
    fun rank(row: String): Int {
        if (row.isEmpty()) return Int.MAX_VALUE
        val index = continuations.indexOfFirst { it.startsWith(row) }
        return if (index < 0) Int.MAX_VALUE else index
    }
    val rest = head.drop(1).withIndex()
        .sortedWith(compareBy<IndexedValue<String>>({ rank(it.value) }, { it.index }))
        .map { it.value }
    return head.take(1) + rest + rows.drop(window)
}

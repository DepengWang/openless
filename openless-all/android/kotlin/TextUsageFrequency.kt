package com.openless.app

import android.content.Context
import java.util.concurrent.Executors
import kotlin.math.exp
import kotlin.math.ln

/**
 * [LOCAL-ONLY] How often you use a Chinese character or word, whatever you
 * typed it with (pinyin, strokes, voice). Keyed by the text alone, so the
 * three inputs can share it even though their codes differ.
 *
 * It is only a tie-breaker: a candidate moves up at most [MAX_LIFT] places
 * (see [liftByUsage]). What you picked for one exact code (Rime's pinyin user
 * dictionary, [StrokeUserFrequency]) still ranks first, and the dictionary's
 * own order still decides everything else.
 */
internal class TextUsageFrequency private constructor(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(STORE, Context.MODE_PRIVATE)
    private val cache = FrequencyStampCache.of(context, STORE)

    /** 0 when never used. A cache lookup; call off the main thread the first time (it loads the store). */
    fun score(text: String, now: Long = System.currentTimeMillis()): Double {
        val stamp = cache.get(text) ?: return 0.0
        val ageDays = (now - stamp.lastUsedMs).coerceAtLeast(0L).toDouble() / MILLIS_PER_DAY
        return ln(1.0 + stamp.count) * COUNT_WEIGHT + exp(-ageDays / RECENCY_HALF_LIFE_DAYS) * RECENCY_WEIGHT
    }

    /** A word typed with pinyin or strokes: the word and each of its characters. Off the caller's thread. */
    fun recordTyped(text: String) = record(typedUsageUnits(text))

    /** Dictated text: its characters only (no word boundaries are known). Off the caller's thread. */
    fun recordDictated(text: String) = record(dictatedUsageUnits(text))

    private fun record(units: Collection<String>) {
        if (units.isEmpty()) return
        writer.execute {
            OpenLessMigrationState.learn {
                val now = System.currentTimeMillis()
                var added = false
                val edit = preferences.edit()
                for (unit in units) {
                    val previous = cache.get(unit)
                    if (previous == null) added = true
                    val stamp = FrequencyStampCache.Stamp((previous?.count ?: 0) + 1, now)
                    edit.putString(unit, "${stamp.count},$now")
                    cache.put(unit, stamp)
                }
                edit.apply()
                if (added && cache.all().size > MAX_ENTRIES) trim()
            }
        }
    }

    /** Past the cap, the least recently used go, down to 90% of it. */
    private fun trim() {
        val all = cache.all()
        val removeCount = all.size - StrokeUserFrequency.trimTarget(MAX_ENTRIES)
        if (removeCount <= 0) return
        val oldest = all.entries.sortedBy { it.value.lastUsedMs }.take(removeCount).map { it.key }
        preferences.edit().apply { oldest.forEach { remove(it) } }.apply()
        cache.invalidate()
    }

    fun size(): Int = cache.all().size

    fun capacity(): Int = MAX_ENTRIES

    /** Every entry as "text" -> "count,lastUsedMs", for the keyboard data file. */
    fun exportAll(): Map<String, String> {
        @Suppress("UNCHECKED_CAST")
        return preferences.all as Map<String, String>
    }

    /** Merges entries checked with [isValidEntry]: per entry the higher count and the later use win. */
    fun mergeAll(entries: Map<String, String>) {
        check(OpenLessMigrationState.settings {
            val current = exportAll()
            check(preferences.edit().apply {
                entries.forEach { (key, value) -> putString(key, current[key]?.let { StrokeUserFrequency.mergeStamps(it, value) } ?: value) }
            }.commit()) { "Common words save failed" }
            cache.invalidate()
            trim()
        }) { "migration_android_busy" }
    }

    companion object {
        private const val STORE = "openless_text_usage"
        private const val MAX_ENTRIES = 8000
        private const val MILLIS_PER_DAY = 86_400_000L
        // Same curve as StrokeUserFrequency: one use ~79, three ~135, seven ~190.
        private const val RECENCY_HALF_LIFE_DAYS = 30.0
        private const val COUNT_WEIGHT = 80.0
        private const val RECENCY_WEIGHT = 24.0
        /** Longest word recorded as a whole (longer typed text only adds its characters). */
        const val MAX_WORD_LENGTH = 8
        /** Most characters one dictation adds. */
        const val MAX_DICTATED_CHARS = 64

        private val writer = Executors.newSingleThreadExecutor { task ->
            Thread(task, "openless-text-usage").apply { isDaemon = true }
        }
        @Volatile private var instance: TextUsageFrequency? = null

        fun of(context: Context): TextUsageFrequency =
            instance ?: synchronized(this) { instance ?: TextUsageFrequency(context).also { instance = it } }

        /** A "text" -> "count,lastUsedMs" entry as record() writes it. */
        fun isValidEntry(key: String, value: String): Boolean =
            key.isNotEmpty() && key.codePointCount(0, key.length) <= MAX_WORD_LENGTH && key.all { isHan(it) } &&
                FrequencyStampCache.parseStamp(value)?.let { it.count > 0 && it.lastUsedMs >= 0 } == true
    }
}

private fun isHan(char: Char): Boolean = Character.UnicodeScript.of(char.code) == Character.UnicodeScript.HAN

/** Han characters of [text], each once, in order. */
private fun hanCharacters(text: String): List<String> = text.filter(::isHan).map { it.toString() }.distinct()

/** What a typed commit adds: the whole word when it is all Han and short enough, then each character. */
internal fun typedUsageUnits(text: String): List<String> {
    val chars = hanCharacters(text)
    if (chars.isEmpty()) return emptyList()
    val word = text.trim()
    val whole = word.length in 2..TextUsageFrequency.MAX_WORD_LENGTH && word.all(::isHan)
    return (if (whole) listOf(word) else emptyList()) + chars
}

/** What a dictation adds: its distinct Han characters, at most [TextUsageFrequency.MAX_DICTATED_CHARS]. */
internal fun dictatedUsageUnits(text: String): List<String> = hanCharacters(text).take(TextUsageFrequency.MAX_DICTATED_CHARS)

/**
 * Moves each candidate up by its usage: one place per [unit] of score, at most
 * [maxLift] places. The first [fixedHead] stay where they are (pinyin's first
 * candidate is what Space commits). A lifted candidate goes in front of the one
 * whose place it takes; equal moves keep their order.
 */
internal fun <T> liftByUsage(
    items: List<T>,
    fixedHead: Int = 0,
    maxLift: Int = MAX_LIFT,
    unit: Double = LIFT_UNIT,
    scoreOf: (T) -> Double,
): List<T> {
    if (items.size <= fixedHead + 1) return items
    val head = items.take(fixedHead)
    val tail = items.drop(fixedHead)
    var moved = false
    val ranked = tail.mapIndexed { index, item ->
        val lift = minOf(maxLift, (scoreOf(item) / unit).toInt()).coerceAtLeast(0)
        if (lift > 0 && index > 0) moved = true
        Triple(item, index, lift)
    }
    if (!moved) return items
    return head + ranked
        .sortedWith(compareBy<Triple<T, Int, Int>>({ it.second - it.third }, { -it.third }, { it.second }))
        .map { it.first }
}

/** At most this many places up (see [liftByUsage]). */
internal const val MAX_LIFT = 3
/** Score per place: one use lifts by one, about three uses by two, seven by three. */
internal const val LIFT_UNIT = 60.0

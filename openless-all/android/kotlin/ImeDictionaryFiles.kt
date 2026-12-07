package com.openless.app

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.IntBuffer
import java.nio.LongBuffer
import java.nio.channels.FileChannel

/*
 * [LOCAL-ONLY] Memory-mapped stroke, phrase and English dictionaries.
 *
 * android/scripts/compile-ime-dictionaries.mjs compiles the TSVs at build time
 * into sorted arrays (layout documented there). At runtime the file is mapped,
 * not parsed: only the pages a query touches are read in, and the OS can drop
 * them again under memory pressure without killing the process. The old
 * loaders built the same data as ~130MB of Java objects at every IME start.
 */

/** One compiled dictionary file: its sections as typed views over a mapped buffer. */
internal class ImeDictFile(buffer: ByteBuffer, expectedKind: Int) {
    private val body: ByteBuffer
    private val offsets: IntArray
    private val lengths: IntArray

    init {
        val all = buffer.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        require(MAGIC.indices.all { all.get(it) == MAGIC[it].code.toByte() }) { "not an OpenLess dictionary" }
        require(all.getInt(4) == expectedKind) { "unexpected dictionary kind" }
        val bodyLength = all.getInt(16)
        require(all.capacity() >= HEADER_SIZE + bodyLength) { "truncated dictionary" }
        body = all.window(HEADER_SIZE, HEADER_SIZE + bodyLength)
        val count = body.getInt(0)
        offsets = IntArray(count) { body.getInt(4 + it * 8) }
        lengths = IntArray(count) { body.getInt(8 + it * 8) }
    }

    private fun section(index: Int): ByteBuffer = body.window(offsets[index], offsets[index] + lengths[index])

    fun ints(index: Int): IntBuffer = section(index).asIntBuffer()
    fun longs(index: Int): LongBuffer = section(index).asLongBuffer()
    fun chars(index: Int): CharBuffer = section(index).asCharBuffer()

    /** A string table stored as two sections: UTF-16 offsets, then the characters. */
    fun strings(index: Int) = StringTable(ints(index), chars(index + 1))

    companion object {
        const val MAGIC = "OLD1"
        const val HEADER_SIZE = 24
        const val KIND_STROKE = 1
        const val KIND_PHRASE = 2
        const val KIND_ENGLISH = 3

        fun map(file: File): ByteBuffer = RandomAccessFile(file, "r").use { raf ->
            raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, raf.length())
        }

        /**
         * Maps assets/[name], extracting it once to files/ime-dict first: the
         * asset is stored compressed in the APK and cannot be mapped there.
         * Re-extracted when the APK's copy differs (new build), judged by the
         * header, which carries a hash of the content.
         */
        fun mapAsset(context: Context, name: String): ByteBuffer {
            val header = ByteArray(HEADER_SIZE)
            context.assets.open(name).use { input ->
                var read = 0
                while (read < HEADER_SIZE) {
                    val n = input.read(header, read, HEADER_SIZE - read)
                    require(n > 0) { "truncated asset $name" }
                    read += n
                }
            }
            val expectedSize = HEADER_SIZE + ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN).getInt(16).toLong()
            val dir = File(context.filesDir, "ime-dict").apply { mkdirs() }
            val target = File(dir, name)
            val current = target.takeIf { it.length() == expectedSize }?.let { file ->
                RandomAccessFile(file, "r").use { raf -> ByteArray(HEADER_SIZE).also { raf.readFully(it) } }
            }
            if (current == null || !current.contentEquals(header)) {
                val temp = File(dir, "$name.tmp")
                context.assets.open(name).use { input -> temp.outputStream().use { input.copyTo(it, 1 shl 16) } }
                require(temp.length() == expectedSize) { "incomplete extraction of $name" }
                if (!temp.renameTo(target)) {
                    target.delete()
                    require(temp.renameTo(target)) { "cannot install $name" }
                }
            }
            return map(target)
        }
    }
}

/**
 * [from, to) of this buffer as its own little-endian buffer. Goes through
 * java.nio.Buffer: ByteBuffer.position(int)/limit(int) only return ByteBuffer
 * on newer runtimes, and calling that overload crashes older Android.
 */
private fun ByteBuffer.window(from: Int, to: Int): ByteBuffer {
    val copy = duplicate()
    (copy as java.nio.Buffer).position(from)
    (copy as java.nio.Buffer).limit(to)
    return copy.slice().order(ByteOrder.LITTLE_ENDIAN)
}

/** Sorted-or-not table of strings; [find] needs it sorted by UTF-16 code unit. */
internal class StringTable(private val offsets: IntBuffer, private val chars: CharBuffer) {
    val size: Int get() = offsets.limit() - 1

    operator fun get(index: Int): String {
        val start = offsets.get(index)
        val end = offsets.get(index + 1)
        val out = CharArray(end - start)
        for (i in out.indices) out[i] = chars.get(start + i)
        return String(out)
    }

    /** Index of [key], or -1. Same ordering as String.compareTo(). */
    fun find(key: String): Int {
        var low = 0
        var high = size - 1
        while (low <= high) {
            val mid = (low + high) ushr 1
            val cmp = compareAt(mid, key)
            when {
                cmp < 0 -> low = mid + 1
                cmp > 0 -> high = mid - 1
                else -> return mid
            }
        }
        return -1
    }

    private fun compareAt(index: Int, key: String): Int {
        val start = offsets.get(index)
        val length = offsets.get(index + 1) - start
        val n = minOf(length, key.length)
        for (i in 0 until n) {
            val diff = chars.get(start + i) - key[i]
            if (diff != 0) return diff
        }
        return length - key.length
    }
}

/**
 * The compiled stroke dictionary: what StrokeInputRepository used to keep as
 * three in-memory maps (prefix buckets, corpus frequency, codes per character).
 */
internal class StrokeDictionary(file: ImeDictFile) {
    private val entryChars = file.strings(0)
    private val entryCodes = file.strings(2)
    private val bucketKeys = file.strings(4)
    private val bucketStart = file.ints(6)
    private val bucketItems = file.ints(7)
    private val charKeys = file.strings(8)
    private val charFrequency = file.longs(10)
    private val charStart = file.ints(11)
    private val charItems = file.ints(12)

    /** Entries whose code starts with [key] (at most 4 strokes, or ""), in corpus-frequency order. */
    fun bucket(key: String): List<Pair<String, String>> {
        val index = bucketKeys.find(key)
        if (index < 0) return emptyList()
        val start = bucketStart.get(index)
        val end = bucketStart.get(index + 1)
        // A view, decoded per element: queries stop as soon as the row is full.
        return object : AbstractList<Pair<String, String>>() {
            override val size: Int get() = end - start
            override fun get(index: Int): Pair<String, String> {
                val entry = bucketItems.get(start + index)
                return entryChars[entry] to entryCodes[entry]
            }
        }
    }

    /** Corpus frequency of [char]; 0 when the corpus has none, null when it is not in the dictionary. */
    fun frequencyOf(char: String): Long? = charKeys.find(char).takeIf { it >= 0 }?.let { charFrequency.get(it) }

    /** Every stroke code of [char], in dictionary order, or null when it is not in the dictionary. */
    fun codesOf(char: String): List<String>? {
        val index = charKeys.find(char)
        if (index < 0) return null
        return (charStart.get(index) until charStart.get(index + 1)).map { entryCodes[charItems.get(it)] }
    }

    companion object {
        const val ASSET = "stroke.bin"
        fun open(context: Context) = StrokeDictionary(ImeDictFile(ImeDictFile.mapAsset(context, ASSET), ImeDictFile.KIND_STROKE))
    }
}

/**
 * The compiled phrase-association dictionary: for every prefix of every phrase
 * (what used to be a trie node), its top phrases by corpus weight.
 */
internal class PhraseDictionary(file: ImeDictFile) {
    private val phrases = file.strings(0)
    private val weights = file.ints(2)
    private val nodeKeys = file.strings(3)
    private val topStart = file.ints(5)
    private val topItems = file.ints(6)

    /** The node's top phrases for [prefix], or an empty list when no phrase starts with it. */
    fun top(prefix: String): List<StrokePhraseRepository.Candidate> {
        val index = nodeKeys.find(prefix)
        if (index < 0) return emptyList()
        return (topStart.get(index) until topStart.get(index + 1)).map {
            val phrase = topItems.get(it)
            StrokePhraseRepository.Candidate(phrases[phrase], weights.get(phrase), "")
        }
    }

    companion object {
        const val ASSET = "phrases.bin"
        fun open(context: Context) = PhraseDictionary(ImeDictFile(ImeDictFile.mapAsset(context, ASSET), ImeDictFile.KIND_PHRASE))
    }
}

/**
 * The compiled English word list: for every prefix of every word (what used
 * to be an EnglishCandidateProvider trie node), its first 20 words in
 * frequency order, with their raw corpus counts.
 */
internal class EnglishDictionary(file: ImeDictFile) {
    private val words = file.strings(0)
    private val counts = file.ints(2)
    private val sortedWords = file.strings(3)
    private val nodeKeys = file.strings(5)
    private val topStart = file.ints(7)
    private val topItems = file.ints(8)

    operator fun contains(word: String): Boolean = sortedWords.find(word) >= 0

    /** (word, raw count) for [prefix], or an empty list when no word starts with it. */
    fun top(prefix: String): List<Pair<String, Int>> {
        val index = nodeKeys.find(prefix)
        if (index < 0) return emptyList()
        return (topStart.get(index) until topStart.get(index + 1)).map {
            val word = topItems.get(it)
            words[word] to counts.get(word)
        }
    }

    companion object {
        const val ASSET = "english.bin"
        fun open(context: Context) = EnglishDictionary(ImeDictFile(ImeDictFile.mapAsset(context, ASSET), ImeDictFile.KIND_ENGLISH))
    }
}

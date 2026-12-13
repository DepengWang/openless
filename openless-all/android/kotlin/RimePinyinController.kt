package com.openless.app

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The common Rime engine owns composition; the host owns target-editor writes. */
internal class RimePinyinController(
    context: Context,
    // [LOCAL-ONLY] What usually follows a text (StrokePhraseRepository); called on the Rime worker.
    private val continuations: (String) -> List<String> = { emptyList() },
) {
    private val context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val worker = RimeTaskQueue.executor
    private val cloudWorker = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0L
    @Volatile private var requestId = 0L
    @Volatile private var learning = false
    @Volatile private var encoding = ""
    // [LOCAL-ONLY] The letters as typed, case kept (Rime itself only sees
    // lowercase). Lines up with the letters of [encoding] by position; shown
    // in the encoding bar and used when Enter commits the raw input.
    @Volatile private var typedLetters = ""
    @Volatile private var candidates: List<String> = emptyList()
    @Volatile private var cloudChoices: Set<String> = emptySet()
    @Volatile private var candidateRevision = 0L
    private var session = ""
    private var sessionGeneration = 0L
    private var pending = ""
    private var pendingLiteral = ""
    private var commit: (String) -> Boolean = { false }
    private val confirmedText = StringBuilder()
    val associationLearning = TypedContinuationHistory()
    private var associationEpoch = 0L
    fun bindCommit(handler: (String) -> Boolean) { commit = handler }
    fun currentEncoding(): String = encoding
    /** [LOCAL-ONLY] [currentEncoding] with each letter in the case it was typed. */
    fun currentEncodingAsTyped(): String = applyTypedCase(encoding, typedLetters)
    fun isEmpty(): Boolean = encoding.isEmpty()
    fun setLearningAllowed(allowed: Boolean) { learning = allowed; clear(); resetAssociationContext() }
    fun refresh(update: (List<String>) -> Unit) { submit("state", "", update) }
    private fun deliver(text: String, epoch: Long): Boolean = onEditor(epoch) { commit(text) }
    private fun onEditor(epoch: Long, action: () -> Boolean): Boolean {
        val ready = CountDownLatch(1)
        val delivery = AtomicInteger(0) // waiting, executing, complete, cancelled
        var accepted = false
        if (!main.post {
            if (!delivery.compareAndSet(0, 1)) { ready.countDown(); return@post }
            try { if (epoch == generation) accepted = imeStage("OL.ime.editor") { runCatching(action).getOrDefault(false) } }
            finally { delivery.set(2); ready.countDown() }
        }) return false
        if (!ready.await(5, TimeUnit.SECONDS)) {
            if (delivery.compareAndSet(0, 3)) return false
            // A write already executing must finish before allowing a retry.
            ready.await()
        }
        return accepted && epoch == generation
    }
    private fun submit(operation: String, argument: String, update: (List<String>) -> Unit, emptyAction: (() -> Unit)? = null) {
        val epoch = generation
        val typedAtSubmit = typedLetters
        val contextAtSubmit = if (learning && OpenLessAndroidPreferences.strokeAssociationEnabled(context)) confirmedText.toString() else ""
        val revision = ++requestId
        val queueTraced = imeQueueBegin("OL.ime.queue", revision.toInt())
        worker.execute {
            imeQueueEnd("OL.ime.queue", revision.toInt(), queueTraced)
            try {
                if (epoch != generation) return@execute
                OpenLessRime.initialize(context)
                // A dictionary import/export or a fuzzy-pinyin redeploy closed every native session.
                if (session.isNotEmpty() && sessionGeneration != OpenLessRime.sessionGeneration) {
                    // A failed editor write still belongs to this editor even if
                    // maintenance closed the native session before its retry.
                    session = ""
                }
                if (session.isEmpty()) {
                    sessionGeneration = OpenLessRime.sessionGeneration
                    session = OpenLessRime.request("create", "", if (learning) "learning" else "private").getString("session")
                }
                if (pending.isNotEmpty()) {
                    check(deliver(pending, epoch)) { "Editor write failed" }
                    OpenLessRime.request("ack", session); pending = ""
                }
                if (pendingLiteral.isNotEmpty()) {
                    check(deliver(pendingLiteral, epoch)) { "Editor write failed" }
                    pendingLiteral = ""
                }
                // Inspect the native composition on the worker, after all earlier keys.
                // UI snapshots may lag behind fast typing or an in-flight commit.
                var state = imeStage("OL.ime.state") { OpenLessRime.request("state", session) }
                val composing = state.optString("input").isNotEmpty()
                val nativeOperation = when (operation) {
                    "backspace", "space", "confirmFirst", "commitRaw" -> if (composing) "key" else "state"
                    "literal" -> if (argument == "'" && composing) "key" else "confirm"
                    else -> operation
                }
                val nativeArgument = when (operation) {
                    "backspace" -> "65288"
                    "space", "confirmFirst" -> "32"
                    // express_editor binds Return to commit_raw_input: the typed letters as-is.
                    "commitRaw" -> "65293"
                    "literal" -> if (argument == "'" && composing) "39" else argument
                    else -> argument
                }
                if (!composing && operation in listOf("backspace", "space", "confirmFirst", "commitRaw")) {
                    if (operation == "space") check(deliver(" ", epoch)) { "Editor write failed" }
                    else check(onEditor(epoch) { emptyAction?.invoke(); true }) { "Editor unavailable" }
                } else {
                    state = imeStage("OL.ime.operation") { OpenLessRime.request(nativeOperation, session, nativeArgument) }
                }
                if (operation == "literal" && nativeOperation == "confirm") pendingLiteral = argument
                pending = state.optString("commit")
                // [LOCAL-ONLY] Enter commits the raw letters in the case they were typed.
                if (operation == "commitRaw" && pending.isNotEmpty()) pending = applyTypedCase(pending, typedAtSubmit)
                if (pending.isNotEmpty()) {
                    check(deliver(pending, epoch)) { "Editor write failed" }
                    state = OpenLessRime.request("ack", session); pending = ""
                }
                if (pendingLiteral.isNotEmpty()) {
                    check(deliver(pendingLiteral, epoch)) { "Editor write failed" }
                    pendingLiteral = ""
                }
                if (epoch != generation || revision != requestId) return@execute
                state = imeStage("OL.ime.candidates") { OpenLessRime.request("candidates", session) }
                val input = state.optString("input")
                val rows = state.optJSONArray("candidates")
                val result = if (rows == null) emptyList() else (0 until rows.length()).map { rows.getString(it) }
                val displayed = imeStage("OL.ime.usageOrder") { displayOrder(result, contextAtSubmit) }
                main.post {
                    if (epoch != generation || revision != requestId) return@post
                    // candidates keeps Rime's order: selection goes by its index.
                    encoding = input; candidates = result; cloudChoices = emptySet()
                    typedLetters = applyTypedCase(input.filter { it.isLetter() }, typedLetters)
                    candidateRevision = state.optLong("revision")
                    imeStage("OL.ime.renderCandidates") { update(displayed) }
                    scheduleCloud(input, displayed, epoch, revision, update)
                }
            } catch (error: Throwable) {
                Log.e("OpenLessRime", "engine request failed: ${error.javaClass.simpleName}")
                // Retain the native composition on a rejected stale selection or
                // failed editor write, rather than presenting an empty candidate bar.
                runCatching {
                    val state = OpenLessRime.request("candidates", session)
                    val rows = state.getJSONArray("candidates")
                    val result = (0 until rows.length()).map { rows.getString(it) }
                    main.post {
                        if (epoch == generation && revision == requestId) {
                            encoding = state.optString("input"); candidates = result
                            typedLetters = applyTypedCase(encoding.filter { it.isLetter() }, typedLetters)
                            candidateRevision = state.optLong("revision"); update(result)
                        }
                    }
                }
            }
        }
    }
    /**
     * [LOCAL-ONLY] What the bar shows: Rime's order, with characters and words
     * you use with any input (TextUsageFrequency) lifted a few places. The
     * first stays first, since Space commits Rime's first. Worker thread.
     */
    private fun displayOrder(result: List<String>, contextBefore: String): List<String> {
        val byUsage = if (!learning || !OpenLessAndroidPreferences.strokeUsageEnabled(context)) result else {
            val usage = TextUsageFrequency.of(context)
            val window = result.take(USAGE_WINDOW)
            liftByUsage(window, fixedHead = 1) { usage.score(it) } + result.drop(USAGE_WINDOW)
        }
        // [LOCAL-ONLY] Then what the text before the caret suggests (first stays first).
        if (contextBefore.isEmpty() || byUsage.size < 3) return byUsage
        return runCatching { promoteByContext(byUsage, continuations(contextBefore), USAGE_WINDOW) }.getOrDefault(byUsage)
    }

    fun appendLetter(letter: Char, update: (List<String>) -> Unit) {
        typedLetters += letter
        submit("key", letter.lowercaseChar().code.toString(), update)
    }
    fun backspace(update: (List<String>) -> Unit, deleteFromEditor: () -> Unit) {
        submit("backspace", "", update, deleteFromEditor)
    }
    fun selectCandidate(text: String, update: (List<String>) -> Unit) {
        if (cloudChoices.contains(text)) {
            submit("external", "$candidateRevision@$text", update)
            return
        }
        val index = candidates.indexOf(text)
        if (index >= 0) submit("select_absolute", "$index@$candidateRevision", update)
    }
    fun space(update: (List<String>) -> Unit) { submit("space", "", update) }
    fun confirmFirst(update: (List<String>) -> Unit, emptyAction: () -> Unit) {
        submit("confirmFirst", "", update, emptyAction)
    }
    /** [LOCAL-ONLY] Enter: commits the typed letters as they are (mixed Chinese/English typing); no composition runs [emptyAction]. */
    fun commitRawInput(update: (List<String>) -> Unit, emptyAction: () -> Unit) {
        submit("commitRaw", "", update, emptyAction)
    }
    fun insertLiteral(text: String, update: (List<String>) -> Unit) { submit("literal", text, update) }
    fun clear() {
        generation++; requestId++; encoding = ""; typedLetters = ""; candidates = emptyList(); cloudChoices = emptySet()
        worker.execute {
            try { if (session.isNotEmpty()) OpenLessRime.request("destroy", session) }
            catch (_: Throwable) {} finally { session = ""; pending = ""; pendingLiteral = "" }
        }
    }
    // The input queue also belongs to other controllers and dictionary maintenance.
    fun shutdown() { clear(); cloudWorker.shutdownNow() }
    private fun cloudEnabled(): Boolean = learning && context.getSharedPreferences("openless_ime_ui", Context.MODE_PRIVATE)
        .getBoolean("cloud_pinyin_enabled", false)

    private fun scheduleCloud(input: String, local: List<String>, epoch: Long, revision: Long, update: (List<String>) -> Unit) {
        if (!cloudEnabled() || !input.matches(Regex("[a-z']{2,64}"))) return
        main.postDelayed({
            if (!cloudEnabled() || epoch != generation || revision != requestId) return@postDelayed
            cloudWorker.execute {
                if (!cloudEnabled() || epoch != generation || revision != requestId) return@execute
                val rows = runCatching {
                    val json = org.json.JSONArray(OpenLessNative.nativeCloudPinyin(input))
                    (0 until json.length()).map { json.getString(it) }.filterNot(local::contains)
                }.getOrDefault(emptyList())
                main.post {
                    if (!cloudEnabled() || epoch != generation || revision != requestId || encoding != input) return@post
                    cloudChoices = rows.toSet()
                    update(local.take(1) + rows + local.drop(1))
                }
            }
        }, 180)
    }
    fun recordCommittedText(text: String) {
        if (!learning) return
        confirmedText.append(text)
        if (confirmedText.length > StrokeInputController.MAX_ASSOCIATION_CONTEXT)
            confirmedText.delete(0, confirmedText.length - StrokeInputController.MAX_ASSOCIATION_CONTEXT)
    }
    /** What was committed just before the next commit, for StrokePhraseRepository.recordTypedContinuation(). */
    fun associationContext(): String = confirmedText.toString()
    fun resetAssociationContext() { confirmedText.clear(); associationLearning.reset(); associationEpoch++ }
    fun queryAssociations(repository: StrokePhraseRepository, update: (List<StrokePhraseRepository.Candidate>) -> Unit) {
        val text = confirmedText.toString()
        if (text.isEmpty()) { update(emptyList()); return }
        val epoch = ++associationEpoch
        repository.searchAsync(text) { result -> if (epoch == associationEpoch) update(result) }
    }
}

/** [LOCAL-ONLY] How many of Rime's candidates the usage lift looks at (see displayOrder()). */
private const val USAGE_WINDOW = 30

/**
 * [LOCAL-ONLY] [raw] (Rime's lowercase input or commit) with its letters in
 * the case of [typed], matched by position among letters; separators such as
 * "'" pass through. A letter with no typed counterpart, or a different one,
 * stays as Rime gave it.
 */
internal fun applyTypedCase(raw: String, typed: String): String {
    if (typed.isEmpty()) return raw
    val out = StringBuilder(raw.length)
    var i = 0
    for (c in raw) {
        if (!c.isLetter()) { out.append(c); continue }
        val t = typed.getOrNull(i++)
        out.append(if (t != null && t.equals(c, ignoreCase = true)) t else c)
    }
    return out.toString()
}

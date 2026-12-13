package com.openless.app

import android.os.Looper
import android.widget.Toast
import com.openless.app.OpenLessImeService.Companion.QUICK_NOTE_CONFIRMATION_DELAY_MS

/**
 * What to do with a cloud-note transcript the webhook did not accept.
 *
 * The backend deletes the recording and history before the IME learns whether
 * the webhook succeeded. A failed submit therefore has to keep the text the
 * completion event already delivered, or the dictation is gone.
 */
internal enum class CloudNoteFailure {
    MissingDestination,
    Http,
    Network,
}

internal fun cloudNoteShouldRetain(text: String): Boolean = text.isNotBlank()

internal fun cloudNoteFailureDetail(failure: CloudNoteFailure, httpCode: Int = 0): Pair<String, String> {
    return when (failure) {
        CloudNoteFailure.MissingDestination ->
            "请先在设置中填写云笔记的地址和 Token" to "Add the cloud note URL and token in Settings"
        CloudNoteFailure.Http ->
            "云笔记提交失败（$httpCode）" to "Cloud note submit failed ($httpCode)"
        CloudNoteFailure.Network ->
            "云笔记提交失败，请检查网络" to "Cloud note submit failed. Check the network"
    }
}

internal fun cloudNoteFailureMessage(
    detail: Pair<String, String>,
    retained: Boolean,
    persisted: Boolean,
): Pair<String, String> {
    val (zh, en) = detail
    return when {
        persisted -> "$zh，内容已保存在键盘剪贴板" to "$en. The text was saved in the keyboard clipboard."
        retained -> "$zh，内容仅暂存在键盘剪贴板，应用重启后会丢失，请及时复制" to
            "$en. The text is only in memory in the keyboard clipboard. Copy it before the app restarts."
        else -> zh to en
    }
}

// ---- Submitting (moved from OpenLessImeService.kt; extension functions on the service) ----

/** The request owns its destination; delayed network callbacks cannot affect a later recording. */
internal fun OpenLessImeService.submitCloudNoteText(
    text: String,
    destination: Pair<String, String>?,
    requestId: Long,
    onFinished: ((success: Boolean, message: String) -> Unit)? = null,
) {
    if (text.isBlank()) {
        recording = false
        processing = false
        setState(VoicePhase.ERROR, "没有识别到文字")
        onFinished?.invoke(false, "没有识别到文字")
        return
    }
    val (url, token) = destination ?: ("" to "")
    recording = false
    processing = false
    if (url.isEmpty() || token.isEmpty()) {
        val message = reportCloudNoteFailure(requestId, text, CloudNoteFailure.MissingDestination)
        onFinished?.invoke(false, message)
        return
    }
    cloudNoteSubmitting = true
    setState(VoicePhase.THINKING, "正在提交云笔记")
    Thread {
        val mainHandler = android.os.Handler(Looper.getMainLooper())
        var connection: java.net.HttpURLConnection? = null
        try {
            val body = org.json.JSONObject().apply {
                put("token", token)
                put("content", text)
                put("client", "input_method")
            }.toString()
            connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                doOutput = true
                connectTimeout = 8000
                readTimeout = 8000
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            mainHandler.post {
                val success = code in 200..299
                val message = if (success) {
                    if (requestId == imeRequestId) {
                        setState(VoicePhase.DONE, "已提交云笔记", QUICK_NOTE_CONFIRMATION_DELAY_MS)
                    }
                    "已提交云笔记"
                } else {
                    reportCloudNoteFailure(requestId, text, CloudNoteFailure.Http, code)
                }
                onFinished?.invoke(success, message)
            }
        } catch (error: Throwable) {
            android.util.Log.w("OpenLessImeService", "cloud note webhook submit failed: ${error.javaClass.simpleName}")
            mainHandler.post {
                val message = reportCloudNoteFailure(requestId, text, CloudNoteFailure.Network)
                onFinished?.invoke(false, message)
            }
        } finally { connection?.disconnect() }
    }.start()
}

/**
 * Keeps a transcript the webhook did not accept. Core already removed the
 * recording and history, so the completion text is the only remaining copy.
 * A newer recording may own the status line; the clipboard entry still has
 * to be written, and a toast reports it without touching that session.
 */
private fun OpenLessImeService.reportCloudNoteFailure(
    requestId: Long,
    text: String,
    failure: CloudNoteFailure,
    httpCode: Int = 0,
): String {
    val retained = cloudNoteShouldRetain(text)
    val persisted = retained && OpenLessClipboardHistory.recordCopy(this, text)
    val (messageZh, messageEn) = cloudNoteFailureMessage(
        cloudNoteFailureDetail(failure, httpCode),
        retained,
        persisted,
    )
    val message = ui(messageZh, messageEn)
    if (requestId == imeRequestId) {
        setState(VoicePhase.ERROR, message)
    } else {
        OpenLessNativeNotice.makeText(this, message, Toast.LENGTH_LONG).show()
    }
    return message
}

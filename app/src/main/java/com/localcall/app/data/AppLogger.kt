package com.localcall.app.data

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

enum class PopupDisplayStep(val label: String) {
    NONE("Waiting"),
    TELECOM_SELF_MANAGED("Telecom"),
    FULL_SCREEN_INTENT("Full-screen intent"),
    DIRECT_START_ACTIVITY("Direct activity"),
    OVERLAY_WINDOW("Overlay"),
    HEADS_UP_NOTIFICATION("Heads-up notification"),
    FAILED("Blocked / failed to show")
}

data class PopupDiagnosticSnapshot(
    val lastTestCallId: String = "",
    val lastStepUsed: PopupDisplayStep = PopupDisplayStep.NONE,
    val activityDisplayed: Boolean = false,
    val latencyMs: Long? = null,
    val timestampMs: Long = 0L,
    val note: String = ""
)

/**
 * Rolling 1 MB diagnostic logger for LocalCall + dedicated 100-line LocalCallPopup trace ring buffer.
 * Async single-thread writer keeps audio, discovery, and UI threads completely non-blocking.
 */
object AppLogger {
    const val TAG_POPUP = "LocalCallPopup"
    private const val MAX_LOG_BYTES = 1_048_576L // 1 MB rolling cap
    private const val MAX_MEMORY_LINES = 150
    private const val MAX_POPUP_LINES = 100

    @Volatile
    private var logFile: File? = null

    private val writerExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LocalCallLogger").apply { isDaemon = true }
    }
    private val recentLines = ArrayDeque<String>(MAX_MEMORY_LINES + 10)
    private val popupLines = ArrayDeque<String>(MAX_POPUP_LINES + 4)
    private val timeFormat = ThreadLocal.withInitial {
        SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    }

    private val _popupLinesFlow = MutableStateFlow<List<String>>(emptyList())
    val popupLinesFlow: StateFlow<List<String>> = _popupLinesFlow.asStateFlow()

    private val _popupDiagnostics = MutableStateFlow(PopupDiagnosticSnapshot())
    val popupDiagnostics: StateFlow<PopupDiagnosticSnapshot> = _popupDiagnostics.asStateFlow()

    fun init(context: Context) {
        if (logFile != null) return
        val dir = File(context.applicationContext.filesDir, "logs")
        writerExecutor.execute {
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                logFile = File(dir, "localcall.log")
            }
        }
    }

    fun d(tag: String, message: String) {
        write("D", tag, message)
    }

    fun i(tag: String, message: String) {
        write("I", tag, message)
    }

    fun w(tag: String, message: String, tr: Throwable? = null) {
        val text = if (tr != null) "$message: ${tr.javaClass.simpleName}: ${tr.message}" else message
        write("W", tag, text)
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        val text = if (tr != null) "$message: ${tr.javaClass.simpleName}: ${tr.message}" else message
        write("E", tag, text)
    }

    fun popup(message: String, isError: Boolean = false) {
        val level = if (isError) "E" else "I"
        val line = write(level, TAG_POPUP, message)
        val snapshot = synchronized(popupLines) {
            if (popupLines.size >= MAX_POPUP_LINES) popupLines.removeFirst()
            popupLines.addLast(line)
            popupLines.toList()
        }
        _popupLinesFlow.value = snapshot
    }

    fun recordPopupOutcome(
        callId: String,
        step: PopupDisplayStep,
        activityDisplayed: Boolean,
        note: String = "",
        latencyMs: Long? = null
    ) {
        val prev = _popupDiagnostics.value
        val resolvedLatency = latencyMs ?: if (prev.lastTestCallId == callId) prev.latencyMs else null
        _popupDiagnostics.value = PopupDiagnosticSnapshot(
            lastTestCallId = callId,
            lastStepUsed = step,
            activityDisplayed = activityDisplayed,
            latencyMs = resolvedLatency,
            timestampMs = System.currentTimeMillis(),
            note = note
        )
    }

    private fun write(level: String, tag: String, message: String): String {
        runCatching {
            when (level) {
                "W" -> Log.w(tag, message)
                "E" -> Log.e(tag, message)
                "I" -> Log.i(tag, message)
                else -> Log.d(tag, message)
            }
        }
        val ts = timeFormat.get()?.format(Date()).orEmpty()
        val line = "$ts $level/$tag: $message"
        synchronized(recentLines) {
            if (recentLines.size >= MAX_MEMORY_LINES) recentLines.removeFirst()
            recentLines.addLast(line)
        }
        val target = logFile
        if (target != null) {
            writerExecutor.execute {
                appendRollingLine(target, line)
            }
        }
        return line
    }

    fun getRecentLinesSnapshot(): List<String> = synchronized(recentLines) { recentLines.toList() }

    fun getPopupLogsSnapshot(): List<String> = synchronized(popupLines) { popupLines.toList() }

    fun getLogSizeBytes(): Long = runCatching { logFile?.length() ?: 0L }.getOrDefault(0L)

    fun createShareUri(context: Context): Uri? {
        init(context)
        val appCtx = context.applicationContext
        val dir = File(appCtx.filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        val activeFile = logFile ?: File(dir, "localcall.log")
        val exportFile = File(dir, "localcall_debug_logs.txt")
        return runCatching {
            val baseText = if (activeFile.exists() && activeFile.length() > 0L) {
                activeFile.readText(Charsets.UTF_8)
            } else {
                getRecentLinesSnapshot().joinToString("\n")
                    .ifBlank { "LocalCall log started (${Date()})" }
            }
            val popupSection = buildString {
                appendLine()
                appendLine("=== Last 100 LocalCallPopup Logs ===")
                val lines = getPopupLogsSnapshot()
                if (lines.isEmpty()) {
                    appendLine("(no popup events recorded)")
                } else {
                    lines.forEach { appendLine(it) }
                }
            }
            exportFile.writeText(baseText + popupSection, Charsets.UTF_8)
            FileProvider.getUriForFile(appCtx, "${appCtx.packageName}.fileprovider", exportFile)
        }.getOrNull()
    }

    private fun appendRollingLine(file: File, line: String) {
        runCatching {
            file.parentFile?.let { if (!it.exists()) it.mkdirs() }
            if (file.exists() && file.length() > MAX_LOG_BYTES) {
                val keepBytes = (MAX_LOG_BYTES / 2L).toInt()
                val all = file.readBytes()
                val startOffset = (all.size - keepBytes).coerceAtLeast(0)
                val firstNewline = (startOffset until all.size).firstOrNull { all[it] == '\n'.code.toByte() }
                val cleanStart = if (firstNewline != null && firstNewline + 1 < all.size) firstNewline + 1 else startOffset
                FileOutputStream(file, false).use { out ->
                    out.write("--- Log rolled to stay under 1 MB ---\n".toByteArray())
                    out.write(all, cleanStart, all.size - cleanStart)
                }
            }
            FileOutputStream(file, true).use { out ->
                out.write(line.toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
            }
        }
    }
}

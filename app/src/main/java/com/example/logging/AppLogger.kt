package com.example.logging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LogLevel(val tag: String) {
    INFO("INFO"),
    SUCCESS("OK"),
    WARN("WARN"),
    ERROR("ERR")
}

data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val level: LogLevel,
    val source: String,
    val message: String
) {
    val formattedTime: String
        get() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(timestampMs))

    fun toPlainLine(): String = "[$formattedTime] [${level.tag}] [$source] $message"
}

/**
 * In-memory structured logger powering the live Logs console sheet inside Luma4K.
 */
object AppLogger {
    private const val MAX_ENTRIES = 500
    private val idCounter = AtomicLong(1L)

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    fun info(source: String, message: String) = append(LogLevel.INFO, source, message)
    fun success(source: String, message: String) = append(LogLevel.SUCCESS, source, message)
    fun warn(source: String, message: String) = append(LogLevel.WARN, source, message)
    fun error(source: String, message: String, throwable: Throwable? = null) {
        val full = if (throwable != null) {
            val detail = throwable.message ?: throwable::class.java.simpleName
            "$message — $detail"
        } else {
            message
        }
        append(LogLevel.ERROR, source, full)
    }

    private fun append(level: LogLevel, source: String, message: String) {
        val entry = LogEntry(
            id = idCounter.getAndIncrement(),
            timestampMs = System.currentTimeMillis(),
            level = level,
            source = source,
            message = message
        )
        val current = _entries.value
        val updated = if (current.size >= MAX_ENTRIES) {
            current.drop(current.size - MAX_ENTRIES + 1) + entry
        } else {
            current + entry
        }
        _entries.value = updated
    }

    fun exportPlainText(filterLevel: LogLevel? = null): String {
        val list = if (filterLevel == null) {
            _entries.value
        } else {
            _entries.value.filter { it.level == filterLevel }
        }
        return if (list.isEmpty()) "(No logs recorded)" else list.joinToString("\n") { it.toPlainLine() }
    }

    fun clear() {
        _entries.value = emptyList()
    }
}

package com.miswolf.app.diagnostics

enum class DiagnosticLevel {
    DEBUG,
    INFO,
    WARN,
    ERROR,
}

data class DiagnosticLogEntry(
    val seq: Long,
    val level: DiagnosticLevel,
    val tag: String,
    val message: String,
)

/**
 * Thread-safe fixed-capacity ring buffer logger with zero PII and zero unbounded allocation.
 */
class DiagnosticRingLogger(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0) { "DiagnosticRingLogger capacity must be > 0, got $capacity" }
    }

    private val lock = Any()
    private val buffer = arrayOfNulls<DiagnosticLogEntry>(capacity)
    private var nextSeq: Long = 1L
    private var writeIndex: Int = 0
    private var count: Int = 0

    fun log(level: DiagnosticLevel, tag: String, message: String): DiagnosticLogEntry {
        synchronized(lock) {
            val entry = DiagnosticLogEntry(
                seq = nextSeq++,
                level = level,
                tag = tag,
                message = message,
            )
            buffer[writeIndex] = entry
            writeIndex = (writeIndex + 1) % capacity
            if (count < capacity) {
                count++
            }
            return entry
        }
    }

    fun debug(tag: String, message: String): DiagnosticLogEntry =
        log(DiagnosticLevel.DEBUG, tag, message)

    fun info(tag: String, message: String): DiagnosticLogEntry =
        log(DiagnosticLevel.INFO, tag, message)

    fun warn(tag: String, message: String): DiagnosticLogEntry =
        log(DiagnosticLevel.WARN, tag, message)

    fun error(tag: String, message: String): DiagnosticLogEntry =
        log(DiagnosticLevel.ERROR, tag, message)

    /**
     * Returns retained entries in chronological order (oldest to newest).
     */
    fun snapshot(): List<DiagnosticLogEntry> = synchronized(lock) {
        if (count == 0) return emptyList()
        val result = ArrayList<DiagnosticLogEntry>(count)
        val start = if (count < capacity) 0 else writeIndex
        for (i in 0 until count) {
            val entry = buffer[(start + i) % capacity]
            if (entry != null) {
                result.add(entry)
            }
        }
        result
    }

    fun size(): Int = synchronized(lock) { count }

    fun totalWritten(): Long = synchronized(lock) { nextSeq - 1L }

    fun clear() {
        synchronized(lock) {
            for (i in 0 until capacity) {
                buffer[i] = null
            }
            writeIndex = 0
            count = 0
        }
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 256
        val shared: DiagnosticRingLogger = DiagnosticRingLogger(DEFAULT_CAPACITY)
    }
}

package com.ares.analytics.service.nt4

import com.ares.analytics.shared.models.ConsoleMessage
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bounded, backpressure-safe persistence buffer for robot console messages.
 *
 * Replaces unbounded per-line fire-and-forget DB coroutines with a fixed-capacity channel drained
 * on the existing [com.ares.analytics.service.Nt4ClientService.flushPendingFrames] cadence.
 */
internal class Nt4ConsoleRecorder(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val maxRetainedRetry: Int = MAX_RETAINED_RETRY,
) {
    private val pending = Channel<Pair<String, ConsoleMessage>>(
        capacity = capacity,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val retryQueue = ArrayDeque<Pair<String, ConsoleMessage>>()
    private val mutex = Mutex()

    fun recordIfConsoleTopic(
        normalizedName: String,
        valueElement: Any?,
        timestampMs: Long,
        sessionId: String?,
    ): ConsoleMessage? {
        val lower = normalizedName.lowercase()
        if (lower != "ares/console" && lower != "robot/console" &&
            lower != "system/print" && lower != "robot/print"
        ) {
            return null
        }
        val text = if (valueElement is kotlinx.serialization.json.JsonPrimitive) {
            valueElement.content
        } else {
            valueElement.toString()
        }
        val severity = when {
            text.contains("[ERROR]", ignoreCase = true) || text.contains("error:", ignoreCase = true) -> "ERROR"
            text.contains("[WARN]", ignoreCase = true) || text.contains("warning:", ignoreCase = true) -> "WARN"
            else -> "INFO"
        }
        val msg = ConsoleMessage(timestampMs, text, severity)
        if (sessionId != null) enqueue(sessionId, msg)
        return msg
    }

    fun enqueue(sessionId: String, message: ConsoleMessage) {
        pending.trySend(sessionId to message)
    }

    suspend fun flush(
        insertBatch: suspend (List<ConsoleMessage>, String) -> Unit,
    ): Boolean = mutex.withLock {
        while (retryQueue.size < maxRetainedRetry) {
            val next = pending.tryReceive().getOrNull() ?: break
            retryQueue.addLast(next)
        }
        while (retryQueue.isNotEmpty()) {
            val sessionId = retryQueue.first().first
            val batch = ArrayList<ConsoleMessage>(minOf(retryQueue.size, BATCH_SIZE))
            val iter = retryQueue.iterator()
            while (iter.hasNext() && batch.size < BATCH_SIZE) {
                val entry = iter.next()
                if (entry.first != sessionId) break
                batch.add(entry.second)
            }
            try {
                insertBatch(batch, sessionId)
            } catch (e: Exception) {
                e.printStackTrace()
                return@withLock false
            }
            repeat(batch.size) { retryQueue.removeFirst() }
        }
        true
    }

    companion object {
        const val DEFAULT_CAPACITY = 2_048
        const val MAX_RETAINED_RETRY = 4_096
        private const val BATCH_SIZE = 512
    }
}

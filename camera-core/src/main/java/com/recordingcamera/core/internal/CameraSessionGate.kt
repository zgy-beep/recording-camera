package com.recordingcamera.core.internal

import com.recordingcamera.core.CameraError
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class CameraSessionGate {
    private val mutex = Mutex()
    private var generation = 0L
    private var closed = false

    suspend fun <T> run(operation: suspend () -> T): T = mutex.withLock {
        if (closed) throw CameraError.SessionClosed()
        operation()
    }

    fun begin(): Long {
        if (closed) throw CameraError.SessionClosed()
        return ++generation
    }

    fun current(): Long = generation

    fun isCurrent(candidate: Long): Boolean = !closed && generation == candidate

    fun close() {
        closed = true
        generation++
    }
}

package com.recordingcamera.core.internal

import com.recordingcamera.core.CameraError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CameraSessionGateTest {

    @Test
    fun `session operations run in submission order`() = runTest {
        val gate = CameraSessionGate()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()

        val first = async {
            gate.run {
                calls += "first:start"
                firstEntered.complete(Unit)
                releaseFirst.await()
                calls += "first:end"
            }
        }
        runCurrent()
        firstEntered.await()
        val second = async { gate.run { calls += "second" } }
        runCurrent()

        assertFalse(second.isCompleted)
        releaseFirst.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("first:start", "first:end", "second"), calls)
        assertTrue(first.isCompleted)
        assertTrue(second.isCompleted)
    }

    @Test
    fun `close invalidates an operation that completes late`() = runTest {
        val gate = CameraSessionGate()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var generation = 0L

        val operation = async {
            gate.run {
                generation = gate.begin()
                entered.complete(Unit)
                release.await()
            }
        }
        runCurrent()
        entered.await()
        gate.close()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(operation.isCompleted)
        assertFalse(gate.isCurrent(generation))
        assertTrue(runCatching { gate.run { Unit } }.exceptionOrNull() is CameraError.SessionClosed)
    }
}

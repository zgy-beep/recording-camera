package com.recordingcamera.core.internal

import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CoreEventFlowTest {

    @Test
    fun `events emitted without a subscriber are not replayed`() = runTest {
        val flow = createCoreEventFlow()
        assertTrue(flow.tryEmit(event(0)))
        val received = mutableListOf<CameraCoreEvent.PhotoSaveFailed>()
        val collector = launch { flow.collect { received += it as CameraCoreEvent.PhotoSaveFailed } }
        runCurrent()

        assertTrue(flow.tryEmit(event(1)))
        advanceUntilIdle()

        assertEquals(listOf(1), received.map { it.displayName?.toInt() })
        collector.cancel()
    }

    @Test
    fun `slow subscribers retain only the newest buffered events`() = runTest {
        val flow = createCoreEventFlow()
        val received = mutableListOf<CameraCoreEvent.PhotoSaveFailed>()
        val collector = launch { flow.collect { received += it as CameraCoreEvent.PhotoSaveFailed } }
        runCurrent()

        val accepted = (0..CORE_EVENT_BUFFER_CAPACITY).map { index -> flow.tryEmit(event(index)) }
        runCurrent()

        assertTrue(accepted.all { it })
        assertEquals(
            (1..CORE_EVENT_BUFFER_CAPACITY).toList(),
            received.map { it.displayName?.toInt() },
        )
        collector.cancel()
    }

    private fun event(index: Int) = CameraCoreEvent.PhotoSaveFailed(
        displayName = index.toString(),
        error = CameraError.StorageFailed(index.toString()),
    )
}

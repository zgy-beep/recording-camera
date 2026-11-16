package com.recordingcamera.core.internal

import com.recordingcamera.core.AutoStopReason
import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.PhotoState
import com.recordingcamera.core.testing.FakeCoreStateSink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CoreStateProjectionTest {

    @Test
    fun `terminal failures remain observable in the latest state`() {
        val failures = listOf(
            CameraCoreEvent.PhotoSaveFailed("photo.jpg", CameraError.StorageFailed("photo.jpg")),
            CameraCoreEvent.VideoFailed(CameraError.Timeout("finalize recording", 100L)),
            CameraCoreEvent.SessionFailed(CameraError.Disconnected()),
        )

        failures.forEach { event ->
            val sink = FakeCoreStateSink()
            val expected = when (event) {
                is CameraCoreEvent.PhotoSaveFailed -> event.error
                is CameraCoreEvent.VideoFailed -> event.error
                is CameraCoreEvent.SessionFailed -> event.error
                else -> error("failure event expected")
            }

            sink.emit(event)

            assertSame(expected, sink.state.error)
            assertEquals(listOf(event), sink.events)
        }
    }

    @Test
    fun `non failure notifications preserve the current state`() {
        val sink = FakeCoreStateSink()
        val existing = CameraError.StorageFailed("existing.jpg")
        val event = CameraCoreEvent.VideoAutoStopped(AutoStopReason.MAX_DURATION)
        sink.update {
            it.copy(photo = PhotoState.Busy(pending = 1, queued = 1), error = existing)
        }

        sink.emit(event)

        assertSame(existing, sink.state.error)
        assertEquals(PhotoState.Busy(pending = 1, queued = 1), sink.state.photo)
        assertEquals(listOf(event), sink.events)
    }
}

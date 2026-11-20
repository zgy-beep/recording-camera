package com.recordingcamera.core.internal

import androidx.camera.core.CameraState
import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraStatus
import com.recordingcamera.core.isRecoverable
import com.recordingcamera.core.testing.FakeCoreStateSink
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraStateMonitorTest {

    @Test
    fun `binding and opening never publish READY before camera OPEN`() = runTest {
        val fixture = Fixture()
        val opened = fixture.monitor.start(1L)

        fixture.monitor.onCameraState(1L, CameraStateSnapshot(CameraStateKind.PENDING_OPEN))
        fixture.monitor.onCameraState(1L, CameraStateSnapshot(CameraStateKind.OPENING))

        assertEquals(CameraStatus.OPENING, fixture.sink.state.status)
        assertFalse(opened.isCompleted)
        fixture.monitor.onCameraState(1L, CameraStateSnapshot(CameraStateKind.OPEN))
        assertEquals(CameraStatus.READY, fixture.sink.state.status)
        assertTrue(opened.isCompleted)
    }

    @Test
    fun `an old generation cannot interrupt or complete the current opening`() = runTest {
        val fixture = Fixture()
        fixture.monitor.start(1L)
        val current = fixture.monitor.start(2L)

        fixture.monitor.onCameraState(
            1L,
            CameraStateSnapshot(CameraStateKind.ERROR, CameraState.ERROR_CAMERA_IN_USE),
        )

        assertEquals(CameraStatus.IDLE, fixture.sink.state.status)
        assertFalse(current.isCompleted)
        assertTrue(fixture.interruptions.isEmpty())
    }

    @Test
    fun `cached open and close cannot complete or interrupt a rebinding`() = runTest {
        val fixture = Fixture()
        val opened = fixture.monitor.start(7L)

        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPEN))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.CLOSED))

        assertEquals(CameraStatus.IDLE, fixture.sink.state.status)
        assertFalse(opened.isCompleted)
        assertTrue(fixture.interruptions.isEmpty())

        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPENING))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.CLOSED))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPEN))

        assertEquals(CameraStatus.READY, fixture.sink.state.status)
        assertTrue(opened.isCompleted)
        assertTrue(fixture.interruptions.isEmpty())
    }

    @Test
    fun `unexpected close after opening interrupts once`() = runTest {
        val fixture = Fixture()
        val opened = fixture.monitor.start(7L)

        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPENING))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPEN))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.CLOSED))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.CLOSED))
        fixture.monitor.onCameraState(7L, CameraStateSnapshot(CameraStateKind.OPEN))

        assertEquals(CameraStatus.INTERRUPTED, fixture.sink.state.status)
        assertTrue(fixture.sink.state.error is CameraError.Disconnected)
        assertTrue(opened.isCompleted)
        assertEquals(1, fixture.interruptions.size)
        assertTrue(fixture.sink.events.single() is CameraCoreEvent.SessionFailed)
    }

    @Test
    fun `camera in use has a typed recoverable interruption`() = runTest {
        val fixture = Fixture()
        fixture.monitor.start(3L)

        fixture.monitor.onCameraState(
            3L,
            CameraStateSnapshot(CameraStateKind.ERROR, CameraState.ERROR_CAMERA_IN_USE),
        )

        assertTrue(fixture.sink.state.error is CameraError.InUse)
        assertTrue(fixture.interruptions.single().isRecoverable)
        assertEquals(CameraStatus.INTERRUPTED, fixture.sink.state.status)
    }

    @Test
    fun `opening state with camera error interrupts and rejects later cached open`() = runTest {
        val fixture = Fixture()
        fixture.monitor.start(3L)
        fixture.monitor.onCameraState(3L, CameraStateSnapshot(CameraStateKind.OPENING))
        fixture.monitor.onCameraState(3L, CameraStateSnapshot(CameraStateKind.OPEN))

        fixture.monitor.onCameraState(
            3L,
            CameraStateSnapshot(CameraStateKind.OPENING, CameraState.ERROR_CAMERA_IN_USE),
        )
        fixture.monitor.onCameraState(3L, CameraStateSnapshot(CameraStateKind.OPENING))
        fixture.monitor.onCameraState(3L, CameraStateSnapshot(CameraStateKind.OPEN))

        assertEquals(CameraStatus.INTERRUPTED, fixture.sink.state.status)
        assertTrue(fixture.sink.state.error is CameraError.InUse)
        assertEquals(1, fixture.interruptions.size)
        assertTrue(fixture.sink.events.single() is CameraCoreEvent.SessionFailed)
    }

    @Test
    fun `detaching invalidates late camera callbacks`() = runTest {
        val fixture = Fixture()
        fixture.monitor.start(4L)
        fixture.monitor.detach()

        fixture.monitor.onCameraState(4L, CameraStateSnapshot(CameraStateKind.OPEN))

        assertEquals(CameraStatus.IDLE, fixture.sink.state.status)
        assertTrue(fixture.interruptions.isEmpty())
    }

    @Test
    fun `recovery retries are bounded and exponentially delayed`() {
        assertTrue(CameraRecoveryPolicy.canAttempt(0))
        assertTrue(CameraRecoveryPolicy.canAttempt(CameraRecoveryPolicy.MAX_ATTEMPTS - 1))
        assertFalse(CameraRecoveryPolicy.canAttempt(CameraRecoveryPolicy.MAX_ATTEMPTS))
        assertEquals(
            listOf(250L, 500L, 1_000L),
            (0 until CameraRecoveryPolicy.MAX_ATTEMPTS).map(CameraRecoveryPolicy::delayMillis),
        )
    }

    private class Fixture {
        val sink = FakeCoreStateSink()
        val interruptions = mutableListOf<CameraError>()
        val monitor = CameraStateMonitor(sink, interruptions::add)
    }
}

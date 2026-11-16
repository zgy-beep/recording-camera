package com.recordingcamera.core.focus

import android.graphics.PointF
import androidx.camera.core.MeteringPointFactory
import com.recordingcamera.core.FocusFailure
import com.recordingcamera.core.FocusState
import com.recordingcamera.core.testing.FakeCoreStateSink
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class FocusControllerTest {

    @Test
    fun `af callbacks and futures only post results to the state machine`() = runTest {
        val operations = FakeFocusOperations()
        val fixture = Fixture(this, operations)
        val result = async { fixture.controller.focusAt(1f, 2f) }
        runCurrent()

        fixture.controller.postAfState(FocusAfTracker.AF_STATE_ACTIVE_SCAN)
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        runCurrent()
        fixture.controller.postAfState(FocusAfTracker.AF_STATE_FOCUSED_LOCKED)
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        runCurrent()
        assertEquals(FocusState.Focused, result.await())

        val second = async { fixture.controller.focusAt(3f, 4f) }
        runCurrent()
        operations.complete(true)
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        runCurrent()
        assertEquals(FocusState.Focused, second.await())
        fixture.controller.close()
    }

    @Test
    fun `af state from a detached generation cannot settle the next attempt`() = runTest {
        val operations = FakeFocusOperations()
        val fixture = Fixture(this, operations)
        val first = async { fixture.controller.focusAt(1f, 2f) }
        runCurrent()
        fixture.controller.postAfState(FocusAfTracker.AF_STATE_ACTIVE_SCAN)
        fixture.controller.detach()
        fixture.controller.attachOperations(operations)
        val current = async { fixture.controller.focusAt(3f, 4f) }
        runCurrent()

        assertEquals(FocusState.Failed(FocusFailure.SUPERSEDED), first.await())
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        fixture.controller.postAfState(FocusAfTracker.AF_STATE_FOCUSED_LOCKED)
        runCurrent()
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        operations.complete(true)
        runCurrent()
        assertEquals(FocusState.Focused, current.await())
        fixture.controller.close()
    }

    @Test
    fun `the hard timeout follows the camera auto cancel window`() = runTest {
        val operations = FakeFocusOperations()
        val fixture = Fixture(this, operations)
        val result = async { fixture.controller.focusAt(1f, 2f) }
        runCurrent()

        assertEquals(5_000L, operations.autoCancelMillis)
        advanceTimeBy(5_999)
        runCurrent()
        assertEquals(FocusState.Focusing, fixture.sink.state.focus)
        advanceTimeBy(1)
        runCurrent()

        assertEquals(FocusState.Failed(FocusFailure.TIMEOUT), result.await())
        assertTrue(operations.cancelCount >= 2)
        fixture.controller.close()
    }

    @Test
    fun `a synchronous hardware failure settles instead of escaping the caller`() = runTest {
        val operations = FakeFocusOperations(startError = IOException("camera disconnected"))
        val fixture = Fixture(this, operations)

        val result = fixture.controller.focusAt(1f, 2f)

        assertEquals(FocusState.Failed(FocusFailure.NOT_FOCUSED), result)
        fixture.controller.close()
    }

    @Test
    fun `caller cancellation clears the pending attempt and restores idle`() = runTest {
        val operations = FakeFocusOperations()
        val fixture = Fixture(this, operations)
        val result = async { fixture.controller.focusAt(1f, 2f) }
        runCurrent()
        val cancels = operations.cancelCount

        result.cancel(CancellationException("host scope cancelled"))
        runCurrent()

        assertTrue(result.isCancelled)
        assertTrue(operations.cancelCount > cancels)
        assertEquals(FocusState.Idle, fixture.sink.state.focus)
        operations.complete(true)
        fixture.controller.postAfState(FocusAfTracker.AF_STATE_FOCUSED_LOCKED)
        runCurrent()
        assertEquals(FocusState.Idle, fixture.sink.state.focus)
        fixture.controller.close()
    }

    private class Fixture(
        scope: kotlinx.coroutines.test.TestScope,
        operations: FakeFocusOperations,
    ) {
        val sink = FakeCoreStateSink()
        val controller = FocusController(scope, sink).apply {
            setMeteringPointFactory(object : MeteringPointFactory() {
                override fun convertPoint(x: Float, y: Float): PointF = PointF(x, y)
            })
            attachOperations(operations)
        }
    }

    private class FakeFocusOperations(
        private val startError: Throwable? = null,
    ) : FocusOperations {
        var autoCancelMillis = 0L
        var cancelCount = 0
        private var listener: ((Boolean) -> Unit)? = null

        override fun cancel() {
            cancelCount++
        }

        override fun start(
            factory: MeteringPointFactory,
            x: Float,
            y: Float,
            size: Float,
            autoCancelMillis: Long,
            onResult: (Boolean) -> Unit,
        ) {
            startError?.let { throw it }
            this.autoCancelMillis = autoCancelMillis
            listener = onResult
        }

        fun complete(success: Boolean) {
            listener?.invoke(success)
        }
    }
}

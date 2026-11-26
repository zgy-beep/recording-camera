package com.recordingcamera.core.video

import android.net.Uri
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.OutputOptions
import androidx.camera.video.VideoRecordEvent
import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.VideoConfig
import com.recordingcamera.core.VideoQuality
import com.recordingcamera.core.VideoState
import com.recordingcamera.core.storage.QuarantinedVideoLocation
import com.recordingcamera.core.testing.FakeCoreStateSink
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VideoRecordingControllerTest {

    @Test
    fun `missing finalize force cleans the output and permits another recording`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        fixture.controller.stop()
        advanceTimeBy(FINALIZER_TIMEOUT + 1)
        advanceUntilIdle()

        assertFalse(fixture.controller.isActive)
        assertEquals(1, fixture.outputs.single().quarantineCount)
        assertTrue(fixture.sink.events.filterIsInstance<CameraCoreEvent.VideoFailed>().single().error is CameraError.Timeout)
        fixture.start()
    }

    @Test
    fun `duplicate stop and finalize are handled only once`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        fixture.controller.stop()
        fixture.controller.stop()
        fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()

        assertEquals(1, fixture.gateway.current().handle.stopCount)
        assertEquals(1, fixture.outputs.single().finalizeCount)
        assertFalse(fixture.controller.isActive)
    }

    @Test
    fun `late finalize from an old generation cannot clear the current recording`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        val old = fixture.gateway.current()
        old.emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()
        fixture.start()
        val current = fixture.gateway.current()

        old.emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_ENCODING_FAILED))
        advanceUntilIdle()

        assertTrue(fixture.controller.isActive)
        assertEquals(0, fixture.outputs[1].finalizeCount)
        assertEquals(0, fixture.outputs[1].quarantineCount)
        current.emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()
    }

    @Test
    fun `synchronous close releases resources and ignores a late finalize`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        val old = fixture.gateway.current()
        fixture.controller.close()
        advanceUntilIdle()

        assertEquals(1, old.handle.closeCount)
        assertEquals(1, fixture.outputs.single().quarantineCount)
        old.emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()
        assertEquals(0, fixture.outputs.single().finalizeCount)
        assertTrue(fixture.controller.start().isFailure)
    }

    @Test
    fun `an unplayable successful finalize is quarantined instead of published`() = runTest {
        val fixture = Fixture(this, playable = false)

        fixture.start()
        fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()

        assertEquals(1, fixture.outputs.single().quarantineCount)
        assertEquals(0, fixture.outputs.single().finalizeCount)
        assertTrue(fixture.sink.events.none { it is CameraCoreEvent.VideoSaved })
        assertTrue(fixture.sink.events.single() is CameraCoreEvent.VideoFailed)
    }

    @Test
    fun `storage exhaustion has a typed error when the fragment is unplayable`() = runTest {
        val fixture = Fixture(this, playable = false)

        fixture.start()
        fixture.gateway.current().emit(
            VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE),
        )
        advanceUntilIdle()

        val failure = fixture.sink.events.filterIsInstance<CameraCoreEvent.VideoFailed>().single()
        assertTrue(failure.error is CameraError.StorageInsufficient)
        assertEquals(1, fixture.outputs.single().quarantineCount)
    }

    @Test
    fun `duration and size limits finalize validated outputs instead of deleting them`() = runTest {
        listOf(
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
        ).forEach { errorCode ->
            val fixture = Fixture(this)

            fixture.start()
            fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = errorCode))
            advanceUntilIdle()

            assertEquals(1, fixture.outputs.single().finalizeCount)
            assertEquals(0, fixture.outputs.single().quarantineCount)
        }
    }

    @Test
    fun `storage exhaustion retains a validated fragment and reports the storage error`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        fixture.gateway.current().emit(
            VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE),
        )
        advanceUntilIdle()

        assertEquals(1, fixture.outputs.single().finalizeCount)
        assertEquals(0, fixture.outputs.single().quarantineCount)
        val failure = fixture.sink.events.filterIsInstance<CameraCoreEvent.VideoFailed>().single()
        assertTrue(failure.error is CameraError.StorageInsufficient)
    }

    @Test
    fun `orderly close waits for finalize within its total budget`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        val result = async { fixture.controller.closeAndAwait(1_000) }
        runCurrent()
        assertTrue(fixture.sink.state.video is VideoState.Finalizing)

        fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()

        assertTrue(result.await())
        assertEquals(1, fixture.outputs.single().finalizeCount)
    }

    @Test
    fun `orderly close force cleans when its total budget expires`() = runTest {
        val fixture = Fixture(this)

        fixture.start()
        val result = async { fixture.controller.closeAndAwait(50) }
        runCurrent()
        advanceTimeBy(51)
        advanceUntilIdle()

        assertFalse(result.await())
        assertEquals(1, fixture.gateway.current().handle.closeCount)
        assertEquals(1, fixture.outputs.single().quarantineCount)
        assertFalse(fixture.controller.isActive)
    }

    @Test
    fun `stopping during preparation invalidates a late allocation without starting CameraX`() = runTest {
        val callbacks = ArrayDeque<Runnable>()
        val fixture = Fixture(this, mainExecutor = Executor { callbacks.addLast(it) })

        fixture.controller.start().getOrThrow()
        runCurrent()
        assertTrue(fixture.sink.state.video is VideoState.Preparing)
        fixture.controller.stop()
        advanceUntilIdle()
        callbacks.forEach { it.run() }
        advanceUntilIdle()

        assertFalse(fixture.controller.isActive)
        assertEquals(0, fixture.gateway.startCount)
        assertEquals(1, fixture.outputs.single().finalizeCount)
        assertEquals(false, fixture.outputs.single().lastFinalizeSuccess)
    }

    @Test
    fun `stop rolls back an allocation delivered before its coroutine resumes`() = runTest {
        val callbacks = ArrayDeque<Runnable>()
        val fixture = Fixture(this, mainExecutor = Executor { callbacks.addLast(it) })

        fixture.controller.start().getOrThrow()
        runCurrent()
        callbacks.removeFirst().run()
        fixture.controller.stop()
        advanceUntilIdle()

        assertFalse(fixture.controller.isActive)
        assertEquals(0, fixture.gateway.startCount)
        assertEquals(1, fixture.outputs.single().finalizeCount)
        assertEquals(false, fixture.outputs.single().lastFinalizeSuccess)
    }

    @Test
    fun `an allocation timeout is observable and a late output is rolled back`() = runTest {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val cleaned = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val lateOutput = FakeOutput(cleaned)
        val fixture = Fixture(
            scope = this,
            allocationExecutor = executor,
            allocationTimeoutMillis = 50,
            allocator = { _, _ ->
                if (started.count == 0L) {
                    FakeOutput()
                } else {
                    started.countDown()
                    if (!release.await(5, TimeUnit.SECONDS)) throw AssertionError("test provider was not released")
                    lateOutput
                }
            },
        )
        try {
            fixture.controller.start().getOrThrow()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            runCurrent()
            advanceTimeBy(51)
            advanceUntilIdle()

            assertFalse(fixture.controller.isActive)
            val error = fixture.sink.events.filterIsInstance<CameraCoreEvent.VideoFailed>().single().error
            assertTrue(error is CameraError.Timeout)
            release.countDown()
            assertTrue(cleaned.await(1, TimeUnit.SECONDS))
            assertEquals(false, lateOutput.lastFinalizeSuccess)
            assertEquals(0, fixture.gateway.startCount)

            fixture.controller.start().getOrThrow()
            executor.submit {}.get(1, TimeUnit.SECONDS)
            runCurrent()
            assertTrue(fixture.controller.isActive)
            assertEquals(1, fixture.gateway.startCount)
            fixture.controller.close()
            advanceUntilIdle()
        } finally {
            release.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `failed publication quarantines validated output and reports failure`() = runTest {
        val output = FakeOutput(publishFailure = IOException("MediaStore update failed"))
        val quarantined = mutableListOf<Pair<QuarantinedVideoLocation, MediaDestination>>()
        val fixture = Fixture(this, quarantined = quarantined, allocator = { _, _ -> output })

        fixture.start()
        fixture.gateway.current().emit(VideoRecordingEvent.Finalize())
        advanceUntilIdle()

        assertEquals(1, output.quarantineCount)
        assertEquals(output.displayName, quarantined.single().first.displayName)
        assertTrue(fixture.sink.events.single() is CameraCoreEvent.VideoFailed)
        assertFalse(fixture.controller.isActive)
    }

    @Test
    fun `revoked allocation permission fails without poisoning the next recording`() = runTest {
        var revoked = true
        val fixture = Fixture(this, allocator = { _, _ ->
            if (revoked) throw SecurityException("grant revoked")
            FakeOutput()
        })

        fixture.start()

        assertFalse(fixture.controller.isActive)
        assertTrue(fixture.sink.events.filterIsInstance<CameraCoreEvent.VideoFailed>().single().error is CameraError.PermissionMissing)
        revoked = false
        fixture.start()
        assertTrue(fixture.controller.isActive)
        fixture.controller.close()
        advanceUntilIdle()
    }

    @Test
    fun `quarantine persists the rejected location and original destination`() = runTest {
        val quarantined = mutableListOf<Pair<QuarantinedVideoLocation, MediaDestination>>()
        val fixture = Fixture(this, playable = false, quarantined = quarantined)

        fixture.start()
        fixture.gateway.current().emit(VideoRecordingEvent.Finalize(errorCode = VideoRecordEvent.Finalize.ERROR_NONE))
        advanceUntilIdle()

        assertEquals("fake.mp4", quarantined.single().first.displayName)
        assertEquals(MediaDestination.AppPrivate, quarantined.single().second)
    }

    private class Fixture(
        val scope: TestScope,
        playable: Boolean = true,
        quarantined: MutableList<Pair<QuarantinedVideoLocation, MediaDestination>> = mutableListOf(),
        mainExecutor: Executor = Executor { it.run() },
        allocationExecutor: Executor? = null,
        allocationTimeoutMillis: Long = 1_000,
        allocator: ((MediaDestination, String) -> AllocatedVideoOutput)? = null,
    ) {
        val gateway = FakeGateway()
        val outputs = mutableListOf<FakeOutput>()
        val sink = FakeCoreStateSink()
        val controller = VideoRecordingController(
            scope = scope,
            mainExecutor = mainExecutor,
            stateSink = sink,
            configProvider = { VideoConfig(audioEnabled = false, destination = MediaDestination.AppPrivate) },
            videoGatewayProvider = { gateway },
            decisionProvider = {
                VideoStabilizationPolicy.Decision(
                    stabilizationEnabled = false,
                    quality = VideoQuality.HIGHEST,
                    frameRate = null,
                )
            },
            outputAllocator = allocator ?: { _, _ -> FakeOutput().also { outputs += it } },
            outputValidator = { _, _ -> playable },
            ioDispatcher = UnconfinedTestDispatcher(scope.testScheduler),
            allocationExecutor = allocationExecutor,
            allocationTimeoutMillis = allocationTimeoutMillis,
            finalizerTimeoutMillis = FINALIZER_TIMEOUT,
            quarantineRecorder = { location, destination -> quarantined += location to destination },
        )

        fun start() {
            controller.start().getOrThrow()
            scope.advanceUntilIdle()
        }
    }

    private class FakeGateway : VideoRecordingGateway {
        private val starts = mutableListOf<FakeStart>()
        val startCount: Int get() = starts.size

        override fun start(
            options: OutputOptions,
            audioEnabled: Boolean,
            executor: Executor,
            onEvent: (VideoRecordingEvent) -> Unit,
        ): VideoRecordingHandle {
            val handle = FakeRecordingHandle()
            starts += FakeStart(handle, onEvent)
            return handle
        }

        fun current(): FakeStart = starts.last()
    }

    private data class FakeStart(
        val handle: FakeRecordingHandle,
        private val listener: (VideoRecordingEvent) -> Unit,
    ) {
        fun emit(event: VideoRecordingEvent) = listener(event)
    }

    private class FakeRecordingHandle : VideoRecordingHandle {
        var stopCount = 0
        var closeCount = 0

        override fun stop() {
            stopCount++
        }

        override fun pause() = Unit

        override fun resume() = Unit

        override fun close() {
            closeCount++
        }
    }

    private class FakeOutput(
        private val finalized: CountDownLatch? = null,
        private val publishFailure: IOException? = null,
    ) : AllocatedVideoOutput() {
        override val options: OutputOptions = FileOutputOptions.Builder(File("fake.mp4")).build()
        override val displayName: String = "fake.mp4"
        override val expectedUri: Uri? = null
        var finalizeCount = 0
        var quarantineCount = 0
        var lastFinalizeSuccess: Boolean? = null

        override fun finalize(success: Boolean, resolvedUri: Uri?) {
            finalizeCount++
            lastFinalizeSuccess = success
            finalized?.countDown()
            if (success) publishFailure?.let { throw it }
        }

        override fun quarantine(resolvedUri: Uri?): QuarantinedVideoLocation {
            quarantineCount++
            return QuarantinedVideoLocation(displayName, null, null)
        }
    }

    private companion object {
        const val FINALIZER_TIMEOUT = 100L
    }
}

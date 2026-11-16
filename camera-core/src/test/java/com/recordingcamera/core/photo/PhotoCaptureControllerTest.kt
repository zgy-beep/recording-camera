package com.recordingcamera.core.photo

import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.PhotoConfig
import com.recordingcamera.core.RotationSource
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.StoredPhoto
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PhotoCaptureControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `close waits for accepted sensor callbacks and rejects new captures`() = runTest {
        val fixture = Fixture(this)
        val controller = fixture.controller()
        fixture.queue.start()

        assertTrue(controller.capture().isSuccess)
        val closed = async { controller.closeAndAwait(1_000L) }
        runCurrent()
        assertFalse(closed.isCompleted)
        assertTrue(controller.capture().exceptionOrNull() is CameraError.SessionClosed)

        fixture.gateway.succeed()
        advanceUntilIdle()

        assertTrue(closed.await())
        assertEquals(0, controller.pendingSensorCaptures)
        assertEquals(1, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Saved>().size)
        assertTrue(fixture.journal.load().isEmpty())
        assertTrue(fixture.queue.closeAndAwait(1_000L))
    }

    @Test
    fun `close times out while a sensor request is unfinished`() = runTest {
        val fixture = Fixture(this)
        val controller = fixture.controller()
        assertTrue(controller.capture().isSuccess)

        val closed = async { controller.closeAndAwait(1_000L) }
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertFalse(closed.await())
        assertEquals(1, controller.pendingSensorCaptures)
        fixture.gateway.fail()
        assertTrue(controller.closeAndAwait(0L))
        runCurrent()
        assertEquals(1, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Failed>().size)
        assertTrue(fixture.journal.load().isEmpty())
        fixture.queue.close()
    }

    @Test
    fun `cancelling the waiter does not cancel sensor completion`() = runTest {
        val fixture = Fixture(this)
        val controller = fixture.controller()
        fixture.queue.start()
        assertTrue(controller.capture().isSuccess)
        val closed = async { controller.closeAndAwait(1_000L) }
        runCurrent()

        closed.cancel()
        runCurrent()
        assertTrue(closed.isCancelled)
        fixture.gateway.succeed()
        advanceUntilIdle()

        assertTrue(controller.closeAndAwait(0L))
        assertEquals(1, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Saved>().size)
        assertTrue(fixture.queue.closeAndAwait(1_000L))
    }

    @Test
    fun `synchronous failure releases the sensor drain and preserves cancellation`() = runTest {
        val fixture = Fixture(this)
        val controller = fixture.controller()
        fixture.gateway.failure = IllegalStateException("camera detached")

        assertTrue(controller.capture().exceptionOrNull() is CameraError.CaptureFailed)
        assertTrue(controller.closeAndAwait(0L))
        assertTrue(fixture.journal.load().isEmpty())
        fixture.queue.close()

        val cancelled = Fixture(this)
        val cancelledController = cancelled.controller()
        cancelled.gateway.failure = CancellationException("caller cancelled")
        var propagated = false
        try {
            cancelledController.capture()
        } catch (_: CancellationException) {
            propagated = true
        }
        assertTrue(propagated)
        assertTrue(cancelledController.closeAndAwait(0L))
        assertTrue(cancelled.journal.load().isEmpty())
        cancelled.queue.close()
    }

    private inner class Fixture(scope: TestScope) {
        val journal = PendingPhotoJournal(File(folder.newFolder(), "pending.tsv"))
        val events = mutableListOf<PhotoSaveQueue.Event>()
        val gateway = FakeGateway()
        val queue = PhotoSaveQueue(
            journal = journal,
            pendingDirectory = File(journal.file.parentFile, "pending"),
            storage = FakeStore(),
            scope = scope,
            ioDispatcher = UnconfinedTestDispatcher(scope.testScheduler),
            onEvent = events::add,
            onState = { _, _ -> },
        )

        fun controller() = PhotoCaptureController(
            saveQueue = queue,
            mainExecutor = Executor(Runnable::run),
            configProvider = { PhotoConfig(destination = MediaDestination.AppPrivate) },
            lensProvider = { CameraLens.BACK },
            gatewayProvider = { gateway },
            rotationSource = { RotationSource.Zero },
        )
    }

    private class FakeGateway : PhotoCaptureGateway {
        private data class Request(val file: File, val onComplete: (CameraError?) -> Unit)

        private var pending: Request? = null
        var failure: Throwable? = null

        override fun takePicture(
            file: File,
            rotation: Int,
            mirrorHorizontally: Boolean,
            executor: Executor,
            onComplete: (CameraError?) -> Unit,
        ) {
            failure?.let { throw it }
            check(pending == null) { "test only supports one pending sensor capture" }
            pending = Request(file, onComplete)
        }

        fun succeed() {
            val request = pending ?: error("no pending capture")
            pending = null
            request.file.writeBytes(ByteArray(4))
            request.onComplete(null)
        }

        fun fail() {
            val request = pending ?: error("no pending capture")
            pending = null
            request.onComplete(CameraError.CaptureFailed())
        }
    }

    private class FakeStore : PhotoSaveStore {
        override suspend fun findExisting(
            entry: PendingPhotoJournal.Entry,
            destination: MediaDestination,
        ): StoredPhoto? = null

        override suspend fun store(
            entry: PendingPhotoJournal.Entry,
            source: File,
            destination: MediaDestination,
        ): StoredPhoto {
            val stored = StoredPhoto(
                uri = "file:/${entry.displayName}",
                displayName = entry.displayName,
                sizeBytes = source.length(),
                width = 1,
                height = 1,
                filePath = null,
            )
            source.delete()
            return stored
        }
    }
}

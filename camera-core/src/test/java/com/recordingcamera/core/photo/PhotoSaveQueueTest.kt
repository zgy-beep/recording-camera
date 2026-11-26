package com.recordingcamera.core.photo

import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.StoredPhoto
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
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
class PhotoSaveQueueTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `another queue owner cannot recover a task that is already saving`() = runTest {
        val fixture = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        fixture.store.gate = gate
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        fixture.queue.start()
        fixture.queue.onCaptured(capture)
        runCurrent()
        val second = Fixture(this, fixture.journal, fixture.pendingDirectory)

        second.queue.start()
        runCurrent()

        assertEquals(1, fixture.store.storeCalls)
        assertEquals(0, second.store.storeCalls)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, fixture.store.storeCalls)
        assertTrue(fixture.journal.load().isEmpty())
        fixture.queue.closeAndAwait(1_000L)
        second.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `published output is deduplicated when journal cleanup was interrupted`() = runTest {
        val fixture = Fixture(this)
        val entry = entry("published-before-journal-cleanup").copy(attempts = 3)
        fixture.journal.record(entry)
        File(entry.temporaryPath).writeBytes(ByteArray(4))
        fixture.store.published[entry.displayName] = storedPhoto(entry.displayName, 4L)

        fixture.queue.start()
        advanceUntilIdle()

        assertEquals(0, fixture.store.storeCalls)
        assertEquals(1, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Saved>().size)
        assertTrue(fixture.events.filterIsInstance<PhotoSaveQueue.Event.Saved>().single().recovered)
        assertTrue(fixture.journal.load().isEmpty())
        assertFalse(File(entry.temporaryPath).exists())
        fixture.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `save retries stop at the persistent attempt limit`() = runTest {
        val fixture = Fixture(this)
        fixture.store.failure = IOException("storage unavailable")
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        fixture.queue.start()
        fixture.queue.onCaptured(capture)
        advanceUntilIdle()

        assertEquals(1, fixture.store.storeCalls)
        assertEquals(1, fixture.journal.load().single().attempts)
        assertEquals(1, fixture.queue.retryFailedSaves())
        advanceUntilIdle()
        assertEquals(1, fixture.queue.retryFailedSaves())
        advanceUntilIdle()

        assertEquals(3, fixture.store.storeCalls)
        assertEquals(0, fixture.queue.retryFailedSaves())
        assertTrue(fixture.journal.load().isEmpty())
        assertFalse(capture.file.exists())
        assertEquals(3, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Failed>().size)
        fixture.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `lookup failures consume the persistent attempt limit`() = runTest {
        val fixture = Fixture(this)
        fixture.store.lookupFailure = IOException("provider rejected the lookup")
        val capture = fixture.queue.beginCapture(MediaDestination.AppPrivate, CameraLens.BACK, 1L).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        try {
            fixture.queue.start()
            fixture.queue.onCaptured(capture)
            advanceUntilIdle()
            assertEquals(1, fixture.journal.load().single().attempts)

            repeat(2) {
                assertEquals(1, fixture.queue.retryFailedSaves())
                advanceUntilIdle()
            }
            assertEquals(0, fixture.queue.retryFailedSaves())
            assertEquals(0, fixture.store.storeCalls)
            assertEquals(3, fixture.events.filterIsInstance<PhotoSaveQueue.Event.Failed>().size)
            assertTrue(fixture.journal.load().isEmpty())
            assertEquals(0, fixture.queue.inFlight)
        } finally {
            fixture.queue.closeAndAwait(1_000L)
        }
    }

    @Test
    fun `failed tasks retain their budget until a retry succeeds`() = runTest {
        val fixture = Fixture(this, maxItems = 1)
        fixture.store.failure = IOException("full")
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        fixture.queue.start()
        fixture.queue.onCaptured(capture)
        advanceUntilIdle()

        val rejected = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_001L,
        )
        assertTrue(rejected.exceptionOrNull() is CameraError.QueueSaturated)

        fixture.store.failure = null
        assertEquals(1, fixture.queue.retryFailedSaves())
        advanceUntilIdle()
        assertTrue(fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_002L,
        ).isSuccess)
        fixture.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `orphan sweep keeps journalled files and removes only unreferenced parts`() = runTest {
        val fixture = Fixture(this)
        val tracked = entry("tracked")
        fixture.journal.record(tracked)
        val trackedFile = File(tracked.temporaryPath).apply { writeBytes(ByteArray(4)) }
        val orphan = File(fixture.pendingDirectory, "orphan.part").apply { writeBytes(ByteArray(4)) }
        val unrelated = File(fixture.pendingDirectory, "keep.txt").apply { writeText("keep") }

        fixture.queue.sweepOrphanFiles()

        assertTrue(trackedFile.exists())
        assertFalse(orphan.exists())
        assertTrue(unrelated.exists())
        fixture.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `orphan sweep does not delete capture journalled during file listing`() = runTest {
        lateinit var fixture: Fixture
        lateinit var capture: PhotoSaveQueue.PreparedCapture
        fixture = Fixture(
            this,
            orphanFileLister = { directory ->
                capture = fixture.queue.beginCapture(
                    MediaDestination.AppPrivate,
                    CameraLens.BACK,
                    1_700_000_000_000L,
                ).getOrThrow()
                capture.file.writeBytes(ByteArray(4))
                directory.listFiles { file -> file.isFile && file.name.endsWith(".part") }
                    .orEmpty().toList()
            },
        )

        fixture.queue.sweepOrphanFiles()

        assertTrue("a new capture must not become an orphan", capture.file.exists())
        assertEquals(listOf(capture.entry.id), fixture.journal.load().map { it.id })
        fixture.queue.abortCapture(capture)
        fixture.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `orderly close drains accepted work and rejects new captures`() = runTest {
        val fixture = Fixture(this)
        val gate = CompletableDeferred<Unit>()
        fixture.store.gate = gate
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        fixture.queue.start()
        fixture.queue.onCaptured(capture)
        runCurrent()

        val closed = async { fixture.queue.closeAndAwait(1_000L) }
        runCurrent()
        assertFalse(closed.isCompleted)
        assertTrue(fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_001L,
        ).exceptionOrNull() is CameraError.SessionClosed)
        gate.complete(Unit)
        advanceUntilIdle()

        assertTrue(closed.await())
        assertTrue(fixture.journal.load().isEmpty())
    }

    @Test
    fun `close timeout preserves the task for a later owner`() = runTest {
        val fixture = Fixture(this)
        fixture.store.gate = CompletableDeferred()
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))
        fixture.queue.start()
        fixture.queue.onCaptured(capture)
        runCurrent()

        val closed = async { fixture.queue.closeAndAwait(1_000L) }
        runCurrent()
        advanceTimeBy(1_000L)
        runCurrent()

        assertFalse(closed.await())
        assertEquals(listOf(capture.entry.id), fixture.journal.load().map { it.id })
        assertTrue(capture.file.exists())

        val nextOwner = Fixture(this, fixture.journal, fixture.pendingDirectory)
        nextOwner.queue.start()
        advanceUntilIdle()

        assertEquals(1, nextOwner.store.storeCalls)
        assertTrue(fixture.journal.load().isEmpty())
        nextOwner.queue.closeAndAwait(1_000L)
    }

    @Test
    fun `capture failure removes its temporary file and journal claim`() = runTest {
        val fixture = Fixture(this)
        val capture = fixture.queue.beginCapture(
            MediaDestination.AppPrivate,
            CameraLens.BACK,
            1_700_000_000_000L,
        ).getOrThrow()
        capture.file.writeBytes(ByteArray(4))

        assertTrue(capture.entry.displayName.contains(capture.entry.id))
        fixture.queue.onCaptureFailed(capture, CameraError.CaptureFailed())
        advanceUntilIdle()

        assertFalse(capture.file.exists())
        assertTrue(fixture.journal.load().isEmpty())
        assertEquals(0, fixture.queue.inFlight)
        assertTrue(fixture.events.filterIsInstance<PhotoSaveQueue.Event.Failed>().single().error
            is CameraError.CaptureFailed)
    }

    @Test
    fun `legacy journal and part move to the no backup store before saving`() = runTest {
        val legacyRoot = folder.newFolder()
        val legacyDirectory = File(legacyRoot, "pending").apply { mkdirs() }
        val legacyPart = File(legacyDirectory, "legacy.part").apply { writeBytes(ByteArray(4)) }
        val legacyFile = File(legacyRoot, "pending.tsv")
        PendingPhotoJournal(legacyFile).record(entry("legacy").copy(temporaryPath = legacyPart.absolutePath))
        val fixture = Fixture(
            this,
            legacyJournalFile = legacyFile,
            legacyPendingDirectory = legacyDirectory,
        )
        val gate = CompletableDeferred<Unit>()
        fixture.store.gate = gate

        fixture.queue.start()
        runCurrent()

        val migrated = File(fixture.pendingDirectory, legacyPart.name)
        assertTrue(migrated.exists())
        assertFalse(legacyPart.exists())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, fixture.store.storeCalls)
        assertTrue(fixture.journal.load().isEmpty())
        fixture.queue.closeAndAwait(1_000L)
    }

    private inner class Fixture(
        scope: TestScope,
        val journal: PendingPhotoJournal = PendingPhotoJournal(File(folder.newFolder(), "pending.tsv")),
        val pendingDirectory: File = journalFileParent(journal).resolve("pending").apply { mkdirs() },
        legacyJournalFile: File? = null,
        legacyPendingDirectory: File? = null,
        maxItems: Int = 8,
        orphanFileLister: ((File) -> List<File>)? = null,
    ) {
        val store = FakeStore()
        val events = mutableListOf<PhotoSaveQueue.Event>()
        val queue = PhotoSaveQueue(
            journal = journal,
            pendingDirectory = pendingDirectory,
            legacyJournalFile = legacyJournalFile,
            legacyPendingDirectory = legacyPendingDirectory,
            storage = store,
            scope = scope,
            ioDispatcher = UnconfinedTestDispatcher(scope.testScheduler),
            maxSaveAttempts = 3,
            orphanFileLister = orphanFileLister,
            onEvent = events::add,
            onState = { _, _ -> },
        ).apply { updateLimits(maxItems, 128L * 1024 * 1024) }
    }

    private class FakeStore : PhotoSaveStore {
        val published = mutableMapOf<String, StoredPhoto>()
        var storeCalls = 0
        var failure: IOException? = null
        var lookupFailure: IOException? = null
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun findExisting(
            entry: PendingPhotoJournal.Entry,
            destination: MediaDestination,
        ): StoredPhoto? {
            lookupFailure?.let { throw it }
            return published[entry.displayName]
        }

        override suspend fun store(
            entry: PendingPhotoJournal.Entry,
            source: File,
            destination: MediaDestination,
        ): StoredPhoto {
            storeCalls++
            gate?.await()
            failure?.let { throw it }
            return storedPhoto(entry.displayName, source.length()).also {
                published[entry.displayName] = it
                source.delete()
            }
        }
    }

    private fun entry(id: String): PendingPhotoJournal.Entry {
        val pending = folder.root.resolve("pending").apply { mkdirs() }
        return PendingPhotoJournal.Entry(
            id = id,
            temporaryPath = pending.resolve("$id.part").absolutePath,
            displayName = "camera_${id.replace("-", "")}.jpg",
            capturedAtMillis = 1_700_000_000_000L,
            lensName = CameraLens.BACK.name,
            stage = PendingPhotoJournal.Stage.CAPTURED,
            destination = MediaDestination.AppPrivate,
        )
    }

    private companion object {
        fun journalFileParent(journal: PendingPhotoJournal): File =
            journal.file.parentFile ?: error("journal must have a parent directory")

        fun storedPhoto(displayName: String, sizeBytes: Long) = StoredPhoto(
            uri = "file:/$displayName",
            displayName = displayName,
            sizeBytes = sizeBytes,
            width = 1,
            height = 1,
            filePath = null,
        )
    }
}

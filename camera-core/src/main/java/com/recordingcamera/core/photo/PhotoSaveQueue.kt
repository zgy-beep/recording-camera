package com.recordingcamera.core.photo

import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.StoredPhoto
import com.recordingcamera.core.util.MediaNaming
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal interface PhotoSaveStore {
    suspend fun findExisting(
        entry: PendingPhotoJournal.Entry,
        destination: MediaDestination,
    ): StoredPhoto?

    suspend fun store(
        entry: PendingPhotoJournal.Entry,
        source: File,
        destination: MediaDestination,
    ): StoredPhoto
}

internal class PhotoSaveQueue(
    private val journal: PendingPhotoJournal,
    private val pendingDirectory: File,
    private val legacyJournalFile: File? = null,
    private val legacyPendingDirectory: File? = null,
    private val legacyDestination: () -> MediaDestination = { MediaDestination.AppPrivate },
    private val storage: PhotoSaveStore,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxSaveAttempts: Int = 3,
    private val orphanFileLister: ((File) -> List<File>)? = null,
    private val onEvent: (Event) -> Unit,
    private val onState: (pending: Int, queued: Int) -> Unit,
) {
    class PreparedCapture internal constructor(
        internal val entry: PendingPhotoJournal.Entry,
        val file: File,
    )

    private class SaveTask(
        var entry: PendingPhotoJournal.Entry,
        val file: File,
        val bytes: Long,
        val recovered: Boolean,
    )

    sealed interface Event {
        data class Saved(
            val photo: StoredPhoto,
            val lens: CameraLens,
            val capturedAtMillis: Long,
            val recovered: Boolean,
        ) : Event

        data class Failed(val displayName: String?, val error: CameraError) : Event
    }

    private val budget = PendingCaptureBudget(1, 1L)
    private val stateLock = Any()
    private val tasks = ArrayDeque<SaveTask>()
    private val wakeWorker = Channel<Unit>(Channel.CONFLATED)
    private val queuedCount = AtomicInteger(0)
    private val failedLock = Any()
    private val failedTasks = LinkedHashMap<String, SaveTask>()

    @Volatile
    private var closed = false
    private var worker: Job? = null

    val inFlight: Int get() = budget.pending
    val failedSaveCount: Int get() = synchronized(failedLock) { failedTasks.size }

    fun updateLimits(maxItems: Int, maxBytes: Long) {
        budget.updateLimits(maxItems, maxBytes)
        publish()
    }

    fun start() {
        synchronized(stateLock) {
            if (closed || worker != null) return
            worker = scope.launch(ioDispatcher) {
                try {
                    pendingDirectory.mkdirs()
                    runStartupStep { migrateLegacyJournal() }
                    runStartupStep { recoverPending() }
                    runStartupStep { sweepOrphanFiles() }
                    drain()
                } finally {
                    releaseUnfinishedTasks()
                }
            }
        }
    }

    private suspend fun runStartupStep(step: suspend () -> Unit) {
        try {
            step()
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            emit(Event.Failed(null, CameraError.StorageFailed(null, error)))
        }
    }

    fun beginCapture(
        destination: MediaDestination,
        lens: CameraLens,
        capturedAtMillis: Long,
    ): Result<PreparedCapture> {
        synchronized(stateLock) {
            if (closed) return Result.failure(CameraError.SessionClosed())
            if (!budget.tryAcquire()) {
                return Result.failure(CameraError.QueueSaturated(budget.pending, budget.pendingBytes))
            }
        }

        val id = UUID.randomUUID().toString()
        val displayName = MediaNaming.photoName(capturedAtMillis, token = id)
        val file = File(pendingDirectory, "$displayName.part")
        val entry = PendingPhotoJournal.Entry(
            id = id,
            temporaryPath = file.absolutePath,
            displayName = displayName,
            capturedAtMillis = capturedAtMillis,
            lensName = lens.name,
            stage = PendingPhotoJournal.Stage.CAPTURED,
            destination = destination,
        )
        if (!PhotoSaveOwnership.tryClaim(id)) {
            budget.release()
            return Result.failure(CameraError.InvalidState("duplicate capture id $id"))
        }

        return try {
            file.parentFile?.mkdirs()
            journal.record(entry)
            publish()
            Result.success(PreparedCapture(entry, file))
        } catch (error: Throwable) {
            PhotoSaveOwnership.release(id)
            budget.release()
            publish()
            Result.failure(CameraError.StorageFailed(displayName, error))
        }
    }

    fun onCaptured(capture: PreparedCapture) {
        val task = SaveTask(
            entry = capture.entry,
            file = capture.file,
            bytes = capture.file.length(),
            recovered = false,
        )
        budget.addBytes(task.bytes)
        if (!enqueue(task)) {
            recordFailure(task, CameraError.SessionClosed(), notify = true)
        }
    }

    fun onCaptureFailed(capture: PreparedCapture, error: CameraError) {
        emit(Event.Failed(capture.entry.displayName, error))
        discard(capture)?.let { emit(Event.Failed(capture.entry.displayName, it)) }
    }

    fun abortCapture(capture: PreparedCapture) {
        discard(capture)?.let { emit(Event.Failed(capture.entry.displayName, it)) }
    }

    private fun discard(capture: PreparedCapture): CameraError? {
        capture.file.delete()
        val cleanupError = try {
            journal.remove(capture.entry.id)
            null
        } catch (error: Throwable) {
            CameraError.StorageFailed(capture.entry.displayName, error)
        }
        PhotoSaveOwnership.release(capture.entry.id)
        budget.release()
        publish()
        return cleanupError
    }

    fun retryFailedSaves(): Int {
        if (closed) return 0
        val retryable = synchronized(failedLock) {
            failedTasks.values.filter { it.entry.attempts < maxSaveAttempts.coerceAtLeast(1) }
        }
        var accepted = 0
        retryable.forEach { task ->
            if (PhotoSaveOwnership.tryClaim(task.entry.id)) {
                if (enqueue(task)) accepted++ else PhotoSaveOwnership.release(task.entry.id)
            }
        }
        return accepted
    }

    fun close(): Job? {
        synchronized(stateLock) {
            closed = true
            wakeWorker.trySend(Unit)
            return worker
        }
    }

    suspend fun closeAndAwait(timeoutMillis: Long): Boolean {
        val current = close() ?: return true
        val completed = withTimeoutOrNull(timeoutMillis) {
            current.join()
            true
        } ?: false
        if (!completed) forceClose()
        return completed
    }

    fun forceClose() {
        close()
        synchronized(stateLock) { worker?.cancel() }
    }

    private fun enqueue(task: SaveTask): Boolean {
        synchronized(stateLock) {
            if (closed) return false
            tasks += task
            queuedCount.incrementAndGet()
            wakeWorker.trySend(Unit)
        }
        publish()
        return true
    }

    private suspend fun drain() {
        while (true) {
            val task = synchronized(stateLock) {
                if (tasks.isEmpty()) null else tasks.removeFirst()
            }
            if (task == null) {
                if (closed) return
                wakeWorker.receive()
                continue
            }
            persist(task)
            if (!closed) recoverPending()
        }
    }

    private suspend fun recoverPending() {
        journal.load().forEach { entry ->
            if (closed || isFailed(entry.id) || !PhotoSaveOwnership.tryClaim(entry.id)) {
                return@forEach
            }
            if (!budget.tryAcquire()) {
                PhotoSaveOwnership.release(entry.id)
                return
            }
            val file = File(entry.temporaryPath)
            val task = SaveTask(entry, file, file.length().coerceAtLeast(0L), recovered = true)
            budget.addBytes(task.bytes)
            if (!enqueue(task)) {
                recordFailure(task, CameraError.SessionClosed(), notify = false)
            }
        }
    }

    private suspend fun persist(task: SaveTask) {
        val limit = maxSaveAttempts.coerceAtLeast(1)
        try {
            val destination = task.entry.destination ?: legacyDestination()
            val exhausted = task.entry.attempts >= limit
            if (!exhausted) {
                val attempt = task.entry.copy(
                    stage = PendingPhotoJournal.Stage.SAVING,
                    attempts = task.entry.attempts + 1,
                )
                journal.record(attempt)
                task.entry = attempt
            }
            storage.findExisting(task.entry, destination)?.let { existing ->
                completeSaved(task, existing)
                return
            }
            if (!task.file.isFile || task.file.length() <= 0L) {
                task.file.delete()
                journal.remove(task.entry.id)
                completeTask(task)
                return
            }
            if (exhausted) {
                val error = CameraError.StorageFailed(
                    task.entry.displayName,
                    IOException("maximum save attempts reached"),
                )
                completeFailed(task, error)
                return
            }

            val stored = storage.store(task.entry, task.file, destination)
            completeSaved(task, stored)
        } catch (cancellation: CancellationException) {
            completeTask(task)
            throw cancellation
        } catch (error: Throwable) {
            val cameraError = error as? CameraError
                ?: CameraError.StorageFailed(task.entry.displayName, error)
            if (task.entry.attempts >= limit) {
                completeFailed(task, cameraError)
            } else {
                queuedCount.decrementAndGet()
                recordFailure(task, cameraError, notify = true)
            }
        }
    }

    private fun completeFailed(task: SaveTask, error: CameraError) {
        try {
            journal.remove(task.entry.id)
        } catch (cleanupError: IOException) {
            error.addSuppressed(cleanupError)
            queuedCount.decrementAndGet()
            recordFailure(task, error, notify = true)
            return
        }
        task.file.delete()
        completeTask(task)
        emit(Event.Failed(task.entry.displayName, error))
    }

    private fun completeSaved(task: SaveTask, photo: StoredPhoto) {
        task.file.delete()
        journal.remove(task.entry.id)
        completeTask(task)
        val lens = CameraLens.values().firstOrNull { it.name == task.entry.lensName } ?: CameraLens.BACK
        emit(
            Event.Saved(
                photo = photo,
                lens = lens,
                capturedAtMillis = task.entry.capturedAtMillis,
                recovered = task.recovered,
            ),
        )
    }

    private fun completeTask(task: SaveTask) {
        queuedCount.decrementAndGet()
        synchronized(failedLock) { failedTasks.remove(task.entry.id) }
        PhotoSaveOwnership.release(task.entry.id)
        budget.release(task.bytes)
        publish()
    }

    private fun recordFailure(task: SaveTask, error: CameraError, notify: Boolean) {
        PhotoSaveOwnership.release(task.entry.id)
        synchronized(failedLock) { failedTasks[task.entry.id] = task }
        if (notify) emit(Event.Failed(task.entry.displayName, error))
        publish()
    }

    private fun releaseUnfinishedTasks() {
        val remaining = synchronized(stateLock) {
            buildList {
                while (tasks.isNotEmpty()) tasks.removeFirst().let(::add)
            }
        }
        remaining.forEach { task ->
            queuedCount.decrementAndGet()
            recordFailure(task, CameraError.SessionClosed(), notify = false)
        }
        wakeWorker.close()
    }

    private fun isFailed(id: String): Boolean = synchronized(failedLock) { failedTasks.containsKey(id) }

    private fun migrateLegacyJournal() {
        val legacyFile = legacyJournalFile ?: return
        if (!legacyFile.isFile || legacyFile.absolutePath == journal.file.absolutePath) return
        val legacy = PendingPhotoJournal(legacyFile)
        legacy.load().forEach { entry ->
            try {
                val source = File(entry.temporaryPath)
                val target = File(pendingDirectory, source.name)
                if (source.isFile) {
                    target.parentFile?.mkdirs()
                    if (!target.exists()) source.copyTo(target)
                    if (target.length() <= 0L) throw IOException("cannot migrate ${source.name}")
                    source.delete()
                }
                journal.record(entry.copy(temporaryPath = target.absolutePath))
                legacy.remove(entry.id)
            } catch (error: Throwable) {
                emit(Event.Failed(entry.displayName, CameraError.StorageFailed(entry.displayName, error)))
            }
        }
    }

    fun sweepOrphanFiles() {
        listOfNotNull(pendingDirectory, legacyPendingDirectory).forEach { directory ->
            val candidates = orphanFileLister?.invoke(directory)
                ?: directory.listFiles { file -> file.isFile && file.name.endsWith(".part") }
                    .orEmpty().toList()
            // Capture records precede their files; reload after listing to include newly accepted work.
            val tracked = buildSet {
                journal.load().forEach { add(canonicalPath(it.temporaryPath)) }
                legacyJournalFile?.takeIf(File::isFile)?.let { file ->
                    PendingPhotoJournal(file).load().forEach { add(canonicalPath(it.temporaryPath)) }
                }
            }
            candidates.filterNot { canonicalPath(it.absolutePath) in tracked }
                .forEach(File::delete)
        }
    }

    private fun canonicalPath(path: String): String = runCatching { File(path).canonicalPath }
        .getOrElse { File(path).absolutePath }

    private fun publish() {
        val pending = budget.pending
        val queued = queuedCount.get()
        scope.launch { onState(pending, queued) }
    }

    private fun emit(event: Event) {
        scope.launch { onEvent(event) }
    }

    private object PhotoSaveOwnership {
        private val activeIds = ConcurrentHashMap.newKeySet<String>()

        fun tryClaim(id: String): Boolean = activeIds.add(id)

        fun release(id: String) {
            activeIds.remove(id)
        }
    }
}

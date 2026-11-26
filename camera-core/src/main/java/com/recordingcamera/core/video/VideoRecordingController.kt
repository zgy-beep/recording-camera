package com.recordingcamera.core.video

import android.Manifest
import android.net.Uri
import androidx.camera.video.VideoRecordEvent
import com.recordingcamera.core.AutoStopReason
import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.SavedVideo
import com.recordingcamera.core.VideoConfig
import com.recordingcamera.core.VideoState
import com.recordingcamera.core.internal.CoreStateSink
import com.recordingcamera.core.storage.QuarantinedVideoLocation
import com.recordingcamera.core.util.MediaNaming
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Owns one recording generation at a time and every path that releases its output. */
internal class VideoRecordingController(
    private val scope: CoroutineScope,
    private val mainExecutor: Executor,
    private val stateSink: CoreStateSink,
    private val configProvider: () -> VideoConfig,
    private val videoGatewayProvider: () -> VideoRecordingGateway?,
    private val decisionProvider: () -> VideoStabilizationPolicy.Decision,
    private val outputAllocator: (MediaDestination, String) -> AllocatedVideoOutput,
    private val outputValidator: (AllocatedVideoOutput, Uri?) -> Boolean,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val allocationExecutor: Executor? = null,
    private val finalizerTimeoutMillis: Long = FINALIZER_TIMEOUT_MILLIS,
    private val allocationTimeoutMillis: Long = ALLOCATION_TIMEOUT_MILLIS,
    private val quarantineRecorder: (QuarantinedVideoLocation, MediaDestination) -> Unit = { _, _ -> },
) {
    private data class ActiveRecording(
        val generation: Long,
        val destination: MediaDestination,
        val displayName: String,
        val allocation: CompletableDeferred<Result<AllocatedVideoOutput>> = CompletableDeferred(),
        val allocationHandled: AtomicBoolean = AtomicBoolean(),
        var handle: VideoRecordingHandle? = null,
        var output: AllocatedVideoOutput? = null,
        val completion: CompletableDeferred<Unit> = CompletableDeferred(),
        var stopRequested: Boolean = false,
        var finishStarted: Boolean = false,
        var finishJob: Job? = null,
        var autoStop: AutoStopReason? = null,
    )

    private data class OutputResult(
        val saved: SavedVideo? = null,
        val error: CameraError? = null,
        val autoStop: AutoStopReason? = null,
    )

    private val lock = Any()
    private val ioExecutor = allocationExecutor ?: ioDispatcher.asExecutor()
    private var active: ActiveRecording? = null
    private var nextGeneration = 0L
    private var finalizerWatchdog: Job? = null
    private var closed = false

    val isActive: Boolean get() = synchronized(lock) { active != null }

    /** Accepts a request; CameraX Start and asynchronous preparation failures arrive via state/events. */
    fun start(): Result<Unit> {
        val gateway = videoGatewayProvider()
            ?: return Result.failure(CameraError.NotReady("video use case is not bound"))
        val config = configProvider()
        val decision = decisionProvider()
        if (decision.unsatisfied) {
            return Result.failure(CameraError.Unsupported("video stabilisation is requested but not reported by this device"))
        }
        val current = synchronized(lock) {
            if (closed) return Result.failure(CameraError.SessionClosed())
            if (active != null) {
                return Result.failure(CameraError.InvalidState("a recording is already in progress"))
            }
            ActiveRecording(
                generation = ++nextGeneration,
                destination = config.destination,
                displayName = MediaNaming.videoName(System.currentTimeMillis()),
            ).also { active = it }
        }
        stateSink.update { it.copy(video = VideoState.Preparing) }
        allocate(current, gateway, config)
        return Result.success(Unit)
    }

    private fun allocate(current: ActiveRecording, gateway: VideoRecordingGateway, config: VideoConfig) {
        try {
            ioExecutor.execute {
                val result = try {
                    Result.success(outputAllocator(current.destination, current.displayName))
                } catch (error: Throwable) {
                    Result.failure(error)
                }
                mainExecutor.execute { deliverAllocation(current, result) }
            }
        } catch (error: Throwable) {
            finish(current, event = null, forcedError = storageError(current.displayName, error), notify = true)
            return
        }
        scope.launch { prepare(current, gateway, config) }
    }

    private fun deliverAllocation(current: ActiveRecording, result: Result<AllocatedVideoOutput>) {
        if (!current.allocationHandled.compareAndSet(false, true) ||
            closed || synchronized(lock) { active !== current }
        ) {
            result.getOrNull()?.let { discardAllocatedOutput(it, current.destination) }
            return
        }
        current.output = result.getOrNull()
        current.allocation.complete(result)
    }

    private suspend fun prepare(current: ActiveRecording, gateway: VideoRecordingGateway, config: VideoConfig) {
        val result = withTimeoutOrNull(allocationTimeoutMillis) { current.allocation.await() }
        if (result == null) {
            finish(
                current,
                event = null,
                forcedError = CameraError.Timeout("allocate video output", allocationTimeoutMillis),
                notify = true,
            )
            return
        }
        val allocated = result.getOrElse { error ->
            finish(current, event = null, forcedError = storageError(current.displayName, error), notify = true)
            return
        }
        if (closed || synchronized(lock) { active !== current || current.finishStarted }) return
        val handle = try {
            gateway.start(allocated.options, config.audioEnabled, mainExecutor) { event ->
                onEvent(current.generation, event)
            }
        } catch (error: Throwable) {
            finish(current, event = null, forcedError = startError(error), notify = true)
            return
        }
        current.handle = handle
        if (current.stopRequested) requestStop(current)
    }

    private fun discardAllocatedOutput(output: AllocatedVideoOutput, destination: MediaDestination) {
        try {
            ioExecutor.execute {
                try {
                    output.finalize(false, null)
                } catch (error: Throwable) {
                    try {
                        quarantine(output, destination, null)
                    } catch (cleanupError: Throwable) {
                        error.addSuppressed(cleanupError)
                    }
                }
            }
        } catch (error: Throwable) {
            val location = QuarantinedVideoLocation(output.displayName, output.expectedUri, null)
            runCatching { quarantineRecorder(location, destination) }
        }
    }

    fun stop() {
        val current = synchronized(lock) { active }
        if (current == null) {
            stateSink.update { state ->
                if (state.video is VideoState.Preparing) state.copy(video = VideoState.Idle) else state
            }
            return
        }
        requestStop(current)
    }

    fun pause(): Boolean {
        val current = synchronized(lock) {
            active?.takeUnless { it.stopRequested || it.finishStarted || it.handle == null }
        } ?: return false
        return runCatching { current.handle?.pause() }.isSuccess
    }

    fun resume(): Boolean {
        val current = synchronized(lock) {
            active?.takeUnless { it.stopRequested || it.finishStarted || it.handle == null }
        } ?: return false
        return runCatching { current.handle?.resume() }.isSuccess
    }

    /** Non-blocking: late CameraX events are invalidated and output cleanup continues asynchronously. */
    fun close(): Job? {
        val current = synchronized(lock) {
            closed = true
            active
        }
        finalizerWatchdog?.cancel()
        finalizerWatchdog = null
        if (current == null) {
            stateSink.update { state ->
                if (state.video is VideoState.Preparing) state.copy(video = VideoState.Idle) else state
            }
            return null
        }
        return finish(current, event = null, forcedError = null, notify = false)
    }

    /** Waits for orderly finalization, then force cleans once the total budget has elapsed. */
    internal suspend fun closeAndAwait(timeoutMillis: Long): Boolean {
        val current = synchronized(lock) {
            closed = true
            active
        } ?: return true
        val completion = requestStop(current)
        val completed = withTimeoutOrNull(timeoutMillis) {
            completion.await()
            true
        } ?: false
        if (!completed) {
            finish(
                current,
                event = null,
                forcedError = CameraError.Timeout("close recording", timeoutMillis),
                notify = true,
            )
        }
        return completed
    }

    private fun requestStop(current: ActiveRecording): CompletableDeferred<Unit> {
        val shouldStop = synchronized(lock) {
            if (current.stopRequested || current.finishStarted) false else {
                current.stopRequested = true
                true
            }
        }
        if (!shouldStop) return current.completion
        val handle = current.handle
        if (handle == null) {
            finish(current, event = null, forcedError = null, notify = false)
            return current.completion
        }

        stateSink.update { state ->
            val elapsed = (state.video as? VideoState.Recording)?.elapsedMillis ?: 0L
            state.copy(video = VideoState.Finalizing(elapsed))
        }
        try {
            handle.stop()
        } catch (error: Throwable) {
            finish(current, event = null, forcedError = CameraError.RecordingFailed(error), notify = true)
            return current.completion
        }
        armFinalizerWatchdog(current)
        return current.completion
    }

    private fun onEvent(generation: Long, event: VideoRecordingEvent) {
        val current = synchronized(lock) {
            active?.takeIf { it.generation == generation }
        } ?: return
        when (event) {
            is VideoRecordingEvent.Start -> onStart(current)
            is VideoRecordingEvent.Status -> onStatus(current, event)
            is VideoRecordingEvent.Pause -> updatePaused(current, true)
            is VideoRecordingEvent.Resume -> updatePaused(current, false)
            is VideoRecordingEvent.Finalize -> finish(current, event, forcedError = null, notify = true)
        }
    }

    private fun onStart(current: ActiveRecording) {
        if (current.stopRequested || current.finishStarted) return
        stateSink.update {
            it.copy(video = VideoState.Recording(elapsedMillis = 0L, bytesRecorded = 0L, paused = false))
        }
    }

    private fun onStatus(current: ActiveRecording, event: VideoRecordingEvent.Status) {
        if (current.stopRequested || current.finishStarted) return
        stateSink.update { state ->
            val video = state.video
            if (video is VideoState.Recording) {
                state.copy(
                    video = video.copy(
                        elapsedMillis = event.durationMillis,
                        bytesRecorded = event.bytesRecorded,
                    ),
                )
            } else {
                state
            }
        }

        val config = configProvider()
        val hitDuration = config.maxDurationMillis?.let { it > 0 && event.durationMillis >= it } == true
        val hitSize = config.maxFileBytes?.let { it > 0 && event.bytesRecorded >= it } == true
        if (hitDuration || hitSize) {
            synchronized(lock) {
                if (!current.stopRequested && !current.finishStarted) {
                    current.autoStop = if (hitDuration) AutoStopReason.MAX_DURATION else AutoStopReason.MAX_FILE_SIZE
                }
            }
            requestStop(current)
        }
    }

    private fun updatePaused(current: ActiveRecording, paused: Boolean) {
        if (current.stopRequested || current.finishStarted) return
        stateSink.update { state ->
            val video = state.video
            if (video is VideoState.Recording) state.copy(video = video.copy(paused = paused)) else state
        }
    }

    private fun armFinalizerWatchdog(current: ActiveRecording) {
        if (finalizerWatchdog?.isActive == true) return
        finalizerWatchdog = scope.launch {
            delay(finalizerTimeoutMillis)
            finish(
                current,
                event = null,
                forcedError = CameraError.Timeout("finalize recording", finalizerTimeoutMillis),
                notify = true,
            )
        }
    }

    private fun finish(
        current: ActiveRecording,
        event: VideoRecordingEvent.Finalize?,
        forcedError: CameraError?,
        notify: Boolean,
    ): Job? {
        val shouldFinish = synchronized(lock) {
            if (active !== current || current.finishStarted) false else {
                current.finishStarted = true
                true
            }
        }
        if (!shouldFinish) return current.finishJob

        current.allocationHandled.compareAndSet(false, true)
        current.allocation.complete(Result.failure(CameraError.SessionClosed()))
        finalizerWatchdog?.cancel()
        finalizerWatchdog = null
        val closeError = try {
            current.handle?.close()
            null
        } catch (error: Throwable) {
            error
        }
        val job = scope.launch {
            val processed = withContext(ioDispatcher) {
                try {
                    processOutput(current, event, forcedError)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Throwable) {
                    OutputResult(error = storageError(current.displayName, error))
                }
            }
            val result = if (closeError == null || processed.error != null) {
                if (closeError != null) processed.error?.addSuppressed(closeError)
                processed
            } else {
                processed.copy(error = CameraError.RecordingFailed(closeError))
            }
            complete(current, result, notify)
        }
        synchronized(lock) {
            if (active === current) current.finishJob = job
        }
        return job
    }

    private fun processOutput(
        current: ActiveRecording,
        event: VideoRecordingEvent.Finalize?,
        forcedError: CameraError?,
    ): OutputResult {
        val output = current.output ?: return OutputResult(error = forcedError)
        if (event == null) {
            if (current.handle == null) {
                finalizeOutput(output, current.destination, success = false, resolvedUri = null)
            } else {
                quarantine(output, current.destination, null)
            }
            return OutputResult(error = forcedError)
        }

        val eventError = eventError(event, output.displayName)
        if (event.errorCode == VideoRecordEvent.Finalize.ERROR_NO_VALID_DATA ||
            event.errorCode == VideoRecordEvent.Finalize.ERROR_INVALID_OUTPUT_OPTIONS
        ) {
            finalizeOutput(output, current.destination, success = false, resolvedUri = event.outputUri)
            return OutputResult(error = eventError)
        }

        val playable = try {
            outputValidator(output, event.outputUri)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            quarantine(output, current.destination, event.outputUri)
            return OutputResult(error = storageError(output.displayName, error))
        }
        if (!playable) {
            quarantine(output, current.destination, event.outputUri)
            return OutputResult(
                error = eventError ?: CameraError.RecordingFailed(
                    IOException("finalized video has no playable video track"),
                ),
            )
        }

        finalizeOutput(output, current.destination, success = true, resolvedUri = event.outputUri)
        val finalUri = output.expectedUri ?: event.outputUri
        val saved = finalUri?.let { uri ->
            SavedVideo(
                uri = uri,
                displayName = output.displayName,
                sizeBytes = event.bytesRecorded,
                durationMillis = event.durationMillis,
                savedAtMillis = System.currentTimeMillis(),
            )
        }
        val stopped = current.autoStop ?: when (event.errorCode) {
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED -> AutoStopReason.MAX_DURATION
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED -> AutoStopReason.MAX_FILE_SIZE
            else -> null
        }
        return OutputResult(
            saved = saved,
            error = eventError ?: if (saved == null) CameraError.StorageFailed(output.displayName, null) else null,
            autoStop = stopped,
        )
    }

    private fun finalizeOutput(
        output: AllocatedVideoOutput,
        destination: MediaDestination,
        success: Boolean,
        resolvedUri: Uri?,
    ) {
        try {
            output.finalize(success, resolvedUri)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Throwable) {
            runCatching { quarantine(output, destination, resolvedUri) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun quarantine(output: AllocatedVideoOutput, destination: MediaDestination, resolvedUri: Uri?) {
        try {
            val location = output.quarantine(resolvedUri)
            quarantineRecorder(location, destination)
        } catch (error: Throwable) {
            val location = QuarantinedVideoLocation(
                output.displayName,
                output.expectedUri ?: resolvedUri?.takeUnless { it == Uri.EMPTY },
                when (output) {
                    is AppPrivateOutput -> output.file
                    is LegacyGalleryOutput -> output.file
                    else -> null
                },
            )
            runCatching { quarantineRecorder(location, destination) }
                .exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
    }

    private fun eventError(event: VideoRecordingEvent.Finalize, displayName: String): CameraError? =
        when (event.errorCode) {
            VideoRecordEvent.Finalize.ERROR_NONE,
            VideoRecordEvent.Finalize.ERROR_DURATION_LIMIT_REACHED,
            VideoRecordEvent.Finalize.ERROR_FILE_SIZE_LIMIT_REACHED,
            -> null
            VideoRecordEvent.Finalize.ERROR_INSUFFICIENT_STORAGE ->
                CameraError.StorageInsufficient(displayName, event.cause)
            else -> StorageErrorPolicy.fromThrowable(event.cause, displayName) ?: CameraError.RecordingFailed(
                event.cause ?: IOException("CameraX finalize error ${event.errorCode}"),
            )
        }

    private fun storageError(displayName: String, error: Throwable): CameraError =
        StorageErrorPolicy.fromThrowable(error, displayName) ?: CameraError.StorageFailed(displayName, error)

    private fun startError(error: Throwable): CameraError = when (error) {
        is SecurityException -> CameraError.PermissionMissing(Manifest.permission.RECORD_AUDIO)
        is CameraError -> error
        else -> CameraError.RecordingFailed(error)
    }

    private fun complete(current: ActiveRecording, result: OutputResult, notify: Boolean) {
        synchronized(lock) {
            if (active === current) active = null
        }
        stateSink.update { it.copy(video = VideoState.Idle) }
        if (notify) {
            result.saved?.let { stateSink.emit(CameraCoreEvent.VideoSaved(it)) }
            result.error?.let { stateSink.emit(CameraCoreEvent.VideoFailed(it)) }
            if (result.saved != null && result.autoStop != null) {
                stateSink.emit(CameraCoreEvent.VideoAutoStopped(result.autoStop))
            }
        }
        current.completion.complete(Unit)
    }

    companion object {
        const val FINALIZER_TIMEOUT_MILLIS = 15_000L
        const val ALLOCATION_TIMEOUT_MILLIS = 10_000L
    }
}

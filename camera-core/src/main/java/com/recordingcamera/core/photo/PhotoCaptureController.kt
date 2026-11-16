package com.recordingcamera.core.photo

import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.PhotoConfig
import com.recordingcamera.core.RotationSource
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/** CameraX shutter boundary; persistent saving and recovery belong to [PhotoSaveQueue]. */
internal class PhotoCaptureController(
    private val saveQueue: PhotoSaveQueue,
    private val mainExecutor: Executor,
    private val configProvider: () -> PhotoConfig,
    private val lensProvider: () -> CameraLens,
    private val gatewayProvider: () -> PhotoCaptureGateway?,
    private val rotationSource: () -> RotationSource,
) {
    private val stateLock = Any()
    private var closed = false
    private var sensorCaptures = 0
    private var sensorCapturesDrained = CompletableDeferred<Unit>().apply { complete(Unit) }

    val pendingSensorCaptures: Int get() = synchronized(stateLock) { sensorCaptures }

    /** Rejects new sensor requests without interrupting the CameraCore-owned save worker. */
    fun close() {
        synchronized(stateLock) { closed = true }
    }

    /** Waits only for accepted sensor callbacks; persistence is drained separately by the save queue. */
    suspend fun closeAndAwait(timeoutMillis: Long): Boolean {
        require(timeoutMillis >= 0L) { "timeoutMillis must be non-negative" }
        val drained = synchronized(stateLock) {
            closed = true
            sensorCapturesDrained
        }
        if (drained.isCompleted) return true
        return withTimeoutOrNull(timeoutMillis) {
            drained.await()
            true
        } ?: false
    }

    fun capture(): Result<Unit> {
        synchronized(stateLock) {
            if (closed) return Result.failure(CameraError.SessionClosed())
        }
        val gateway = gatewayProvider()
            ?: return Result.failure(CameraError.NotReady("photo use case is not bound"))
        val config = configProvider()
        val lens = lensProvider()
        val capture = saveQueue.beginCapture(
            destination = config.destination,
            lens = lens,
            capturedAtMillis = System.currentTimeMillis(),
        ).getOrElse { return Result.failure(it) }
        if (!beginSensorCapture()) {
            saveQueue.abortCapture(capture)
            return Result.failure(CameraError.SessionClosed())
        }

        return try {
            gateway.takePicture(
                file = capture.file,
                rotation = rotationSource().currentRotation(),
                mirrorHorizontally = config.mirrorFrontCamera && lens == CameraLens.FRONT,
                executor = mainExecutor,
            ) { error ->
                try {
                    if (error == null) {
                        saveQueue.onCaptured(capture)
                    } else {
                        saveQueue.onCaptureFailed(capture, error)
                    }
                } finally {
                    onSensorCaptureComplete()
                }
            }
            Result.success(Unit)
        } catch (error: Throwable) {
            onSensorCaptureComplete()
            saveQueue.abortCapture(capture)
            if (error is CancellationException) throw error
            Result.failure(CameraError.CaptureFailed(error))
        }
    }

    private fun beginSensorCapture(): Boolean = synchronized(stateLock) {
        if (closed) return@synchronized false
        if (sensorCaptures == 0) sensorCapturesDrained = CompletableDeferred()
        sensorCaptures++
        true
    }

    private fun onSensorCaptureComplete() {
        val drained = synchronized(stateLock) {
            if (sensorCaptures == 0) return
            sensorCaptures--
            sensorCapturesDrained.takeIf { sensorCaptures == 0 }
        }
        drained?.complete(Unit)
    }
}

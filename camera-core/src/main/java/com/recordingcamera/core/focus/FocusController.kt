package com.recordingcamera.core.focus

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import androidx.camera.core.CameraControl
import androidx.camera.core.MeteringPointFactory
import com.recordingcamera.core.FocusFailure
import com.recordingcamera.core.FocusState
import com.recordingcamera.core.internal.CoreStateSink
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Camera2 AF notifications are posted to the main-thread state machine with their generation. */
internal class FocusController(
    private val scope: CoroutineScope,
    private val stateSink: CoreStateSink,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val operationsFactory: (CameraControl) -> FocusOperations = ::CameraXFocusOperations,
) {
    private val tracker = FocusAfTracker()
    private val afStates = Channel<Long>(Channel.CONFLATED)
    private val afWorker = scope.launch {
        for (update in afStates) {
            val attempt = (update ushr 32).toInt()
            if (attempt != generation) continue
            val afState = (update and AF_STATE_MASK).toInt()
            if (!hasAfBaseline) {
                hasAfBaseline = true
                tracker.onAfState(afState)
                continue
            }
            when (tracker.onAfState(afState)) {
                FocusAfTracker.AfOutcome.LOCKED -> settle(attempt, FocusState.Focused)
                FocusAfTracker.AfOutcome.NOT_FOCUSED ->
                    settle(attempt, FocusState.Failed(FocusFailure.NOT_FOCUSED))
                null -> Unit
            }
        }
    }

    private var operations: FocusOperations? = null
    private var meteringFactory: MeteringPointFactory? = null
    private var generation: Int = 0
    private var hasAfBaseline = false

    @Volatile
    private var callbackGeneration: Int = 0
    private var pending: CompletableDeferred<FocusState>? = null
    private var timeoutJob: Job? = null
    private var closed = false

    /** The Camera2 callback never touches tracker, pending, state or a hardware Future. */
    val captureCallback: CameraCaptureSession.CaptureCallback =
        object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: android.hardware.camera2.CaptureRequest,
                result: TotalCaptureResult,
            ) {
                val afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: return
                postAfState(afState)
            }
        }

    internal fun postAfState(afState: Int) {
        if (closed) return
        val update = (callbackGeneration.toLong() shl 32) or (afState.toLong() and AF_STATE_MASK)
        afStates.trySend(update)
    }

    fun attach(cameraControl: CameraControl?) {
        attachOperations(cameraControl?.let(operationsFactory))
    }

    internal fun attachOperations(cameraOperations: FocusOperations?) {
        operations = cameraOperations
        hasAfBaseline = false
        invalidate()
        stateSink.update { it.copy(focus = FocusState.Idle) }
    }

    fun detach() {
        operations = null
        hasAfBaseline = false
        invalidate()
    }

    fun close() {
        if (closed) return
        detach()
        closed = true
        afStates.close()
        afWorker.cancel()
    }

    /** Supplies the coordinate mapper; the CameraX gateway constructs the actual metering point. */
    fun setMeteringPointFactory(factory: MeteringPointFactory?) {
        meteringFactory = factory
    }

    fun cancel() {
        invalidate()
        runCatching { operations?.cancel() }
        stateSink.update { it.copy(focus = FocusState.Idle) }
    }

    /** Suspends until this generation settles; cancellation of the caller is propagated. */
    suspend fun focusAt(x: Float, y: Float, size: Float = 0f): FocusState {
        val cameraOperations = operations ?: return FocusState.Failed(FocusFailure.UNSUPPORTED)
        val factory = meteringFactory ?: return FocusState.Failed(FocusFailure.UNSUPPORTED)
        if (closed) return FocusState.Failed(FocusFailure.SUPERSEDED)

        pending?.complete(FocusState.Failed(FocusFailure.SUPERSEDED))
        val attempt = ++generation
        callbackGeneration = attempt
        val deferred = CompletableDeferred<FocusState>()
        pending = deferred
        tracker.reset()
        stateSink.update { it.copy(focus = FocusState.Focusing) }

        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(timeoutMillis)
            settle(attempt, FocusState.Failed(FocusFailure.TIMEOUT))
            if (attempt == generation) runCatching { cameraOperations.cancel() }
        }

        runCatching { cameraOperations.cancel() }
        try {
            cameraOperations.start(
                factory = factory,
                x = x,
                y = y,
                size = size,
                autoCancelMillis = FOCUS_AUTO_CANCEL_MILLIS,
            ) { successful ->
                scope.launch {
                    settle(
                        attempt,
                        if (successful) FocusState.Focused else FocusState.Failed(FocusFailure.NOT_FOCUSED),
                    )
                }
            }
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            settle(attempt, FocusState.Failed(FocusFailure.SUPERSEDED))
            throw cancellation
        } catch (error: Throwable) {
            settle(attempt, FocusState.Failed(FocusFailure.NOT_FOCUSED))
        }

        try {
            val outcome = deferred.await()
            if (pending === deferred) pending = null
            return outcome
        } catch (cancellation: kotlinx.coroutines.CancellationException) {
            if (pending === deferred && generation == attempt) {
                invalidate()
                runCatching { cameraOperations.cancel() }
                stateSink.update { it.copy(focus = FocusState.Idle) }
            }
            throw cancellation
        }
    }

    private fun invalidate() {
        callbackGeneration = ++generation
        pending?.complete(FocusState.Failed(FocusFailure.SUPERSEDED))
        pending = null
        timeoutJob?.cancel()
        timeoutJob = null
        tracker.reset()
    }

    private fun settle(attempt: Int, state: FocusState) {
        if (attempt != generation) return
        val deferred = pending ?: return
        if (!deferred.complete(state)) return
        timeoutJob?.cancel()
        timeoutJob = null
        stateSink.update { it.copy(focus = state) }
    }

    companion object {
        const val FOCUS_AUTO_CANCEL_MILLIS: Long = 5_000L
        const val DEFAULT_TIMEOUT_MILLIS: Long = 6_000L
        private const val AF_STATE_MASK = 0xffff_ffffL
    }
}

package com.recordingcamera.core.internal

import androidx.camera.core.CameraState
import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraStatus
import kotlinx.coroutines.CompletableDeferred

internal enum class CameraStateKind { PENDING_OPEN, OPENING, OPEN, CLOSED, ERROR }

internal data class CameraStateSnapshot(
    val kind: CameraStateKind,
    val errorCode: Int? = null,
    val cause: Throwable? = null,
)

internal class CameraStateMonitor(
    private val stateSink: CoreStateSink,
    private val onInterrupted: (CameraError) -> Unit,
) {
    private data class Tracking(
        val generation: Long,
        val opened: CompletableDeferred<Unit>,
        var canAcceptOpen: Boolean = false,
        var hasOpened: Boolean = false,
        var interrupted: Boolean = false,
    )

    private var current: Tracking? = null

    fun start(generation: Long): CompletableDeferred<Unit> {
        current?.opened?.completeExceptionally(CameraError.SessionClosed())
        val opened = CompletableDeferred<Unit>()
        current = Tracking(generation, opened)
        return opened
    }

    fun detach(cause: CameraError? = null) {
        val previous = current ?: return
        current = null
        if (cause != null) previous.opened.completeExceptionally(cause)
    }

    fun onCameraState(generation: Long, snapshot: CameraStateSnapshot) {
        val tracking = current?.takeIf { it.generation == generation } ?: return
        if (tracking.interrupted) return
        if (snapshot.errorCode != null) {
            interrupt(tracking, snapshot.toCameraError())
            return
        }
        when (snapshot.kind) {
            CameraStateKind.PENDING_OPEN, CameraStateKind.OPENING -> {
                tracking.canAcceptOpen = true
                stateSink.update { it.copy(status = CameraStatus.OPENING) }
            }
            CameraStateKind.OPEN -> {
                // A CameraInfo survives rebinds and can replay its previous binding's OPEN.
                if (tracking.canAcceptOpen) {
                    tracking.hasOpened = true
                    stateSink.update { it.copy(status = CameraStatus.READY, error = null) }
                    tracking.opened.complete(Unit)
                }
            }
            CameraStateKind.CLOSED -> {
                if (tracking.hasOpened) {
                    interrupt(tracking, CameraError.Disconnected(snapshot.cause))
                } else {
                    tracking.canAcceptOpen = true
                }
            }
            CameraStateKind.ERROR -> interrupt(tracking, snapshot.toCameraError())
        }
    }

    private fun interrupt(tracking: Tracking, error: CameraError) {
        if (tracking.interrupted) return
        tracking.interrupted = true
        stateSink.update { it.copy(status = CameraStatus.INTERRUPTED, error = error) }
        tracking.opened.completeExceptionally(error)
        stateSink.emit(CameraCoreEvent.SessionFailed(error))
        onInterrupted(error)
    }

    private fun CameraStateSnapshot.toCameraError(): CameraError = when (errorCode) {
        CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE,
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED,
        -> CameraError.InUse(stateSink.current().lens, cause)
        CameraState.ERROR_CAMERA_DISABLED -> CameraError.CameraUnavailable(stateSink.current().lens, cause)
        else -> CameraError.SessionLost(errorCode, cause)
    }
}

internal fun CameraState.toSnapshot(): CameraStateSnapshot = CameraStateSnapshot(
    kind = when (type) {
        CameraState.Type.PENDING_OPEN -> CameraStateKind.PENDING_OPEN
        CameraState.Type.OPENING -> CameraStateKind.OPENING
        CameraState.Type.OPEN -> CameraStateKind.OPEN
        CameraState.Type.CLOSING -> CameraStateKind.OPENING
        CameraState.Type.CLOSED -> CameraStateKind.CLOSED
    },
    errorCode = error?.code,
    cause = error?.cause,
)

internal object CameraRecoveryPolicy {
    const val MAX_ATTEMPTS = 3
    private const val BASE_DELAY_MILLIS = 250L

    fun canAttempt(completedAttempts: Int): Boolean = completedAttempts in 0 until MAX_ATTEMPTS

    fun delayMillis(attempt: Int): Long {
        val shift = attempt.coerceIn(0, MAX_ATTEMPTS - 1)
        return BASE_DELAY_MILLIS * (1L shl shift)
    }
}

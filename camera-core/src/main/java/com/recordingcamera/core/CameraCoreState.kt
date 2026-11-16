package com.recordingcamera.core

import android.net.Uri

/** Lifecycle of one [CameraCore] session. */
enum class CameraStatus {
    /** Nothing has been bound yet. */
    IDLE,

    /** CameraX binding in progress (initial open, lens switch or flash reconfigure). */
    OPENING,

    /** The current camera generation reports OPEN and the core accepts capture requests. */
    READY,

    /** The camera was occupied, disconnected or closed unexpectedly; bounded recovery may follow. */
    INTERRUPTED,

    /** Opening failed; see [CameraCoreState.error]. The core can still be retried with [CameraCore.open]. */
    FAILED,

    /** [CameraCore.close] ran; the instance is unusable. */
    CLOSED,
}

/** Use cases that ended up bound. Devices may not support the requested combination. */
enum class CoreUseCase { PREVIEW, PHOTO, VIDEO }

/** Reason a focus attempt ended without a lock. */
enum class FocusFailure {
    /** The AF algorithm reported a terminal "not focused" state. */
    NOT_FOCUSED,

    /** No terminal AF state arrived before the timeout. */
    TIMEOUT,

    /** A newer request superseded this one, or focus was cancelled. */
    SUPERSEDED,

    /** The camera exposes no auto focus. */
    UNSUPPORTED,
}

/** Result of the most recent tap-to-focus attempt. */
sealed interface FocusState {
    data object Idle : FocusState
    data object Focusing : FocusState
    data object Focused : FocusState
    data class Failed(val reason: FocusFailure) : FocusState
}

/** Still-capture pipeline state. */
sealed interface PhotoState {
    data object Idle : PhotoState

    /**
     * @param pending journalled captures not completed yet, including saves awaiting retry
     * @param queued accepted saves that are waiting for, or currently using, the storage sink
     */
    data class Busy(val pending: Int, val queued: Int) : PhotoState
}

/** Recording state machine, driven by [androidx.camera.video.VideoRecordEvent]s. */
sealed interface VideoState {
    data object Idle : VideoState
    data object Preparing : VideoState

    data class Recording(
        val elapsedMillis: Long,
        val bytesRecorded: Long,
        val paused: Boolean,
    ) : VideoState

    data class Finalizing(val elapsedMillis: Long) : VideoState
}

/** Auto-stop triggers reported by [CameraCoreEvent.VideoAutoStopped]. */
enum class AutoStopReason { MAX_DURATION, MAX_FILE_SIZE }

/** Latest immutable, conflated state snapshot; it is not a durable artifact or error history. */
data class CameraCoreState(
    val status: CameraStatus = CameraStatus.IDLE,
    val lens: CameraLens = CameraLens.BACK,
    val capabilities: CameraCapabilities? = null,
    val availableUseCases: Set<CoreUseCase> = emptySet(),
    val zoomRatio: Float = 1f,
    val zoomRatioRange: ClosedFloatingPointRange<Float> = 1f..1f,
    val focus: FocusState = FocusState.Idle,
    val flashMode: FlashMode = FlashMode.OFF,
    val torchEnabled: Boolean = false,
    val activeExtension: ExtensionPreference? = null,
    val photo: PhotoState = PhotoState.Idle,
    val video: VideoState = VideoState.Idle,
    /** Latest photo known to this core instance, including a recovered photo; null after restart. */
    val lastPhoto: SavedPhoto? = null,
    /** Latest finalized video known to this core instance; null after restart. */
    val lastVideo: SavedVideo? = null,
    /** Latest session or asynchronous media failure; not a durable error log. */
    val error: CameraError? = null,
) {
    val isReady: Boolean get() = status == CameraStatus.READY

    val isRecording: Boolean get() = video is VideoState.Recording || video is VideoState.Preparing

    val canCapturePhoto: Boolean get() = isReady && CoreUseCase.PHOTO in availableUseCases

    /**
     * Zoom as a `0..1` slider position, the inverse of
     * [com.recordingcamera.core.CameraCore.setZoomFraction].
     *
     * Follows both programmatic zoom and pinch gestures, so a slider bound to this property stays in
     * sync without the caller tracking the ratio itself.
     */
    val linearZoom: Float
        get() = com.recordingcamera.core.zoom.ZoomMath.fractionForRatio(
            zoomRatioRange.start,
            zoomRatioRange.endInclusive,
            zoomRatio,
        )

    /** True while the video pipeline is mid-finalize (the file is not on disk yet). */
    val isFinalizing: Boolean get() = video is VideoState.Finalizing
}

/** A still image that has been persisted. */
data class SavedPhoto(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val capturedAtMillis: Long,
    val lens: CameraLens,
    /** Backing file for [MediaDestination.AppPrivate] destinations, otherwise `null`. */
    val file: java.io.File? = null,
)

/** A recording that has been finalised. */
data class SavedVideo(
    val uri: Uri,
    val displayName: String?,
    val sizeBytes: Long,
    val durationMillis: Long,
    val savedAtMillis: Long,
)

/** A rejected recording kept for explicit inspection or deletion, never a playable-media result. */
data class QuarantinedVideo(
    val id: String,
    val displayName: String,
    val uri: Uri?,
    val file: java.io.File?,
    val quarantinedAtMillis: Long,
    val destination: MediaDestination,
)

/**
 * Best-effort one-shot notifications; delivery is not replayed or guaranteed.
 * Successful artifacts are persisted before their events are emitted.
 */
sealed interface CameraCoreEvent {
    data class PhotoSaved(val photo: SavedPhoto) : CameraCoreEvent

    /** A still could not be persisted; [error] is also mirrored into [CameraCoreState.error]. */
    data class PhotoSaveFailed(val displayName: String?, val error: CameraError) : CameraCoreEvent

    data class VideoSaved(val video: SavedVideo) : CameraCoreEvent

    /** A recording failed; [error] is also mirrored into [CameraCoreState.error]. */
    data class VideoFailed(val error: CameraError) : CameraCoreEvent
    data class VideoAutoStopped(val reason: AutoStopReason) : CameraCoreEvent

    /** Session level failure that is also mirrored into [CameraCoreState.error]. */
    data class SessionFailed(val error: CameraError) : CameraCoreEvent

    /** A still that was captured before the process died has been recovered on open. */
    data class RecoveredPhoto(val photo: SavedPhoto) : CameraCoreEvent
}

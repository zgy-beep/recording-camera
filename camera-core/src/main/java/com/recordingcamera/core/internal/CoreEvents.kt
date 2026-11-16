package com.recordingcamera.core.internal

import com.recordingcamera.core.CameraCoreEvent
import com.recordingcamera.core.CameraCoreState
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow

internal const val CORE_EVENT_BUFFER_CAPACITY = 32

internal fun createCoreEventFlow(): MutableSharedFlow<CameraCoreEvent> = MutableSharedFlow(
    replay = 0,
    extraBufferCapacity = CORE_EVENT_BUFFER_CAPACITY,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
)

internal fun CameraCoreState.projectEvent(event: CameraCoreEvent): CameraCoreState = when (event) {
    is CameraCoreEvent.PhotoSaved -> copy(lastPhoto = event.photo)
    is CameraCoreEvent.RecoveredPhoto -> copy(lastPhoto = event.photo)
    is CameraCoreEvent.VideoSaved -> copy(lastVideo = event.video)
    is CameraCoreEvent.PhotoSaveFailed -> copy(error = event.error)
    is CameraCoreEvent.VideoFailed -> copy(error = event.error)
    is CameraCoreEvent.SessionFailed -> copy(error = event.error)
    is CameraCoreEvent.VideoAutoStopped -> this
}

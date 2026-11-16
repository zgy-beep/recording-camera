package com.recordingcamera.core.internal

import com.recordingcamera.core.CameraCoreConfig
import com.recordingcamera.core.ExtensionPreference

/** Decides which changes are bound into CameraX use cases instead of read for each operation. */
internal object ConfigDiff {

    fun requiresRebind(old: CameraCoreConfig, new: CameraCoreConfig): Boolean =
        old.lens != new.lens ||
            old.extension != new.extension ||
            old.bindVideoUseCase != new.bindVideoUseCase ||
            old.keepAnalysisStreamForAutofocus != new.keepAnalysisStreamForAutofocus ||
            old.photo.quality != new.photo.quality ||
            old.photo.aspectRatio != new.photo.aspectRatio ||
            old.photo.preferHardwareJpeg != new.photo.preferHardwareJpeg ||
            old.photo.jpegQualityOverride != new.photo.jpegQualityOverride ||
            (old.photo.flashMode != new.photo.flashMode && old.extension == ExtensionPreference.OFF) ||
            old.photo.maxPendingCaptures != new.photo.maxPendingCaptures ||
            old.photo.maxPendingBytes != new.photo.maxPendingBytes ||
            old.video.quality != new.video.quality ||
            old.video.aspectRatio != new.video.aspectRatio ||
            old.video.bitRate != new.video.bitRate ||
            old.video.stabilization != new.video.stabilization ||
            old.video.frameRate != new.video.frameRate

    /** Destination, mirroring, rotation, audio and recording limits are read for each operation. */
    fun liveApplicable(old: CameraCoreConfig, new: CameraCoreConfig): Boolean = !requiresRebind(old, new)
}

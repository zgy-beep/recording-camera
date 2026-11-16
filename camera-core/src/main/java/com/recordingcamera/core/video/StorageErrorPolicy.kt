package com.recordingcamera.core.video

import android.system.ErrnoException
import com.recordingcamera.core.CameraError
import java.io.File
import java.io.IOException

internal object StorageErrorPolicy {
    const val MINIMUM_FREE_BYTES = 16L * 1024 * 1024

    fun prepareFile(file: File): File {
        val parent = file.parentFile ?: throw IOException("video output has no parent directory")
        if ((!parent.isDirectory && !parent.mkdirs()) || !parent.isDirectory) {
            throw IOException("could not create video directory $parent")
        }
        val free = parent.usableSpace
        if (free in 1 until MINIMUM_FREE_BYTES) {
            throw CameraError.StorageInsufficient(file.name)
        }
        return file
    }

    fun prepareMediaStore(displayName: String) {
        if (android.os.Environment.getExternalStorageState() != android.os.Environment.MEDIA_MOUNTED) {
            throw CameraError.StorageUnavailable(displayName)
        }
        val directory = android.os.Environment.getExternalStorageDirectory()
        val free = directory.usableSpace
        if (free in 1 until MINIMUM_FREE_BYTES) throw CameraError.StorageInsufficient(displayName)
    }

    fun fromThrowable(error: Throwable?, displayName: String): CameraError? {
        if (error == null) return null
        if (error is CameraError) return error
        if (error is SecurityException) {
            return CameraError.PermissionMissing("document tree grant for $displayName")
        }
        val seen = mutableSetOf<Throwable>()
        var cause: Throwable? = error
        while (cause != null && seen.add(cause)) {
            if (cause is ErrnoException) return fromErrno(cause.errno, displayName, error)
            cause = cause.cause
        }
        return null
    }

    internal fun fromErrno(errno: Int, displayName: String, cause: Throwable? = null): CameraError = when (errno) {
        28, 122 -> CameraError.StorageInsufficient(displayName, cause)
        19, 6, 2, 116, 30, 13, 20 -> CameraError.StorageUnavailable(displayName, cause)
        else -> CameraError.StorageFailed(displayName, cause)
    }
}

package com.recordingcamera.core.video

import com.recordingcamera.core.CameraError
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StorageErrorPolicyTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `file outputs create their missing parents before CameraX opens them`() {
        val target = File(folder.root, "nested/video/test.mp4")

        StorageErrorPolicy.prepareFile(target)

        assertTrue(target.parentFile!!.isDirectory)
        assertEquals(target, StorageErrorPolicy.prepareFile(target))
    }

    @Test
    fun `a file in place of a parent directory fails before recording`() {
        val file = folder.newFile("occupied")
        val target = File(file, "video.mp4")

        val result = runCatching { StorageErrorPolicy.prepareFile(target) }

        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun `errno values retain their distinct storage failures`() {
        assertTrue(StorageErrorPolicy.fromErrno(28, "a") is CameraError.StorageInsufficient)
        assertTrue(StorageErrorPolicy.fromErrno(19, "a") is CameraError.StorageUnavailable)
        assertTrue(StorageErrorPolicy.fromErrno(30, "a") is CameraError.StorageUnavailable)
        assertTrue(StorageErrorPolicy.fromErrno(5, "a") is CameraError.StorageFailed)
    }

    @Test
    fun `a revoked document grant is not mislabeled as an audio permission failure`() {
        val error = StorageErrorPolicy.fromThrowable(SecurityException(), "a")

        assertTrue(error is CameraError.PermissionMissing)
        assertTrue((error as CameraError.PermissionMissing).permission.contains("document tree grant"))
    }
}

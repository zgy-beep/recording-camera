package com.recordingcamera.core.storage

import android.content.ContextWrapper
import com.recordingcamera.core.MediaDestination
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QuarantinedVideoStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val directory by lazy { folder.newFolder("no-backup") }
    private val context = object : ContextWrapper(null) {
        override fun getNoBackupFilesDir(): File = directory
    }

    @Test
    fun `rejected output location survives a new core and can be deleted explicitly`() {
        val file = folder.newFile("camera.mp4.invalid")
        val location = QuarantinedVideoLocation("camera.mp4", null, file)
        val destination = MediaDestination.Gallery("Movies/Test")
        QuarantinedVideoStore(context).record(location, destination, 123L)

        val restored = QuarantinedVideoStore(context).list().single()

        assertEquals("camera", restored.id)
        assertEquals(destination, restored.destination)
        assertEquals(file, restored.file)
        assertEquals(123L, restored.quarantinedAtMillis)
        assertTrue(QuarantinedVideoStore(context).delete(restored.id))
        assertFalse(file.exists())
        assertTrue(QuarantinedVideoStore(context).list().isEmpty())
    }

    @Test
    fun `failed deletion keeps the recovery record`() {
        val directoryFile = folder.newFolder("not-deletable")
        File(directoryFile, "remaining.mp4").writeText("data")
        val location = QuarantinedVideoLocation("camera.mp4", null, directoryFile)
        val store = QuarantinedVideoStore(context)
        store.record(location, MediaDestination.AppPrivate, 1L)

        assertTrue(runCatching { store.delete("camera") }.isFailure)
        assertEquals(1, store.list().size)
    }

    @Test
    fun `unknown ids do not invent a cleanup success`() {
        assertFalse(QuarantinedVideoStore(context).delete("missing"))
    }
}

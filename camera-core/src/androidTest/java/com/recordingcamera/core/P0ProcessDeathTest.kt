package com.recordingcamera.core

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.rule.GrantPermissionRule
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.pendingCaptureDirectory
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class P0ProcessDeathTest {
    @get:Rule
    val cameraPermission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.CAMERA)

    @Test
    fun publishedPhotoIsRecoveredOnceAfterRealProcessDeath() = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        val capturedAt = System.currentTimeMillis()
        var displayName: String? = null
        var fixturePid: Int? = null
        var binding: FixtureBinding? = null
        var processKilled = false
        try {
            val fixture = bindFixture(context)
            binding = fixture
            fixture.service.send(Message.obtain(null, P0ProcessDeathProtocol.MSG_PUBLISH).apply {
                replyTo = fixture.receiver
                data = Bundle().apply {
                    putLong(P0ProcessDeathProtocol.EXTRA_CAPTURED_AT, capturedAt)
                }
            })
            val published = withTimeout(30_000L) { fixture.published.await() }
            val expectedName = published.displayName
            displayName = expectedName
            fixturePid = published.pid
            Process.killProcess(published.pid)
            processKilled = true
            withTimeout(10_000L) { fixture.disconnected.await() }
            val recoveryService = Messenger(withTimeout(10_000L) { fixture.reconnected.await() })
            recoveryService.send(Message.obtain(null, P0ProcessDeathProtocol.MSG_RECOVER).apply {
                replyTo = fixture.receiver
                data = Bundle().apply {
                    putString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME, expectedName)
                }
            })

            val recovered = withTimeout(45_000L) { fixture.recovered.await() }
            assertEquals(expectedName, recovered.displayName)
            assertEquals(capturedAt, recovered.capturedAtMillis)
            assertEquals(CameraLens.BACK.name, recovered.lensName)
            assertEquals(16, recovered.width)
            assertEquals(12, recovered.height)
            assertEquals(0, recovered.pendingPhotos)
            assertEquals(SCHEME_FILE, Uri.parse(recovered.uri).scheme)
            val file = File(requireNotNull(recovered.filePath))
            assertTrue("recovered photo is missing: $file", file.isFile && file.length() > 0L)
            assertEquals(file.length(), recovered.sizeBytes)
            val decoded = BitmapFactory.decodeFile(file.absolutePath)
            assertNotNull("recovered output is not a decodable JPEG", decoded)
            assertEquals(16, decoded.width)
            assertEquals(12, decoded.height)
            assertFalse(File(pendingCaptureDirectory(context), "$expectedName.part").exists())
            assertEquals(1, File(context.filesDir, "photos").listFiles { candidate ->
                candidate.name == expectedName
            }.orEmpty().size)
            assertTrue(freshJournal(context).load().none { it.displayName == expectedName })
        } finally {
            binding?.let { fixture ->
                if (!processKilled) {
                    fixturePid?.let { pid -> runCatching { Process.killProcess(pid) } }
                }
                withContext(Dispatchers.Main) {
                    runCatching { context.unbindService(fixture.connection) }
                }
            }
            displayName?.let { name ->
                File(context.filesDir, "photos/$name").delete()
                File(pendingCaptureDirectory(context), "$name.part").delete()
            }
            val journal = freshJournal(context)
            journal.load().filter {
                it.displayName == displayName || it.capturedAtMillis == capturedAt
            }.forEach { entry ->
                File(entry.temporaryPath).delete()
                File(context.filesDir, "photos/${entry.displayName}").delete()
                journal.remove(entry.id)
            }
        }
    }

    private suspend fun bindFixture(context: Context): FixtureBinding {
        val connected = CompletableDeferred<IBinder>()
        val reconnected = CompletableDeferred<IBinder>()
        val disconnected = CompletableDeferred<Unit>()
        val published = CompletableDeferred<Publication>()
        val recovered = CompletableDeferred<RecoveredPublication>()
        val receiver = Messenger(
            Handler(Looper.getMainLooper()) { message ->
                when (message.what) {
                    P0ProcessDeathProtocol.MSG_PUBLISHED -> published.complete(
                        Publication(
                            pid = message.arg1,
                            displayName = requireNotNull(
                                message.data.getString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME),
                            ),
                        ),
                    )
                    P0ProcessDeathProtocol.MSG_RECOVERED -> recovered.complete(
                        RecoveredPublication(
                            displayName = requireNotNull(
                                message.data.getString(P0ProcessDeathProtocol.EXTRA_DISPLAY_NAME),
                            ),
                            uri = requireNotNull(message.data.getString(P0ProcessDeathProtocol.EXTRA_URI)),
                            capturedAtMillis = message.data.getLong(P0ProcessDeathProtocol.EXTRA_CAPTURED_AT),
                            sizeBytes = message.data.getLong(P0ProcessDeathProtocol.EXTRA_SIZE_BYTES),
                            width = message.data.getInt(P0ProcessDeathProtocol.EXTRA_WIDTH),
                            height = message.data.getInt(P0ProcessDeathProtocol.EXTRA_HEIGHT),
                            lensName = requireNotNull(message.data.getString(P0ProcessDeathProtocol.EXTRA_LENS)),
                            filePath = message.data.getString(P0ProcessDeathProtocol.EXTRA_FILE_PATH),
                            pendingPhotos = message.data.getInt(P0ProcessDeathProtocol.EXTRA_PENDING),
                        ),
                    )
                    P0ProcessDeathProtocol.MSG_FAILED -> {
                        val error = AssertionError(message.data.getString(P0ProcessDeathProtocol.EXTRA_ERROR))
                        published.completeExceptionally(error)
                        recovered.completeExceptionally(error)
                    }
                }
                true
            },
        )
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (service == null) {
                    connected.completeExceptionally(AssertionError("process-death fixture returned no binder"))
                } else if (!connected.isCompleted) {
                    connected.complete(service)
                } else {
                    reconnected.complete(service)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                disconnected.complete(Unit)
            }
        }
        val bound = withContext(Dispatchers.Main) {
            context.bindService(
                Intent(context, P0ProcessDeathFixtureService::class.java),
                connection,
                Context.BIND_AUTO_CREATE,
            )
        }
        assertTrue("could not bind the process-death fixture", bound)
        val binder = withTimeout(10_000L) { connected.await() }
        return FixtureBinding(
            service = Messenger(binder),
            receiver = receiver,
            connection = connection,
            published = published,
            recovered = recovered,
            disconnected = disconnected,
            reconnected = reconnected,
        )
    }

    private fun freshJournal(context: Context): PendingPhotoJournal = PendingPhotoJournal(
        File(context.noBackupFilesDir, "camera-core/pending_photos.tsv"),
    )

    private data class FixtureBinding(
        val service: Messenger,
        val receiver: Messenger,
        val connection: ServiceConnection,
        val published: CompletableDeferred<Publication>,
        val recovered: CompletableDeferred<RecoveredPublication>,
        val disconnected: CompletableDeferred<Unit>,
        val reconnected: CompletableDeferred<IBinder>,
    )

    private data class Publication(
        val pid: Int,
        val displayName: String,
    )

    private data class RecoveredPublication(
        val displayName: String,
        val uri: String,
        val capturedAtMillis: Long,
        val sizeBytes: Long,
        val width: Int,
        val height: Int,
        val lensName: String,
        val filePath: String?,
        val pendingPhotos: Int,
    )

    private companion object {
        const val SCHEME_FILE = "file"
    }
}

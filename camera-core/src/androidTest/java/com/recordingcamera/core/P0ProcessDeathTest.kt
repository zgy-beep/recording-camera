package com.recordingcamera.core

import android.Manifest
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.rule.GrantPermissionRule
import com.recordingcamera.core.storage.PendingPhotoJournal
import com.recordingcamera.core.storage.pendingCaptureDirectory
import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    fun publishedPhotoIsRecoveredOnceAfterRealProcessDeath() =
        verifyRecovery(P0ProcessDeathProtocol.DESTINATION_APP_PRIVATE)

    @Test
    @SdkSuppress(minSdkVersion = Build.VERSION_CODES.Q)
    fun publishedMediaStorePhotoIsRecoveredOnceAfterRealProcessDeath() =
        verifyRecovery(P0ProcessDeathProtocol.DESTINATION_MEDIA_STORE)

    @Test
    fun publishedDocumentTreePhotoIsRecoveredOnceAfterRealProcessDeath() =
        verifyRecovery(P0ProcessDeathProtocol.DESTINATION_DOCUMENT_TREE)

    @Test
    fun recoveryReplacesTruncatedSafPhotoWithCompleteJournalSource() = runBlocking {
        val context = targetContext()
        assumeTrue(CameraCore.isSupported(context, CameraLens.BACK))
        documentProviderCall(context, P0DocumentsProvider.METHOD_RESET)
        val resolver = context.contentResolver
        val tree = P0DocumentsProvider.treeUri()
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        val id = UUID.randomUUID().toString()
        val name = "p0-$id.jpg"
        val folderName = "p0-$id"
        val folder = requireNotNull(DocumentsContract.createDocument(
            resolver, root, DocumentsContract.Document.MIME_TYPE_DIR, folderName,
        ))
        val truncated = requireNotNull(DocumentsContract.createDocument(resolver, folder, "image/jpeg", name))
        val source = File(pendingCaptureDirectory(context).apply { mkdirs() }, "$name.part")
        val bitmap = Bitmap.createBitmap(16, 12, Bitmap.Config.ARGB_8888)
        try {
            source.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
        } finally {
            bitmap.recycle()
        }
        val original = source.readBytes()
        requireNotNull(resolver.openOutputStream(truncated)).use { it.write(original, 0, original.size - 2) }
        val journal = PendingPhotoJournal.create(context)
        journal.record(PendingPhotoJournal.Entry(
            id, source.absolutePath, name, System.currentTimeMillis(), CameraLens.BACK.name,
            PendingPhotoJournal.Stage.SAVING, MediaDestination.DocumentTree(tree, folderName), attempts = 1,
        ))
        val core = CameraCore(context)
        try {
            val result = async(start = CoroutineStart.UNDISPATCHED) {
                core.events.first { it is CameraCoreEvent.RecoveredPhoto && it.photo.displayName == name }
            }
            core.openForDeviceTest(deviceConfig())
            val photo = (withTimeout(15_000L) { result.await() } as CameraCoreEvent.RecoveredPhoto).photo
            assertEquals(original.size.toLong(), photo.sizeBytes)
            assertArrayEquals(original, requireNotNull(resolver.openInputStream(photo.uri)).use { it.readBytes() })
            assertFalse(source.exists())
            assertFalse(freshJournal(context).load().any { it.id == id })
        } finally {
            core.closeAndAwait(15_000L)
            journal.remove(id)
            source.delete()
            documentProviderCall(context, P0DocumentsProvider.METHOD_RESET)
        }
    }

    private fun verifyRecovery(destination: String) = runBlocking {
        val context = targetContext()
        assumeTrue("a back camera is required", CameraCore.isSupported(context, CameraLens.BACK))
        if (destination == P0ProcessDeathProtocol.DESTINATION_DOCUMENT_TREE) {
            documentProviderCall(context, P0DocumentsProvider.METHOD_RESET)
        }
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
                    putString(P0ProcessDeathProtocol.EXTRA_DESTINATION, destination)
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
                    putString(P0ProcessDeathProtocol.EXTRA_DESTINATION, destination)
                }
            })

            val recovered = withTimeout(45_000L) { fixture.recovered.await() }
            assertEquals(expectedName, recovered.displayName)
            assertEquals(capturedAt, recovered.capturedAtMillis)
            assertEquals(CameraLens.BACK.name, recovered.lensName)
            assertEquals(16, recovered.width)
            assertEquals(12, recovered.height)
            assertEquals(0, recovered.pendingPhotos)
            when (destination) {
                P0ProcessDeathProtocol.DESTINATION_APP_PRIVATE ->
                    assertPrivatePhoto(context, recovered)
                P0ProcessDeathProtocol.DESTINATION_MEDIA_STORE ->
                    assertMediaStorePhoto(context, recovered)
                P0ProcessDeathProtocol.DESTINATION_DOCUMENT_TREE ->
                    assertDocumentTreePhoto(context, recovered)
                else -> throw AssertionError("unknown process-death fixture destination")
            }
            assertFalse(File(pendingCaptureDirectory(context), "$expectedName.part").exists())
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
                deletePublishedPhoto(context, destination, name)
                File(pendingCaptureDirectory(context), "$name.part").delete()
            }
            val journal = freshJournal(context)
            journal.load().filter {
                it.displayName == displayName || it.capturedAtMillis == capturedAt
            }.forEach { entry ->
                File(entry.temporaryPath).delete()
                deletePublishedPhoto(context, destination, entry.displayName)
                journal.remove(entry.id)
            }
            if (destination == P0ProcessDeathProtocol.DESTINATION_DOCUMENT_TREE) {
                documentProviderCall(context, P0DocumentsProvider.METHOD_RESET)
            }
        }
    }

    private fun assertPrivatePhoto(context: Context, photo: RecoveredPublication) {
        assertEquals(SCHEME_FILE, Uri.parse(photo.uri).scheme)
        val file = File(requireNotNull(photo.filePath))
        assertTrue("recovered photo is missing: $file", file.isFile && file.length() > 0L)
        assertEquals(file.length(), photo.sizeBytes)
        val decoded = BitmapFactory.decodeFile(file.absolutePath)
        assertNotNull("recovered output is not a decodable JPEG", decoded)
        assertEquals(16, decoded.width)
        assertEquals(12, decoded.height)
        assertEquals(1, File(context.filesDir, "photos").listFiles { candidate ->
            candidate.name == photo.displayName
        }.orEmpty().size)
    }

    private fun assertMediaStorePhoto(context: Context, photo: RecoveredPublication) {
        val uri = Uri.parse(photo.uri)
        assertEquals(ContentResolver.SCHEME_CONTENT, uri.scheme)
        assertNull(photo.filePath)
        context.contentResolver.query(
            uri,
            arrayOf(
                MediaStore.Images.Media.IS_PENDING,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.WIDTH,
                MediaStore.Images.Media.HEIGHT,
            ),
            null,
            null,
            null,
        ).use { cursor ->
            assertNotNull("MediaStore must return the recovered photo", cursor)
            assertTrue("MediaStore row is missing for $uri", cursor!!.moveToFirst())
            assertEquals(1, cursor.count)
            assertEquals(0, cursor.getInt(0))
            assertEquals(photo.sizeBytes, cursor.getLong(1))
            assertEquals(16, cursor.getInt(2))
            assertEquals(12, cursor.getInt(3))
        }
        context.contentResolver.openInputStream(uri).use { input ->
            assertNotNull("could not read the recovered MediaStore photo", input)
            val decoded = BitmapFactory.decodeStream(input)
            assertNotNull("recovered MediaStore output is not a decodable JPEG", decoded)
            assertEquals(16, decoded.width)
            assertEquals(12, decoded.height)
        }
        context.contentResolver.query(
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            arrayOf(MediaStore.Images.Media._ID),
            "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
            arrayOf(photo.displayName),
            null,
        ).use { cursor ->
            assertNotNull("MediaStore must query the recovered display name", cursor)
            assertEquals("photo was published more than once", 1, cursor!!.count)
        }
    }

    private fun assertDocumentTreePhoto(context: Context, photo: RecoveredPublication) {
        val uri = Uri.parse(photo.uri)
        assertEquals(ContentResolver.SCHEME_CONTENT, uri.scheme)
        assertNull(photo.filePath)
        context.contentResolver.openAssetFileDescriptor(uri, "r").use { descriptor ->
            assertNotNull("could not read the recovered document size", descriptor)
            assertEquals(photo.sizeBytes, descriptor!!.length)
        }
        context.contentResolver.openInputStream(uri).use { input ->
            assertNotNull("could not read the recovered document", input)
            val decoded = BitmapFactory.decodeStream(input)
            assertNotNull("recovered document output is not a decodable JPEG", decoded)
            assertEquals(16, decoded.width)
            assertEquals(12, decoded.height)
        }
        val snapshot = documentProviderCall(context, P0DocumentsProvider.METHOD_SNAPSHOT)
        assertEquals(
            "photo was published more than once",
            listOf(photo.displayName),
            snapshot.getStringArrayList(P0DocumentsProvider.EXTRA_DOCUMENTS).orEmpty(),
        )
    }

    private fun deletePublishedPhoto(context: Context, destination: String, displayName: String) {
        when (destination) {
            P0ProcessDeathProtocol.DESTINATION_MEDIA_STORE -> context.contentResolver.delete(
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${MediaStore.Images.Media.DISPLAY_NAME} = ?",
                arrayOf(displayName),
            )
            P0ProcessDeathProtocol.DESTINATION_APP_PRIVATE ->
                File(context.filesDir, "photos/$displayName").delete()
            P0ProcessDeathProtocol.DESTINATION_DOCUMENT_TREE -> Unit
            else -> throw AssertionError("unknown process-death fixture destination")
        }
    }

    private fun documentProviderCall(context: Context, method: String): Bundle = requireNotNull(
        context.contentResolver.call(
            Uri.parse("content://${P0DocumentsProvider.AUTHORITY}"),
            method,
            null,
            null,
        ),
    ) { "provider returned no result for $method" }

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

package com.recordingcamera.core.storage

import android.content.ContentResolver
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import com.recordingcamera.core.CameraError
import com.recordingcamera.core.CameraLens
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.SavedPhoto
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Stores stills inside a user-picked storage access framework tree.
 *
 * Uses [DocumentsContract] directly instead of `DocumentFile` so the module does not need the
 * extra `androidx.documentfile` dependency. The caller is responsible for holding a persistable
 * read/write grant on [MediaDestination.DocumentTree.treeUri].
 */
internal class DocumentTreePhotoSink(
    private val context: Context,
    private val destination: MediaDestination.DocumentTree,
) : PhotoSink {

    override suspend fun store(
        source: File,
        displayName: String,
        lens: CameraLens,
        capturedAtMillis: Long,
    ): SavedPhoto = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val (width, height) = MediaProbe.imageSize(source)
        if (width <= 0 || height <= 0 || !hasJpegMarkers(source)) {
            throw CameraError.StorageFailed(displayName, IOException("incomplete JPEG source"))
        }
        val folder = findOrCreateFolder(resolver)
        val folderId = DocumentsContract.getDocumentId(folder)
        findChild(resolver, destination.treeUri, folderId, displayName, isDirectory = false)?.let { existing ->
            val size = verifiedSize(resolver, existing, source)
            if (size != null) {
                source.delete()
                return@withContext SavedPhoto(
                    uri = existing,
                    displayName = displayName,
                    sizeBytes = size,
                    width = width,
                    height = height,
                    capturedAtMillis = capturedAtMillis,
                    lens = lens,
                )
            }
            if (!DocumentsContract.deleteDocument(resolver, existing)) {
                throw IOException("could not remove incomplete $existing")
            }
        }
        val fileUri = DocumentsContract.createDocument(resolver, folder, MIME_TYPE, displayName)
            ?: throw CameraError.StorageFailed(displayName, IOException("createDocument returned null"))

        val size = try {
            resolver.openOutputStream(fileUri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, DEFAULT_BUFFER_SIZE) }
            } ?: throw IOException("could not open $fileUri for writing")
        } catch (error: Throwable) {
            runCatching { DocumentsContract.deleteDocument(resolver, fileUri) }
            if (error is CancellationException) throw error
            throw CameraError.StorageFailed(displayName, error)
        }
        source.delete()

        SavedPhoto(
            uri = fileUri,
            displayName = displayName,
            sizeBytes = size,
            width = width,
            height = height,
            capturedAtMillis = capturedAtMillis,
            lens = lens,
        )
    }

    override suspend fun findExisting(
        displayName: String,
        lens: CameraLens,
        capturedAtMillis: Long,
    ): SavedPhoto? = findExisting(displayName, lens, capturedAtMillis, source = null)

    internal suspend fun findExisting(
        displayName: String,
        lens: CameraLens,
        capturedAtMillis: Long,
        source: File?,
    ): SavedPhoto? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val treeUri = destination.treeUri
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        val folder = findChild(resolver, treeUri, rootId, destination.folderName, isDirectory = true)
            ?: return@withContext null
        val folderId = DocumentsContract.getDocumentId(folder)
        val uri = findChild(resolver, treeUri, folderId, displayName, isDirectory = false)
            ?: return@withContext null
        val size = verifiedSize(resolver, uri, source) ?: return@withContext null
        val (width, height) = imageSize(resolver, uri)
        if (width == 0 || height == 0) return@withContext null
        SavedPhoto(
            uri = uri,
            displayName = displayName,
            sizeBytes = size,
            width = width,
            height = height,
            capturedAtMillis = capturedAtMillis,
            lens = lens,
        )
    }

    override suspend fun discard(photo: SavedPhoto) = withContext(Dispatchers.IO) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, photo.uri) }
        Unit
    }

    private fun verifiedSize(resolver: ContentResolver, uri: Uri, source: File?): Long? {
        // A SAF document is visible from createDocument onward, even if only its JPEG header was written.
        val actual = openImage(resolver, uri).use(::fingerprint) ?: return null
        val expected = source?.takeIf { it.isFile && it.length() > 0 }?.inputStream()?.use(::fingerprint)
        if (expected != null && (actual.size != expected.size || !actual.hash.contentEquals(expected.hash))) {
            return null
        }
        return actual.size
    }

    private data class JpegFingerprint(val size: Long, val hash: ByteArray)

    private fun fingerprint(input: InputStream): JpegFingerprint? {
        val stream = input.buffered()
        if (stream.read() != 0xff || stream.read() != 0xd8) return null
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var size = 2L
        var previous = 0xff
        var last = 0xd8
        while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
            size += count
            previous = if (count == 1) last else buffer[count - 2].toInt() and 0xff
            last = buffer[count - 1].toInt() and 0xff
        }
        return if (previous == 0xff && last == 0xd9) JpegFingerprint(size, digest.digest()) else null
    }

    private fun openImage(resolver: ContentResolver, uri: Uri): InputStream =
        resolver.openInputStream(uri) ?: throw IOException("could not open $uri for reading")

    private fun hasJpegMarkers(source: File): Boolean = RandomAccessFile(source, "r").use { file ->
        if (file.length() < 4L || file.readUnsignedShort() != 0xffd8) return false
        file.seek(file.length() - 2)
        file.readUnsignedShort() == 0xffd9
    }

    private fun imageSize(resolver: ContentResolver, uri: Uri): Pair<Int, Int> {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openImage(resolver, uri).use { input ->
            BitmapFactory.decodeStream(input, null, options)
        }
        return options.outWidth.coerceAtLeast(0) to options.outHeight.coerceAtLeast(0)
    }

    private fun findOrCreateFolder(resolver: ContentResolver): Uri {
        val treeUri = destination.treeUri
        val rootDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
        val rootDocument = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocumentId)

        findChild(resolver, treeUri, rootDocumentId, destination.folderName, isDirectory = true)
            ?.let { return it }

        return DocumentsContract.createDocument(
            resolver,
            rootDocument,
            DocumentsContract.Document.MIME_TYPE_DIR,
            destination.folderName,
        ) ?: throw CameraError.StorageFailed(
            destination.folderName,
            IOException("cannot create folder in $treeUri"),
        )
    }

    private fun findChild(
        resolver: ContentResolver,
        treeUri: Uri,
        parentDocumentId: String,
        displayName: String,
        isDirectory: Boolean,
    ): Uri? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocumentId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        resolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                val mimeType = cursor.getString(2) ?: continue
                val mimeMatches = if (isDirectory) {
                    mimeType == DocumentsContract.Document.MIME_TYPE_DIR
                } else {
                    mimeType.startsWith("image/")
                }
                if (name == displayName && mimeMatches) {
                    return DocumentsContract.buildDocumentUriUsingTree(
                        treeUri,
                        cursor.getString(0),
                    )
                }
            }
        } ?: throw IOException("could not query $childrenUri")
        return null
    }

    companion object {
        const val MIME_TYPE = "image/jpeg"
    }
}

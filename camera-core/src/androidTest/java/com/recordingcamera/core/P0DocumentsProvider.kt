package com.recordingcamera.core

import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class P0DocumentsProvider : DocumentsProvider() {
    private data class Entry(
        val id: String,
        val parentId: String,
        val displayName: String,
        val mimeType: String,
        val file: File,
    )

    private val lock = Any()
    private val entries = mutableMapOf<String, Entry>()
    private lateinit var rootDirectory: File
    private var failNextOpen = false
    private var blockNextOpen = false
    private var blocker: CountDownLatch? = null
    private var openAttempts = 0
    private var blockedCalls = 0
    private var openedCount = 0
    private var closedCount = 0

    override fun onCreate(): Boolean {
        rootDirectory = File(requireNotNull(context).noBackupFilesDir, ROOT_DIRECTORY)
        File(rootDirectory, ROOT_ID).mkdirs()
        return true
    }

    override fun queryRoots(projection: Array<out String>?): MatrixCursor {
        val columns = projection ?: DEFAULT_ROOT_PROJECTION
        return MatrixCursor(columns).apply {
            newRow().apply {
                columns.forEach { column ->
                    when (column) {
                        DocumentsContract.Root.COLUMN_ROOT_ID -> add(column, ROOT_ID)
                        DocumentsContract.Root.COLUMN_DOCUMENT_ID -> add(column, ROOT_ID)
                        DocumentsContract.Root.COLUMN_TITLE -> add(column, "P0 fault injection")
                        DocumentsContract.Root.COLUMN_FLAGS -> add(
                            column,
                            DocumentsContract.Root.FLAG_SUPPORTS_CREATE,
                        )
                        DocumentsContract.Root.COLUMN_MIME_TYPES -> add(column, "*/*")
                        else -> add(column, null)
                    }
                }
            }
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): MatrixCursor =
        MatrixCursor(projection ?: DEFAULT_DOCUMENT_PROJECTION).apply {
            synchronized(lock) { entry(documentId) }.let { entry ->
                includeDocument(this, projection ?: DEFAULT_DOCUMENT_PROJECTION, entry)
            }
        }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): MatrixCursor {
        val columns = projection ?: DEFAULT_DOCUMENT_PROJECTION
        val children = synchronized(lock) {
            entry(parentDocumentId)
            entries.values.filter { it.parentId == parentDocumentId }.sortedBy { it.displayName }
        }
        return MatrixCursor(columns).apply {
            children.forEach { child -> includeDocument(this, columns, child) }
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean =
        synchronized(lock) {
            var current = entries[documentId]
            val visited = mutableSetOf<String>()
            while (current != null && visited.add(current.id)) {
                if (current.parentId == parentDocumentId) return@synchronized true
                current = entries[current.parentId]
            }
            false
        }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String =
        synchronized(lock) {
            val parent = entry(parentDocumentId)
            val id = "doc-${UUID.randomUUID()}"
            val file = File(parent.file, displayName)
            val created = if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                file.mkdir()
            } else {
                file.createNewFile()
            }
            if (!created) throw IOException("could not create $displayName")
            entries[id] = Entry(id, parentDocumentId, displayName, mimeType, file)
            id
        }

    override fun deleteDocument(documentId: String): Unit = synchronized(lock) {
        val deleted = entry(documentId)
        if (deleted.file.exists() && !deleted.file.delete()) {
            throw IOException("could not delete ${deleted.displayName}")
        }
        if (documentId != ROOT_ID) entries.remove(documentId)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: android.os.CancellationSignal?,
    ): ParcelFileDescriptor {
        val writeOpen = 'w' in mode || 'a' in mode
        val entry: Entry
        val pendingBlock: CountDownLatch?
        synchronized(lock) {
            entry = entry(documentId)
            if (writeOpen) openAttempts++
            when {
                writeOpen && failNextOpen -> {
                    failNextOpen = false
                    throw SecurityException("injected document open denial")
                }
                writeOpen && blockNextOpen -> {
                    blockNextOpen = false
                    pendingBlock = blocker
                    blockedCalls++
                }
                else -> pendingBlock = null
            }
        }
        if (pendingBlock != null && !pendingBlock.await(BLOCK_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IOException("injected document open block was not released")
        }
        val descriptor = ParcelFileDescriptor.open(
            entry.file,
            ParcelFileDescriptor.parseMode(mode),
            Handler(Looper.getMainLooper()),
        ) {
            if (writeOpen) synchronized(lock) { closedCount++ }
        }
        if (writeOpen) synchronized(lock) { openedCount++ }
        return descriptor
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = when (method) {
        METHOD_RESET -> synchronized(lock) {
            blocker?.countDown()
            blocker = null
            failNextOpen = false
            blockNextOpen = false
            openAttempts = 0
            blockedCalls = 0
            openedCount = 0
            closedCount = 0
            entries.clear()
            rootDirectory.deleteRecursively()
            check(File(rootDirectory, ROOT_ID).mkdirs()) { "could not reset provider storage" }
            Bundle()
        }
        METHOD_FAIL_NEXT_OPEN -> synchronized(lock) {
            failNextOpen = true
            Bundle()
        }
        METHOD_BLOCK_NEXT_OPEN -> synchronized(lock) {
            check(blocker == null) { "a provider block is already armed" }
            blocker = CountDownLatch(1)
            blockNextOpen = true
            Bundle()
        }
        METHOD_RELEASE_OPEN -> synchronized(lock) {
            blocker?.countDown()
            blocker = null
            Bundle()
        }
        METHOD_SNAPSHOT -> synchronized(lock) {
            Bundle().apply {
                putInt(EXTRA_OPEN_ATTEMPTS, openAttempts)
                putInt(EXTRA_BLOCKED_CALLS, blockedCalls)
                putInt(EXTRA_OPENED_COUNT, openedCount)
                putInt(EXTRA_CLOSED_COUNT, closedCount)
                putStringArrayList(
                    EXTRA_DOCUMENTS,
                    ArrayList(entries.values.filter {
                        it.mimeType != DocumentsContract.Document.MIME_TYPE_DIR
                    }.map { it.displayName }.sorted()),
                )
            }
        }
        else -> super.call(method, arg, extras) ?: Bundle()
    }

    private fun entry(documentId: String): Entry = if (documentId == ROOT_ID) {
        Entry(
            id = ROOT_ID,
            parentId = "",
            displayName = ROOT_ID,
            mimeType = DocumentsContract.Document.MIME_TYPE_DIR,
            file = File(rootDirectory, ROOT_ID),
        )
    } else {
        entries[documentId] ?: throw FileNotFoundException(documentId)
    }

    private fun includeDocument(cursor: MatrixCursor, projection: Array<out String>, entry: Entry) {
        cursor.newRow().apply {
            projection.forEach { column ->
                when (column) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> add(column, entry.id)
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME -> add(column, entry.displayName)
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> add(column, entry.mimeType)
                    DocumentsContract.Document.COLUMN_FLAGS -> add(
                        column,
                        if (entry.mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                            DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE or
                                DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                        } else {
                            DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                                DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                        },
                    )
                    DocumentsContract.Document.COLUMN_SIZE -> add(column, entry.file.length())
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED -> add(column, entry.file.lastModified())
                    else -> add(column, null)
                }
            }
        }
    }

    companion object {
        const val AUTHORITY = "com.recordingcamera.core.test.p0.documents"
        const val ROOT_ID = "root"
        const val METHOD_RESET = "reset"
        const val METHOD_FAIL_NEXT_OPEN = "failNextOpen"
        const val METHOD_BLOCK_NEXT_OPEN = "blockNextOpen"
        const val METHOD_RELEASE_OPEN = "releaseOpen"
        const val METHOD_SNAPSHOT = "snapshot"
        const val EXTRA_OPEN_ATTEMPTS = "openAttempts"
        const val EXTRA_BLOCKED_CALLS = "blockedCalls"
        const val EXTRA_OPENED_COUNT = "openedCount"
        const val EXTRA_CLOSED_COUNT = "closedCount"
        const val EXTRA_DOCUMENTS = "documents"

        private const val ROOT_DIRECTORY = "camera-core-p0-provider"
        private const val BLOCK_TIMEOUT_SECONDS = 30L
        private val DEFAULT_ROOT_PROJECTION = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
        )
        private val DEFAULT_DOCUMENT_PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_FLAGS,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        fun treeUri(): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, ROOT_ID)
    }
}

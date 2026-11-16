package com.recordingcamera.core.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import com.recordingcamera.core.MediaDestination
import com.recordingcamera.core.QuarantinedVideo
import java.io.File
import java.io.IOException

/** Durable index of rejected recordings; these are never normal saved-media events. */
internal class QuarantinedVideoStore(private val context: Context) {
    private val file = File(context.noBackupFilesDir, "camera-core/quarantined_videos.tsv")
    private val lock = Any()

    fun record(
        location: QuarantinedVideoLocation,
        destination: MediaDestination,
        quarantinedAtMillis: Long,
    ): QuarantinedVideo = synchronized(lock) {
        val entry = QuarantinedVideo(
            id = location.displayName.substringBeforeLast('.'),
            displayName = location.displayName,
            uri = location.uri,
            file = location.file,
            quarantinedAtMillis = quarantinedAtMillis,
            destination = destination,
        )
        file.parentFile?.mkdirs()
        file.appendText(format(entry) + "\n")
        entry
    }

    fun list(): List<QuarantinedVideo> = synchronized(lock) {
        if (!file.isFile) return emptyList()
        val entries = linkedMapOf<String, QuarantinedVideo>()
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            if (line.startsWith("-\t")) {
                entries.remove(line.substringAfter('\t'))
            } else {
                parse(line)?.let { entries[it.id] = it }
            }
        }
        entries.values.toList()
    }

    fun delete(id: String): Boolean = synchronized(lock) {
        val entry = list().firstOrNull { it.id == id } ?: return false
        entry.file?.let { file ->
            if (file.exists() && !file.delete()) throw IOException("could not delete ${file.absolutePath}")
        }
        entry.uri?.takeIf { it.scheme == "content" }?.let { uri ->
            when (entry.destination) {
                is MediaDestination.DocumentTree -> {
                    if (!DocumentsContract.deleteDocument(context.contentResolver, uri)) {
                        throw IOException("could not delete quarantined document $uri")
                    }
                }
                else -> context.contentResolver.delete(uri, null, null)
            }
        }
        file.parentFile?.mkdirs()
        file.appendText("-\t${entry.id}\n")
        true
    }

    private fun format(entry: QuarantinedVideo): String {
        val (kind, first, second) = when (val destination = entry.destination) {
            MediaDestination.AppPrivate -> Triple("A", "", "")
            is MediaDestination.Gallery -> Triple("G", destination.relativePath, "")
            is MediaDestination.DocumentTree ->
                Triple("D", destination.treeUri.toString(), destination.folderName)
        }
        return listOf(
            entry.id,
            escape(entry.displayName),
            entry.uri?.toString()?.let(::escape).orEmpty(),
            entry.file?.absolutePath?.let(::escape).orEmpty(),
            entry.quarantinedAtMillis.toString(),
            kind,
            escape(first),
            escape(second),
        ).joinToString("\t")
    }

    private fun parse(line: String): QuarantinedVideo? {
        val parts = line.split('\t')
        if (parts.size != 8) return null
        val timestamp = parts[4].toLongOrNull() ?: return null
        val destination = when (parts[5]) {
            "A" -> MediaDestination.AppPrivate
            "G" -> MediaDestination.Gallery(unescape(parts[6]))
            "D" -> MediaDestination.DocumentTree(unescape(parts[6]).toUri(), unescape(parts[7]))
            else -> return null
        }
        return QuarantinedVideo(
            id = parts[0],
            displayName = unescape(parts[1]),
            uri = parts[2].takeIf { it.isNotEmpty() }?.let(::unescape)?.toUri(),
            file = parts[3].takeIf { it.isNotEmpty() }?.let(::unescape)?.let(::File),
            quarantinedAtMillis = timestamp,
            destination = destination,
        )
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\t", "\\t")
        .replace("\n", "\\n")

    private fun unescape(value: String): String {
        val result = StringBuilder(value.length)
        var index = 0
        while (index < value.length) {
            if (value[index] == '\\' && index + 1 < value.length) {
                when (value[index + 1]) {
                    't' -> result.append('\t')
                    'n' -> result.append('\n')
                    '\\' -> result.append('\\')
                    else -> result.append(value[index + 1])
                }
                index += 2
            } else {
                result.append(value[index++])
            }
        }
        return result.toString()
    }
}

internal data class QuarantinedVideoLocation(
    val displayName: String,
    val uri: Uri?,
    val file: File?,
)

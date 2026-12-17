package de.uditkaro.rax.ui.terminal

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import de.uditkaro.rax.rex.UploadFile
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * Files on their way to the computer, or one on its way from it when [incoming]: [name] is the first one's, and
 * [done] counts the bytes of all.
 */
data class Transfer(val name: String, val count: Int, val done: Long, val total: Long, val incoming: Boolean = false) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * The file behind [uri], with its name and size. Rex needs the exact size before the bytes, so a file
 * whose app does not tell its size is copied into [temps] first.
 */
internal fun Context.uploadFile(uri: Uri, temps: MutableList<File>): UploadFile {
    var name: String? = null
    var size: Long? = null
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
        if (c.moveToFirst()) {
            name = c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getString)
            size = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong)
        }
    }
    val fileName = name?.takeIf { it.isNotBlank() } ?: defaultName(contentResolver.getType(uri))
    val open = { contentResolver.openInputStream(uri) ?: throw FileNotFoundException(uri.toString()) }
    size?.takeIf { it >= 0 }?.let { return UploadFile(fileName, it, open) }

    val copy = File(cacheDir, "sending").apply { mkdirs() }.resolve(UUID.randomUUID().toString())
    temps += copy
    open().use { input -> copy.outputStream().use { input.copyTo(it) } }
    return UploadFile(fileName, copy.length()) { copy.inputStream() }
}

/** A name for a file whose app gives none, with the extension of its type. */
private fun defaultName(mimeType: String?): String {
    val extension = mimeType?.let { MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
    val base = when (mimeType?.substringBefore('/')) {
        "image" -> "image"
        "video" -> "video"
        "audio" -> "audio"
        else -> "file"
    }
    return if (extension != null) "$base.$extension" else base
}

/** A file on its way into the phone's Downloads. Other apps see it only once [publish] has run. */
internal class PendingDownload(private val resolver: ContentResolver, private val uri: Uri, val stream: OutputStream) {
    /** Shows the file to other apps, and returns the name Downloads gave it. */
    fun publish(): String? {
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        return resolver.query(uri, arrayOf(MediaStore.Downloads.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
    }

    fun discard() {
        resolver.delete(uri, null, null)
    }
}

/** A new file called [name] in the phone's Downloads. Android adds a number to the name of a file that exists. */
internal fun Context.newDownload(name: String): PendingDownload {
    val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, name)
        put(MediaStore.Downloads.MIME_TYPE, type ?: "application/octet-stream")
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Downloads took no file")
    val stream = try {
        contentResolver.openOutputStream(uri) ?: throw FileNotFoundException(uri.toString())
    } catch (e: Exception) {
        contentResolver.delete(uri, null, null)
        throw e
    }
    return PendingDownload(contentResolver, uri, stream)
}

package de.uditkaro.rax.ui.terminal

import android.app.Application
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.annotation.StringRes
import de.uditkaro.rax.R
import de.uditkaro.rax.rex.RexException
import de.uditkaro.rax.rex.RexHost
import de.uditkaro.rax.rex.UploadFile
import de.uditkaro.rax.rex.download
import de.uditkaro.rax.rex.upload
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Files on their way to the computer, or one on its way from it when [incoming]: [name] is the first one's, and
 * [done] counts the bytes of all.
 */
data class Transfer(val name: String, val count: Int, val done: Long, val total: Long, val incoming: Boolean = false) {
    /**
     * How far it is, from 0 to 1. Null while that is unknown: Rex gave no size, or more bytes came than the size it
     * gave, as for a file that grows while Rex reads it.
     */
    val fraction: Float? get() = if (total > 0 && done <= total) done.toFloat() / total else null
}

/** Work that runs one item after another in [scope]. [stop] ends the item under way and those that wait. */
internal class TransferQueue(scope: CoroutineScope) {
    private val items = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
    private var last: Job? = null

    /** Runs [work] after the items before it. [onEnd] runs once it has ended, also when a stop came before it started. */
    fun add(onEnd: () -> Unit = {}, work: suspend () -> Unit) {
        val before = last
        last = items.launch {
            before?.join()
            work()
        }.also { it.invokeOnCompletion { onEnd() } }
    }

    fun stop() {
        items.coroutineContext.cancelChildren()
    }
}

/**
 * The app's file transfers, one after another. They run in the app's scope, so they go on after the terminal screen
 * that started them leaves, and the toast that says how one ended shows wherever the user is. Any terminal screen
 * shows the one under way. Its methods are for the main thread.
 */
class Transfers(private val app: Application, scope: CoroutineScope) {
    private val queue = TransferQueue(CoroutineScope(scope.coroutineContext + Dispatchers.Main))
    private val current = MutableStateFlow<Transfer?>(null)

    /** The transfer under way, or null. */
    val shown: StateFlow<Transfer?> = current.asStateFlow()

    /**
     * Sends the files behind [uris] to the computer of [rex], and pane [blockId] gets their paths as a paste.
     * [release] runs once the send has ended, also when it was stopped before it started.
     */
    fun send(rex: RexHost, sessionId: String, blockId: String, uris: List<Uri>, release: () -> Unit) = queue.add(onEnd = release) {
        val temps = ArrayList<File>()
        try {
            val files = try {
                withContext(Dispatchers.IO) { uris.map { app.uploadFile(it, temps) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Couldn't read a file to send", e)
                toast(sendFailure(null, uris.size))
                return@add
            }
            val total = files.sumOf { it.size }
            val first = files.first().name
            current.value = Transfer(first, files.size, 0, total)
            rex.upload(sessionId, blockId, files) { sent -> current.value = Transfer(first, files.size, sent, total) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't send ${uris.size} file(s)", e)
            toast(sendFailure(e, uris.size))
        } finally {
            current.value = null
            withContext(NonCancellable + Dispatchers.IO) { temps.forEach { it.delete() } }
        }
    }

    /** Saves the file at [path] on the computer that runs pane [blockId] to the phone's Downloads. */
    fun receive(rex: RexHost, sessionId: String, blockId: String, path: String) = queue.add {
        var saving: PendingDownload? = null
        try {
            var name = path.substringAfterLast('/').substringAfterLast('\\')
            var total = 0L
            current.value = Transfer(name, 1, 0, total, incoming = true)
            rex.download(
                sessionId, blockId, path,
                open = { file ->
                    name = file.name
                    total = file.size
                    app.newDownload(name).also { saving = it }.stream
                },
                progress = { read -> current.value = Transfer(name, 1, read, total, incoming = true) },
            )
            val saved = withContext(Dispatchers.IO) { saving?.publish() } ?: name
            saving = null
            Toast.makeText(app, app.getString(R.string.receive_saved, saved), Toast.LENGTH_SHORT).show()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Couldn't get a file", e)
            toast(receiveFailure(e))
        } finally {
            current.value = null
            saving?.let { withContext(NonCancellable + Dispatchers.IO) { runCatching { it.discard() } } }
        }
    }

    /** Stops the transfer under way and those waiting. Rex then types nothing and keeps nothing of a send. */
    fun stop() = queue.stop()

    private fun toast(@StringRes message: Int) = Toast.makeText(app, message, Toast.LENGTH_SHORT).show()

    private companion object {
        const val TAG = "Transfers"
    }
}

/** What a toast says about a send of [count] files that failed with [e], or before Rex took it when [e] is null. */
@StringRes
internal fun sendFailure(e: Exception?, count: Int): Int = when {
    e is RexException && e.code == "method_not_found" -> R.string.send_needs_update
    e is RexException && e.code == "too_large" -> R.string.send_too_large
    e is RexException && e.replyLost -> R.string.action_failed_offline
    count > 1 -> R.string.send_failed_many
    else -> R.string.send_failed
}

/** What a toast says about a file from the computer that did not arrive because of [e]. */
@StringRes
internal fun receiveFailure(e: Exception): Int = when {
    e is RexException && e.replyLost -> R.string.action_failed_offline
    // No such file, or a link that leads nowhere.
    e is RexException && e.code == "not_found" -> R.string.receive_not_found
    // A file Rex may not read.
    e is RexException && e.code == "bad_request" -> R.string.receive_denied
    else -> R.string.receive_failed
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

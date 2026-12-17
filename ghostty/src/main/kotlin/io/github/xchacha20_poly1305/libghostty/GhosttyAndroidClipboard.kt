package io.github.xchacha20_poly1305.libghostty

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import java.io.ByteArrayOutputStream

/** The Android primary clip. */
public class GhosttyAndroidClipboard(context: Context) : GhosttyClipboard {
    private val context = context.applicationContext
    private val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

    override fun hasText(): Boolean = manager.hasPrimaryClip()

    override fun getText(): String? {
        val item = primaryItem() ?: return null
        // Reading a file's text can take long; readTextFile does that.
        if (item.text == null && item.uri?.scheme == ContentResolver.SCHEME_CONTENT) return null
        return item.coerceToText(context)?.toString()
    }

    override fun setText(text: String) {
        manager.setPrimaryClip(ClipData.newPlainText(null, text))
    }

    override fun getFile(): Uri? {
        val clip = manager.primaryClip?.takeIf { it.itemCount > 0 } ?: return null
        val item = clip.getItemAt(0)
        val uri = item.uri ?: return null
        // A text file's contents paste as text.
        if (item.text != null || uri.scheme != ContentResolver.SCHEME_CONTENT || clip.description.hasMimeType("text/*")) return null
        return uri
    }

    override fun readTextFile(maxBytes: Int): ByteArray? {
        val item = primaryItem() ?: return null
        if (item.text != null) return null
        val uri = item.uri?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: return null
        return try {
            // As ClipData.Item.coerceToText reads it, but only up to maxBytes.
            context.contentResolver.openTypedAssetFileDescriptor(uri, "text/*", null)?.use { descriptor ->
                descriptor.createInputStream().use { input ->
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(8192)
                    while (out.size() < maxBytes) {
                        val read = input.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
                        if (read < 0) break
                        out.write(buffer, 0, read)
                    }
                    out.toByteArray()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun primaryItem(): ClipData.Item? = manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
}

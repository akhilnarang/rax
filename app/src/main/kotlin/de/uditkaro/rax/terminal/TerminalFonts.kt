package de.uditkaro.rax.terminal

import android.content.Context
import android.graphics.Typeface
import android.graphics.fonts.Font
import android.graphics.fonts.FontFamily
import android.graphics.fonts.FontStyle
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.channels.FileChannel
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The terminal's fonts: the families bundled in `assets/fonts` and the ones the user adds from
 * files. Every typeface falls back to the Nerd Font icons, then to JuliaMono for symbols the font
 * lacks, then to the system's monospace for CJK and other scripts. JuliaMono comes before the
 * system fonts, so symbols such as ⏺ and ⏸ draw as text, the way desktop terminals show them.
 */
class TerminalFonts(private val context: Context) {

    @Serializable
    data class Bundled(
        val id: String,
        val name: String,
        val version: String,
        val license: String,
        val source: String,
        val styles: List<String>,
        val variable: Boolean = false,
    )

    @Serializable
    private data class Imported(val id: String, val name: String, val faces: List<ImportedFace>)

    /**
     * One face of an imported family. [file] is relative to the fonts folder. Earlier versions kept a copy
     * of the file in each family's own folder and named it from there, without a folder.
     */
    @Serializable
    private data class ImportedFace(val file: String, val index: Int, val weight: Int, val italic: Boolean)

    data class Choice(val id: String, val name: String, val imported: Boolean)

    sealed interface ImportResult {
        data class Added(val names: List<String>) : ImportResult
        data class Failed(val reason: Reason) : ImportResult
        enum class Reason { NotAFont, NotMonospaced, Unreadable, TooLarge, NotSaved }
    }

    /** Why an import stopped. */
    internal class ImportFailure(val reason: ImportResult.Reason) : Exception(reason.name)

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = false }
    private val assets = context.assets
    private val dir = File(context.filesDir, "fonts")
    private val manifest = File(dir, "imported.json")

    // Where an import keeps a picked file until its faces are added. It is inside the fonts folder, and
    // not in the cache, because a file made in the cache counts as cache for as long as it exists.
    private val incoming = File(dir, "incoming")
    private val lock = Mutex()

    init {
        // An import that the process ended during leaves its files here.
        incoming.deleteRecursively()
    }

    val bundled: List<Bundled> = assets.open("fonts/fonts.json").bufferedReader().use {
        json.decodeFromString<List<Bundled>>(it.readText())
    }

    private val _imported = MutableStateFlow(readManifest())
    private val imported get() = _imported.value

    val bundledChoices: List<Choice> = bundled.map { Choice(it.id, it.name, imported = false) }

    val importedChoices: StateFlow<List<Choice>> get() = _importedChoices.asStateFlow()
    private val _importedChoices = MutableStateFlow(imported.map { Choice(it.id, it.name, imported = true) })

    private val full = ConcurrentHashMap<String, Typeface>()
    private val previews = ConcurrentHashMap<String, Typeface>()

    private val _version = MutableStateFlow(0)

    /**
     * Goes up after each import. An import can change the faces of a family that is already there, which
     * keeps its ID, so a screen that shows a font loads it again then.
     */
    val version: StateFlow<Int> = _version.asStateFlow()

    private val fallbacks: List<FontFamily> by lazy {
        listOf("fonts/symbols-nerd/regular.ttf", "fonts/juliamono/regular.ttf").map { path ->
            FontFamily.Builder(Font.Builder(assets, path).build()).build()
        }
    }

    fun name(id: String): String =
        bundled.firstOrNull { it.id == id }?.name ?: imported.firstOrNull { it.id == id }?.name ?: bundled.first().name

    fun exists(id: String) = bundled.any { it.id == id } || imported.any { it.id == id }

    /** The full family (regular, bold, italics) for the terminal. Slow the first time; call off the main thread. */
    fun typeface(id: String): Typeface {
        val key = if (exists(id)) id else bundled.first().id
        return full.getOrPut(key) { build(key, previewOnly = false) }
    }

    /** Just the regular face, for showing a font's name in itself in the picker. */
    fun preview(id: String): Typeface = previews.getOrPut(id) { build(id, previewOnly = true) }

    /** [typeface] if it is already built, so a screen can draw with it from its first frame. */
    fun cachedTypeface(id: String): Typeface? = full[if (exists(id)) id else bundled.first().id]

    /** [preview] if it is already built. */
    fun cachedPreview(id: String): Typeface? = previews[id]

    private fun build(id: String, previewOnly: Boolean): Typeface = try {
        val fonts = bundled.firstOrNull { it.id == id }?.let { bundledFonts(it, previewOnly) }
            ?: imported.first { it.id == id }.let { importedFonts(it, previewOnly) }
        val family = FontFamily.Builder(fonts.first()).apply { fonts.drop(1).forEach(::addFont) }.build()
        Typeface.CustomFallbackBuilder(family)
            .apply { fallbacks.forEach(::addCustomFallback) }
            .setSystemFallback("monospace")
            .build()
    } catch (e: Exception) {
        Log.w(TAG, "font $id failed to load", e)
        Typeface.MONOSPACE
    }

    private fun bundledFonts(entry: Bundled, previewOnly: Boolean): List<Font> {
        val base = "fonts/${entry.id}"
        if (entry.variable) {
            val faces = listOf(
                Triple("upright.ttf", 400, false), Triple("upright.ttf", 700, false),
                Triple("italic.ttf", 400, true), Triple("italic.ttf", 700, true),
            ).let { if (previewOnly) it.take(1) else it }
            return faces.map { (file, weight, italic) ->
                Font.Builder(assets, "$base/$file")
                    .setFontVariationSettings("'wght' $weight")
                    .setWeight(weight)
                    .setSlant(if (italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT)
                    .build()
            }
        }
        val styles = if (previewOnly) listOf("regular") else entry.styles
        return styles.map { style ->
            Font.Builder(assets, "$base/$style.ttf")
                .setWeight(if (style.startsWith("bold")) 700 else 400)
                .setSlant(if (style.endsWith("italic")) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT)
                .build()
        }
    }

    private fun importedFonts(entry: Imported, previewOnly: Boolean): List<Font> {
        val faces = if (previewOnly) {
            listOf(entry.faces.minBy { (if (it.italic) 1000 else 0) + kotlin.math.abs(it.weight - 400) })
        } else {
            // A family can hold one face per weight and slant.
            entry.faces.distinctBy { it.weight to it.italic }
        }
        return faces.map { face ->
            Font.Builder(File(dir, face.file))
                .setTtcIndex(face.index)
                .setWeight(face.weight)
                .setSlant(if (face.italic) FontStyle.FONT_SLANT_ITALIC else FontStyle.FONT_SLANT_UPRIGHT)
                .build()
        }
    }

    /**
     * Adds the faces in [uris], grouped into families by their font names, so picking Regular,
     * Bold and Italic files together gives one family. A family that is already there gains the
     * new faces, and a new face replaces the one it has with the same weight and slant. Each file
     * is stored once, and every family with faces in it uses that copy.
     */
    suspend fun import(uris: List<Uri>): ImportResult = withContext(Dispatchers.IO) {
        incoming.mkdirs()
        val read = ArrayList<Picked>()
        try {
            // Files are read without the lock, so a long read does not hold up removing a font.
            for (uri in uris) {
                ensureActive()
                read += pick(uri, File(incoming, UUID.randomUUID().toString()))
            }
            if (read.any { picked -> picked.faces.none { it.monospaced } }) throw ImportFailure(ImportResult.Reason.NotMonospaced)
            lock.withLock { add(read) }
        } catch (e: ImportFailure) {
            ImportResult.Failed(e.reason)
        } finally {
            // The files that were not moved into the fonts folder.
            read.forEach { it.file.delete() }
        }
    }

    /** A picked file, copied to [file], and what it holds. */
    private class Picked(val file: File, val kind: OpenType.Kind, val faces: List<OpenType.Face>)

    /** Copies the file at [uri] to [to] and reads its faces. */
    private fun pick(uri: Uri, to: File): Picked {
        val size = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
            }
        }.getOrNull()
        if (size != null && size > MAX_FILE_BYTES) throw ImportFailure(ImportResult.Reason.TooLarge)
        try {
            val kind = context.contentResolver.openInputStream(uri)?.use { copyFont(it, to, MAX_FILE_BYTES) }
                ?: throw ImportFailure(ImportResult.Reason.Unreadable)
            // Mapped, so a large collection is not read into memory whole.
            val faces = FileInputStream(to).channel.use { channel ->
                val buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size())
                runCatching { OpenType.read(buffer) }.getOrElse { throw ImportFailure(ImportResult.Reason.NotAFont) }
            }
            return Picked(to, kind, faces)
        } catch (e: Exception) {
            to.delete()
            if (e is ImportFailure) throw e
            Log.w(TAG, "could not read $uri", e)
            throw ImportFailure(ImportResult.Reason.Unreadable)
        }
    }

    /** Moves the files in [picked] into the fonts folder and adds their monospaced faces. Call with [lock] held. */
    private fun add(picked: List<Picked>): ImportResult {
        val families = imported.associateBy { it.id }.toMutableMap()
        val before = filesOf(families.values)
        val created = ArrayList<String>()
        val added = LinkedHashSet<String>()
        try {
            File(dir, FILES).mkdirs()
            for (p in picked) {
                val path = "$FILES/${UUID.randomUUID()}.${p.kind.extension}"
                check(p.file.renameTo(File(dir, path))) { "could not move ${p.file}" }
                created += path
                for ((family, familyFaces) in p.faces.filter { it.monospaced }.groupBy { it.family }) {
                    val id = familyId(family) { families[it]?.name }
                    val existing = families[id]?.faces.orEmpty()
                    val newFaces = familyFaces.map { ImportedFace(path, it.index, it.weight, it.italic) }
                    families[id] = Imported(id, family, (newFaces + existing).distinctBy { it.weight to it.italic })
                    added += family
                    full.remove(id)
                    previews.remove(id)
                }
            }
            save(families.values.sortedBy { it.name.lowercase() })
        } catch (e: Exception) {
            Log.w(TAG, "could not save imported fonts", e)
            created.forEach { File(dir, it).delete() }
            return ImportResult.Failed(ImportResult.Reason.NotSaved)
        }
        // Files whose faces were all replaced, by this import's own later files too.
        deleteFiles(before + created - filesOf(families.values))
        _version.update { it + 1 }
        return ImportResult.Added(added.toList())
    }

    /** Removes an imported font. Returns false if the list of fonts could not be saved, and the font stays. */
    suspend fun remove(id: String): Boolean = withContext(Dispatchers.IO) {
        lock.withLock {
            val before = filesOf(imported)
            val rest = imported.filterNot { it.id == id }
            val saved = runCatching { save(rest) }
            saved.exceptionOrNull()?.let { Log.w(TAG, "could not remove font $id", it) }
            if (saved.isSuccess) {
                deleteFiles(before - filesOf(rest))
                full.remove(id)
                previews.remove(id)
            }
            saved.isSuccess
        }
    }

    private fun filesOf(families: Collection<Imported>): Set<String> = families.flatMap { f -> f.faces.map { it.file } }.toSet()

    /** Deletes the font files at [paths], and a family's folder of an earlier version once it is empty. */
    private fun deleteFiles(paths: Set<String>) {
        for (path in paths) {
            val file = File(dir, path)
            file.delete()
            file.parentFile?.takeIf { it != dir && it.name != FILES && it.list().isNullOrEmpty() }?.delete()
        }
    }

    private fun save(list: List<Imported>) {
        dir.mkdirs()
        val tmp = File(dir, "imported.json.tmp")
        tmp.writeText(json.encodeToString(list))
        check(tmp.renameTo(manifest)) { "could not replace $manifest" }
        _imported.value = list
        _importedChoices.update { list.map { Choice(it.id, it.name, imported = true) } }
    }

    private fun readManifest(): List<Imported> = runCatching {
        json.decodeFromString<List<Imported>>(manifest.readText()).map { family ->
            family.copy(faces = family.faces.map { if ('/' in it.file) it else it.copy(file = "${family.id}/${it.file}") })
        }
    }.getOrDefault(emptyList())

    internal companion object {
        private const val TAG = "TerminalFonts"

        /** The folder, inside the fonts folder, that holds the imported files. */
        private const val FILES = "files"

        /**
         * The largest file Rax imports. Font files, even large collections for Chinese, Japanese and
         * Korean, are far smaller, so a larger file is one picked by mistake, such as a video.
         */
        const val MAX_FILE_BYTES = 512L * 1024 * 1024

        /**
         * Copies [input] to [to] if it starts as a font file does and holds at most [maxBytes], and returns
         * the kind of font file it is. A file that is not a font is read no further than its first bytes.
         */
        fun copyFont(input: InputStream, to: File, maxBytes: Long): OpenType.Kind {
            val header = ByteArray(OpenType.HEADER_BYTES)
            var n = 0
            while (n < header.size) {
                val r = input.read(header, n, header.size - n)
                if (r < 0) break
                n += r
            }
            val kind = OpenType.kindOf(header.copyOf(n)) ?: throw ImportFailure(ImportResult.Reason.NotAFont)
            var total = n.toLong()
            to.outputStream().use { out ->
                out.write(header, 0, n)
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val r = input.read(buffer)
                    if (r < 0) break
                    total += r
                    if (total > maxBytes) throw ImportFailure(ImportResult.Reason.TooLarge)
                    out.write(buffer, 0, r)
                }
            }
            return kind
        }

        /**
         * The ID of the imported family named [family], from its name. A name with no Latin letters or digits, or
         * one whose ID another family has ([nameOf] gives the name of the family with an ID), gets an ID from a hash
         * of the whole name.
         */
        fun familyId(family: String, nameOf: (id: String) -> String?): String {
            val slug = family.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            val id = "user-$slug"
            if (slug.isNotEmpty() && nameOf(id).let { it == null || it == family }) return id
            return "user-" + family.hashCode().toUInt().toString(16)
        }
    }
}

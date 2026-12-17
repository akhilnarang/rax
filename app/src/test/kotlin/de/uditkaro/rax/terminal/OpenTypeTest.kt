package de.uditkaro.rax.terminal

import java.io.File
import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenTypeTest {
    private val fonts = File("src/main/assets/fonts")

    private fun face(path: String) = OpenType.read(File(fonts, path).readBytes()).single()

    @Test
    fun readsFamilyStyleAndWeight() {
        val regular = face("jetbrains-mono/regular.ttf")
        assertEquals("JetBrains Mono", regular.family)
        assertEquals(400, regular.weight)
        assertFalse(regular.italic)
        assertTrue(regular.monospaced)

        val boldItalic = face("jetbrains-mono/bolditalic.ttf")
        assertEquals("JetBrains Mono", boldItalic.family)
        assertEquals(700, boldItalic.weight)
        assertTrue(boldItalic.italic)
    }

    @Test
    fun everyBundledFontIsMonospaced() {
        fonts.listFiles()!!.filter { it.isDirectory && it.name != "symbols-nerd" }.forEach { dir ->
            dir.listFiles { f -> f.extension == "ttf" }!!.forEach { file ->
                val faces = OpenType.read(file.readBytes())
                assertTrue("${file.path} should be monospaced", faces.all { it.monospaced })
            }
        }
    }

    @Test
    fun proportionalFontIsDetected() {
        val ui = OpenType.read(File("src/main/res/font/google_sans_flex.ttf").readBytes()).single()
        assertEquals("Google Sans Flex", ui.family)
        assertFalse(ui.monospaced)
    }

    @Test(expected = OpenType.NotAFont::class)
    fun rejectsOtherFiles() {
        OpenType.read("not a font at all, just some text".toByteArray())
    }

    @Test(expected = OpenType.NotAFont::class)
    fun rejectsTruncatedFonts() {
        OpenType.read(File(fonts, "jetbrains-mono/regular.ttf").readBytes().copyOf(300))
    }

    @Test
    fun readsAMappedFile() {
        val file = File(fonts, "jetbrains-mono/regular.ttf")
        val mapped = java.io.FileInputStream(file).channel.use { it.map(java.nio.channels.FileChannel.MapMode.READ_ONLY, 0, it.size()) }
        assertEquals(OpenType.read(file.readBytes()), OpenType.read(mapped))
    }

    @Test
    fun tellsTheKindOfAFileFromItsFirstBytes() {
        assertEquals(OpenType.Kind.TrueType, OpenType.kindOf(File(fonts, "jetbrains-mono/regular.ttf").readBytes().copyOf(4)))
        assertEquals(OpenType.Kind.Collection, OpenType.kindOf("ttcf".toByteArray()))
        assertEquals(OpenType.Kind.OpenType, OpenType.kindOf("OTTO....".toByteArray()))
        assertEquals(OpenType.Kind.TrueType, OpenType.kindOf("true".toByteArray()))
        assertNull(OpenType.kindOf("\u0000\u0000\u0000 ftypisom".toByteArray()))
        assertNull(OpenType.kindOf("ttc".toByteArray()))
        assertNull(OpenType.kindOf(ByteArray(0)))
    }

    // A cmap that claims about four billion groups, in a collection whose 256 faces all point at it. Reading
    // every claimed group for every face would take hours.
    @Test(timeout = 10_000)
    fun aCmapThatClaimsBillionsOfGroupsIsReadQuickly() {
        val groups = format12(claimed = 0xFFFFFFFFL, listOf(Triple(0x20, 0x20, 1), Triple(0x21, 0x7E, 2), Triple(0x100, 0x1FF, 3)))
        val faces = OpenType.read(font(groups, faces = 256))
        assertEquals(256, faces.size)
        assertTrue(faces.all { it.monospaced && it.family == "Test Mono" })
    }

    // Groups that cover no ASCII character, so a search of every group for each character and face would
    // read about 2.4 billion groups.
    @Test(timeout = 10_000, expected = OpenType.NotAFont::class)
    fun groupsThatRepeatAreABrokenFont() {
        OpenType.read(font(format12(claimed = 100_000, List(100_000) { Triple(0, 0, 1) }), faces = 256))
    }

    @Test(expected = OpenType.NotAFont::class)
    fun groupsOutOfOrderAreABrokenFont() {
        OpenType.read(font(format12(claimed = 2, listOf(Triple(0x40, 0x7E, 1), Triple(0x21, 0x3F, 2)))))
    }

    @Test(timeout = 10_000, expected = OpenType.NotAFont::class)
    fun segmentsThatOverlapAreABrokenFont() {
        // Each segment ends after the one before, as the format asks, but all of them start at '!'.
        OpenType.read(font(format4(List(30_000) { 0x21 to 0x7E + it }), faces = 256))
    }

    @Test
    fun aGlyphOfAnotherWidthIsSeen() {
        // Glyph 100 is the only wide one.
        val widths = List(101) { if (it == 100) 1200 else 600 }
        fun aMapsTo(glyph: Int) = format12(claimed = 3, listOf(Triple(0x21, 0x40, 1), Triple(0x41, 0x41, glyph), Triple(0x42, 0x7E, 34)))
        assertTrue(OpenType.read(font(aMapsTo(33), widths = widths)).single().monospaced)
        assertFalse(OpenType.read(font(aMapsTo(100), widths = widths)).single().monospaced)
    }

    /** A format 12 cmap subtable with [groups] of first character, last character and first glyph, which says it has [claimed]. */
    private fun format12(claimed: Long, groups: List<Triple<Int, Int, Int>>): ByteArray =
        ByteBuffer.allocate(16 + groups.size * 12).apply {
            putShort(12).putShort(0).putInt(16 + groups.size * 12).putInt(0).putInt(claimed.toInt())
            for ((start, end, glyph) in groups) putInt(start).putInt(end).putInt(glyph)
        }.array()

    /** A format 4 cmap subtable with [segments] of first and last character, each mapped by a delta of 0. */
    private fun format4(segments: List<Pair<Int, Int>>): ByteArray {
        val n = segments.size
        return ByteBuffer.allocate(16 + n * 8).apply {
            putShort(4).putShort((16 + n * 8).toShort()).putShort(0).putShort((n * 2).toShort()).putShort(0).putShort(0).putShort(0)
            segments.forEach { putShort(it.second.toShort()) }
            putShort(0)
            segments.forEach { putShort(it.first.toShort()) }
            repeat(n) { putShort(0) }
            repeat(n) { putShort(0) }
        }.array()
    }

    /**
     * A font named Test Mono with the cmap subtable [subtable] and glyphs of [widths], as a collection whose
     * [faces] all share one table directory when there is more than one.
     */
    private fun font(subtable: ByteArray, faces: Int = 1, widths: List<Int> = listOf(600, 600, 600, 600)): ByteArray {
        val name = "Test Mono".toByteArray(Charsets.UTF_16BE)
        val nameTable = ByteBuffer.allocate(18 + name.size).apply {
            putShort(0).putShort(1).putShort(18)
            putShort(3).putShort(1).putShort(0x409).putShort(1).putShort(name.size.toShort()).putShort(0)
            put(name)
        }.array()
        val cmap = ByteBuffer.allocate(12 + subtable.size).apply {
            putShort(0).putShort(1).putShort(3).putShort(10).putInt(12).put(subtable)
        }.array()
        val hhea = ByteBuffer.allocate(36).apply { putShort(34, widths.size.toShort()) }.array()
        val hmtx = ByteBuffer.allocate(widths.size * 4).apply { widths.forEach { putShort(it.toShort()).putShort(0) } }.array()
        val tables = listOf("name" to nameTable, "cmap" to cmap, "hhea" to hhea, "hmtx" to hmtx)

        val header = if (faces > 1) 12 + 4 * faces else 0
        val directory = 12 + 16 * tables.size
        val out = ByteBuffer.allocate(header + directory + tables.sumOf { it.second.size })
        if (faces > 1) {
            out.put("ttcf".toByteArray()).putInt(0x00010000).putInt(faces)
            repeat(faces) { out.putInt(header) }
        }
        out.putInt(0x00010000).putShort(tables.size.toShort()).putShort(0).putShort(0).putShort(0)
        var offset = header + directory
        for ((tag, data) in tables) {
            out.put(tag.toByteArray(Charsets.ISO_8859_1)).putInt(0).putInt(offset).putInt(data.size)
            offset += data.size
        }
        tables.forEach { out.put(it.second) }
        return out.array()
    }
}

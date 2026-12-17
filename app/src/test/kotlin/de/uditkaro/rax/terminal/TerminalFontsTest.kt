package de.uditkaro.rax.terminal

import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class TerminalFontsTest {

    private fun idOf(family: String, existing: Map<String, String> = emptyMap()) =
        TerminalFonts.familyId(family) { existing[it] }

    @Test
    fun aLatinNameGivesAReadableId() {
        assertEquals("user-fira-code", idOf("Fira Code"))
    }

    @Test
    fun aFamilyKeepsItsIdWhenImportedAgain() {
        assertEquals("user-fira-code", idOf("Fira Code", mapOf("user-fira-code" to "Fira Code")))
    }

    @Test
    fun namesWithoutLatinLettersGetAnIdEach() {
        val gothic = idOf("源ノ角ゴシック")
        val sarasa = idOf("等距更纱黑体")
        assertNotEquals("user-", gothic)
        assertNotEquals(gothic, sarasa)
        assertEquals(gothic, idOf("源ノ角ゴシック"))
    }

    @Test
    fun aFamilyWhoseIdIsTakenGetsItsOwn() {
        val existing = mapOf("user-fira-code" to "Fira Code")
        val other = idOf("Fira-Code", existing)
        assertNotEquals("user-fira-code", other)
        assertEquals(other, idOf("Fira-Code", existing + (other to "Fira-Code")))
    }

    private val target = File(Files.createTempDirectory("fonts").toFile(), "copy")

    /** Counts the bytes read from [input]. */
    private class Counting(private val input: InputStream) : InputStream() {
        var count = 0L
        override fun read(): Int = input.read().also { if (it >= 0) count++ }
        override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len).also { if (it > 0) count += it }
    }

    private fun failure(block: () -> Unit): TerminalFonts.ImportResult.Reason {
        try {
            block()
        } catch (e: TerminalFonts.ImportFailure) {
            return e.reason
        }
        fail("the copy should have failed")
        error("unreachable")
    }

    @Test
    fun aFontIsCopiedWhole() {
        val font = File("src/main/assets/fonts/jetbrains-mono/regular.ttf").readBytes()
        assertEquals(OpenType.Kind.TrueType, TerminalFonts.copyFont(ByteArrayInputStream(font), target, TerminalFonts.MAX_FILE_BYTES))
        assertArrayEquals(font, target.readBytes())
    }

    @Test
    fun aFileThatIsNotAFontIsReadNoFurtherThanItsStart() {
        val video = Counting(ByteArrayInputStream(ByteArray(10_000_000)))
        assertEquals(TerminalFonts.ImportResult.Reason.NotAFont, failure { TerminalFonts.copyFont(video, target, TerminalFonts.MAX_FILE_BYTES) })
        assertTrue(video.count <= OpenType.HEADER_BYTES)
        assertFalse(target.exists())
    }

    @Test
    fun aFileShorterThanASignatureIsNotAFont() {
        assertEquals(TerminalFonts.ImportResult.Reason.NotAFont, failure { TerminalFonts.copyFont(ByteArrayInputStream("tt".toByteArray()), target, 100) })
    }

    @Test
    fun aFileLargerThanTheLimitStopsAtTheLimit() {
        val large = Counting(ByteArrayInputStream("ttcf".toByteArray() + ByteArray(1_000_000)))
        assertEquals(TerminalFonts.ImportResult.Reason.TooLarge, failure { TerminalFonts.copyFont(large, target, 200_000) })
        // At most one buffer past the limit is read.
        assertTrue(large.count < 200_000 + 70_000)
    }

    @Test
    fun aFileOfExactlyTheLimitIsCopied() {
        val bytes = "OTTO".toByteArray() + ByteArray(199_996)
        assertEquals(OpenType.Kind.OpenType, TerminalFonts.copyFont(ByteArrayInputStream(bytes), target, 200_000))
        assertEquals(200_000L, target.length())
    }
}

package de.uditkaro.rax.rex

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadTest {
    @Test
    fun aChildPathUsesTheSeparatorOfItsDirectory() {
        assertEquals("/home/me/notes.txt", remoteChild("/home/me", "notes.txt"))
        assertEquals("/notes.txt", remoteChild("/", "notes.txt"))
        assertEquals("""C:\Users\me\notes.txt""", remoteChild("""C:\Users\me""", "notes.txt"))
        assertEquals("""C:\notes.txt""", remoteChild("""C:\""", "notes.txt"))
        // A backslash is an ordinary character in a Unix name.
        assertEquals("""/tmp/a\b/notes.txt""", remoteChild("""/tmp/a\b""", "notes.txt"))
    }

    @Test
    fun aParentPathStopsAtTheTopOfTheFilesystem() {
        assertEquals("/home", remoteParent("/home/me"))
        assertEquals("/home", remoteParent("/home/me/"))
        assertEquals("/", remoteParent("/home"))
        assertNull(remoteParent("/"))
        assertEquals("""C:\Users""", remoteParent("""C:\Users\me"""))
        assertEquals("""C:\""", remoteParent("""C:\Users"""))
        assertNull(remoteParent("""C:\"""))
    }
}

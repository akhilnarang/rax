package de.uditkaro.rax.ui.terminal

import de.uditkaro.rax.rex.RexException
import org.junit.Assert.assertEquals
import org.junit.Test

class FolderProblemTest {
    @Test
    fun aFolderThatDidNotLoadSaysWhy() {
        assertEquals(FolderProblem.Offline, folderProblem(RexException.notConnected()))
        assertEquals(FolderProblem.Offline, folderProblem(RexException("timeout", 0, "no answer")))
        // The pane, or its session, is gone. A missing folder comes in the reply, not as an error.
        assertEquals(FolderProblem.PaneClosed, folderProblem(RexException("not_found", 404, "no such block")))
        assertEquals(FolderProblem.PaneClosed, folderProblem(RexException("session_not_found", 404, "no such session")))
        assertEquals(FolderProblem.Failed, folderProblem(RexException("bad_request", 400, "working directory is unknown")))
        assertEquals(FolderProblem.Failed, folderProblem(RexException("internal", 500, "broke")))
    }
}

package de.uditkaro.rax.ui.terminal

import de.uditkaro.rax.R
import de.uditkaro.rax.rex.RexException
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransfersTest {

    @Test
    fun theProgressIsTheShareOfTheSize() {
        assertEquals(0f, Transfer("a", 1, 0, 200).fraction)
        assertEquals(0.5f, Transfer("a", 1, 100, 200).fraction)
        assertEquals(1f, Transfer("a", 1, 200, 200).fraction)
    }

    @Test
    fun theProgressIsUnknownWithoutASizeOrPastIt() {
        // Rex gave no size.
        assertNull(Transfer("a", 1, 0, 0, incoming = true).fraction)
        assertNull(Transfer("a", 1, 5000, 0, incoming = true).fraction)
        // The file grew while Rex read it.
        assertNull(Transfer("a", 1, 201, 200, incoming = true).fraction)
    }

    @Test
    fun aFileThatDidNotArriveSaysWhy() {
        assertEquals(R.string.action_failed_offline, receiveFailure(RexException.notConnected()))
        assertEquals(R.string.action_failed_offline, receiveFailure(RexException("timeout", 0, "no answer")))
        assertEquals(R.string.receive_not_found, receiveFailure(RexException("not_found", 404, "no such file")))
        assertEquals(R.string.receive_denied, receiveFailure(RexException("bad_request", 400, "permission denied")))
        assertEquals(R.string.receive_failed, receiveFailure(RexException("internal", 500, "broke")))
        assertEquals(R.string.receive_failed, receiveFailure(IOException("Downloads took no file")))
        assertEquals(R.string.receive_no_space, receiveFailure(NoSpace()))
    }

    @Test
    fun aSendThatFailedSaysWhy() {
        assertEquals(R.string.send_needs_update, sendFailure(RexException("method_not_found", 404, "no uploads"), 1))
        assertEquals(R.string.send_too_large, sendFailure(RexException("too_large", 413, "too large"), 2))
        assertEquals(R.string.action_failed_offline, sendFailure(RexException.notConnected(), 1))
        assertEquals(R.string.send_failed, sendFailure(null, 1))
        assertEquals(R.string.send_failed_many, sendFailure(IOException("unreadable"), 3))
    }

    @Test
    fun transfersRunOneAfterAnother() = runTest {
        val queue = TransferQueue(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val log = mutableListOf<String>()
        val firstDone = CompletableDeferred<Unit>()
        queue.add {
            log += "first"
            firstDone.await()
        }
        queue.add { log += "second" }
        queue.add { log += "third" }
        advanceUntilIdle()
        assertEquals(listOf("first"), log)
        firstDone.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("first", "second", "third"), log)
    }

    @Test
    fun stopEndsTheTransferUnderWayAndThoseThatWait() = runTest {
        val queue = TransferQueue(CoroutineScope(StandardTestDispatcher(testScheduler)))
        val log = mutableListOf<String>()
        queue.add {
            try {
                awaitCancellation()
            } finally {
                log += "first stopped"
            }
        }
        queue.add(onEnd = { log += "second ended" }) { log += "second" }
        advanceUntilIdle()
        queue.stop()
        advanceUntilIdle()
        assertEquals(listOf("first stopped", "second ended"), log)
        // A transfer added after a stop runs.
        queue.stop()
        queue.add { log += "third" }
        advanceUntilIdle()
        assertEquals(listOf("first stopped", "second ended", "third"), log)
    }
}

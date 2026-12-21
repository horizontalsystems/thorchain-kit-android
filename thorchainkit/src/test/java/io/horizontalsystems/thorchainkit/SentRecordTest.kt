package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.transaction.TransactionSender.SendError
import io.horizontalsystems.thorchainkit.transaction.sendAndRecord
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

class SentRecordTest {

    @Test
    fun anAcceptedTransaction_isNotedDown_andItsHashReturned() = runBlocking {
        val recorded = mutableListOf<String>()

        val hash = sendAndRecord({ "AB12" }) { recorded += it }

        assertEquals("AB12", hash)
        assertEquals(listOf("AB12"), recorded)
    }

    // A lost answer is not a failure. Without a record the history is empty while the
    // transaction may be on its way, and a user who looks there before sending again finds
    // nothing to stop them.
    @Test
    fun aTransactionWhoseOutcomeIsUnknown_isNotedDownToo_andTheErrorStillReachesTheCaller() = runBlocking {
        val recorded = mutableListOf<String>()
        val unknown = SendError.PossiblyAccepted("CD34")

        try {
            sendAndRecord({ throw unknown }) { recorded += it }
            fail("expected PossiblyAccepted")
        } catch (error: SendError.PossiblyAccepted) {
            assertSame(unknown, error)
        }

        assertEquals(listOf("CD34"), recorded)
    }

    // refused outright: nothing went out, so there is nothing to show
    @Test
    fun aTransactionThatWasRefused_isNotNotedDown() = runBlocking {
        val recorded = mutableListOf<String>()
        val refused = IllegalStateException("insufficient funds")

        try {
            sendAndRecord({ throw refused }) { recorded += it }
            fail("expected the refusal")
        } catch (error: IllegalStateException) {
            // the same refusal; with assertions on, coroutines hand over a copy that carries it
            assertEquals(refused.message, error.message)
        }

        assertTrue(recorded.isEmpty())
    }

    // The user leaves the screen while the transaction is with the node. Its answer comes
    // after; the transaction is real either way and must be in the history.
    @Test
    fun aSendWhoseCallerWasCancelled_isCarriedThrough_andNotedDown() = runBlocking {
        val onWire = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<String>()
        val recorded = Collections.synchronizedList(mutableListOf<String>())
        val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val job = screenScope.launch {
            sendAndRecord({
                onWire.complete(Unit)
                answer.await()
            }) { recorded += it }
        }
        withTimeout(10_000) { onWire.await() }
        screenScope.cancel()
        answer.complete("AB12")
        withTimeout(10_000) { job.join() }

        assertEquals(listOf("AB12"), recorded.toList())
    }

    // the same when the answer is lost and the caller leaves while the kit is still asking
    @Test
    fun anUnknownOutcomeWhoseCallerWasCancelled_isNotedDownToo() = runBlocking {
        val onWire = CompletableDeferred<Unit>()
        val lost = CompletableDeferred<Unit>()
        val recorded = Collections.synchronizedList(mutableListOf<String>())
        val screenScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        val job = screenScope.launch {
            try {
                sendAndRecord({
                    onWire.complete(Unit)
                    lost.await()
                    throw SendError.PossiblyAccepted("CD34")
                }) { recorded += it }
            } catch (_: SendError.PossiblyAccepted) {
            }
        }
        withTimeout(10_000) { onWire.await() }
        screenScope.cancel()
        lost.complete(Unit)
        withTimeout(10_000) { job.join() }

        assertEquals(listOf("CD34"), recorded.toList())
    }
}

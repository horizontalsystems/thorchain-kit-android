package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.transaction.TransactionSender.SendError
import io.horizontalsystems.thorchainkit.transaction.sendAndRecord
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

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
            assertSame(refused, error)
        }

        assertTrue(recorded.isEmpty())
    }
}

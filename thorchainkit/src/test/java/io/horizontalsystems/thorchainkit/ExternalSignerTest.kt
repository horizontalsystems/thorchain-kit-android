package io.horizontalsystems.thorchainkit

import com.google.gson.JsonParser
import fr.acinq.secp256k1.Secp256k1
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.AccountResponse
import io.horizontalsystems.thorchainkit.network.BroadcastRequest
import io.horizontalsystems.thorchainkit.network.BroadcastResponse
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import io.horizontalsystems.thorchainkit.network.TxByHashResponse
import io.horizontalsystems.thorchainkit.network.TxResponse
import io.horizontalsystems.thorchainkit.transaction.ISigner
import io.horizontalsystems.thorchainkit.transaction.Signer
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import io.horizontalsystems.thorchainkit.transaction.TxBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigInteger
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections

// key/address pair from SignerTest (BIP39 "abandon ... about" at m/44'/931'/0'/0/0)
private const val SENDER = "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"

private val curveOrder = BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16)

private class RecordingApi(
    private val broadcastFailure: IOException? = null,
    private val whileBroadcasting: suspend () -> Unit = {}
) : FakeThornodeApi() {
    val broadcasts: MutableList<ByteArray> = Collections.synchronizedList(mutableListOf())

    override suspend fun account(address: String): AccountResponse =
        AccountResponse(
            JsonParser.parseString(
                """{"@type": "/cosmos.auth.v1beta1.BaseAccount", "address": "$SENDER", "account_number": "12345", "sequence": "7"}"""
            ).asJsonObject
        )

    override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
        broadcasts += Base64.getDecoder().decode(request.txBytes)
        whileBroadcasting()
        broadcastFailure?.let { throw it }
        return BroadcastResponse(TxResponse(height = "0", txhash = null, codespace = null, code = 0, rawLog = null))
    }

    override suspend fun transaction(hash: String): TxByHashResponse = throw httpException(404)
}

// A signer whose answer the test decides: what an external device or a broken adapter could return.
private class StubSigner(
    override val publicKey: ByteArray,
    private val handler: suspend (ByteArray) -> ByteArray
) : ISigner {
    override suspend fun sign(digest: ByteArray): ByteArray = handler(digest)
}

class ExternalSignerTest {

    private val kitSigner = Signer(BigInteger("cd48c8b23a5d619cb67b7a4886d25127acf2e8c023e42a1e9ae14c6194532aa9", 16))
    private val otherSigner = Signer(BigInteger.TEN)
    private val address = Address.fromString(SENDER, Network.Mainnet)
    private val recorded: MutableList<String> = Collections.synchronizedList(mutableListOf())

    private fun signer(publicKey: ByteArray = kitSigner.publicKey, handler: suspend (ByteArray) -> ByteArray) =
        StubSigner(publicKey, handler)

    private suspend fun send(api: FakeThornodeApi, signer: ISigner): String =
        TransactionSender(address, Network.Mainnet, ThornodeApiProvider(listOf(api)), confirmationAttempts = 1, confirmationDelayMs = 1)
            .send(address, BigInteger.ONE, "rune", null, signer) { recorded += it }

    private fun highS(signature: ByteArray): ByteArray {
        val s = curveOrder - BigInteger(1, signature.copyOfRange(32, 64))
        return signature.copyOfRange(0, 32) + s.toString(16).padStart(64, '0').hexToBytes()
    }

    @Test
    fun transactionIsTheOneTheKitsOwnSignerMakes() = runBlocking {
        val ownApi = RecordingApi()
        val externalApi = RecordingApi()
        val digests = mutableListOf<ByteArray>()

        val ownHash = send(ownApi, kitSigner)
        val hash = send(externalApi, signer { digests += it; kitSigner.sign(it) })

        assertEquals(ownHash, hash)
        assertArrayEquals(ownApi.broadcasts.single(), externalApi.broadcasts.single())
        assertEquals(32, digests.single().size)
        assertEquals(listOf(hash, hash), recorded)
    }

    @Test
    fun badSignature_isNotBroadcast() {
        val cases = mapOf<String, suspend (ByteArray) -> ByteArray>(
            "another key" to { otherSigner.sign(it) },
            "another digest" to { kitSigner.sign(ByteArray(32) { 1 }) },
            "high s" to { highS(kitSigner.sign(it)) },
            "zeros" to { ByteArray(64) },
            "above the curve order" to { ByteArray(64) { index -> if (index < 32) -1 else 1 } },
            "changed digest" to { digest -> digest.fill(0); kitSigner.sign(digest) }
        )
        for ((name, handler) in cases) {
            val api = RecordingApi()
            assertThrows(name, ThorchainKit.SignError.InvalidSignature::class.java) {
                runBlocking { send(api, signer(handler = handler)) }
            }
            assertTrue(name, api.broadcasts.isEmpty())
        }
        assertTrue(recorded.isEmpty())
    }

    @Test
    fun signatureOfTheWrongLength_isNotBroadcast() {
        for (transform in listOf<(ByteArray) -> ByteArray>({ it + 0 }, { it.copyOf(63) }, { ByteArray(0) })) {
            val api = RecordingApi()
            assertThrows(ThorchainKit.SignError.InvalidSignatureLength::class.java) {
                runBlocking { send(api, signer { transform(kitSigner.sign(it)) }) }
            }
            assertTrue(api.broadcasts.isEmpty())
        }
    }

    @Test
    fun keyOfAnotherAddress_isNotAskedToSign() {
        for (publicKey in listOf(otherSigner.publicKey, ByteArray(33), ByteArray(0))) {
            assertThrows(TransactionSender.SendError.SignerMismatch::class.java) {
                // any call to the bare fake throws NotImplementedError
                runBlocking { send(FakeThornodeApi(), signer(publicKey) { error("asked to sign") }) }
            }
        }
    }

    @Test
    fun errorOfTheSigner_reachesTheCaller_andNothingIsSent() {
        for (failure in listOf(IllegalStateException("locked"), CancellationException("dismissed"))) {
            val api = RecordingApi()
            val thrown = assertThrows(failure.javaClass) { runBlocking { send(api, signer { throw failure }) } }

            assertEquals(failure.message, thrown.message)
            assertTrue(api.broadcasts.isEmpty())
        }
        assertTrue(recorded.isEmpty())
    }

    // The signer does not notice the cancellation and still answers: the user left, so nothing is sent.
    @Test
    fun callerCancelledWhileSigning_sendsNothing() = runBlocking {
        val api = RecordingApi()
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()

        val job = launch(Dispatchers.IO) {
            send(api, signer {
                withContext(NonCancellable) {
                    asked.complete(Unit)
                    answer.await()
                    kitSigner.sign(it)
                }
            })
        }
        cancelOnceReached(job, asked, answer)

        assertTrue(api.broadcasts.isEmpty())
        assertTrue(recorded.isEmpty())
    }

    // The user left: what the signer answers after that is of no interest, not even as an error.
    @Test
    fun callerCancelledWhileSigning_isCancelled_whateverTheSignerReturns() = runBlocking {
        val asked = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        var thrown: Throwable? = null

        val job = launch(Dispatchers.IO) {
            try {
                send(RecordingApi(), signer {
                    withContext(NonCancellable) {
                        asked.complete(Unit)
                        answer.await()
                        ByteArray(0)
                    }
                })
            } catch (error: Throwable) {
                thrown = error
            }
        }
        cancelOnceReached(job, asked, answer)

        assertTrue("$thrown", thrown is CancellationException)
    }

    // The transaction is with the node: it is real whether or not the user waits for the answer.
    @Test
    fun callerCancelledWhileBroadcasting_theTransactionIsRecordedOnce() = runBlocking {
        val onWire = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        val api = RecordingApi {
            onWire.complete(Unit)
            answer.await()
        }

        val job = launch(Dispatchers.IO) { send(api, kitSigner) }
        cancelOnceReached(job, onWire, answer)

        val hash = MessageDigest.getInstance("SHA-256").digest(api.broadcasts.single()).joinToString("") { "%02X".format(it) }
        assertEquals(listOf(hash), recorded)
    }

    @Test
    fun keyChangedWhileSigning_doesNotChangeTheTransaction() = runBlocking {
        val publicKey = kitSigner.publicKey.copyOf()

        val transaction = build(signer { publicKey.fill(0); kitSigner.sign(it) }, publicKey)

        assertArrayEquals(build(kitSigner, kitSigner.publicKey), transaction)
    }

    @Test
    fun keyThatIsNotACompressedPoint_isNotAskedToSign() {
        val uncompressed = Secp256k1.get().pubkeyParse(kitSigner.publicKey)

        assertEquals(65, uncompressed.size)
        for (publicKey in listOf(uncompressed, ByteArray(33), ByteArray(0))) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { build(signer { error("asked to sign") }, publicKey) }
            }
        }
    }

    private suspend fun build(signer: ISigner, publicKey: ByteArray): ByteArray =
        TxBuilder.buildSigned(
            listOf(TxBuilder.msgSend(address, address, BigInteger.ONE, "rune")),
            memo = "",
            accountNumber = 1,
            sequence = 1,
            chainId = Network.Mainnet.chainId,
            gasLimit = 1,
            feeDenom = "rune",
            signer = signer,
            publicKey = publicKey
        )

    // Cancels `job` at the point where it completed `reached`, then lets it go on with `release`,
    // which it waits for without noticing the cancellation. It is released in any case: a job that
    // is late would otherwise keep the test waiting for ever.
    private suspend fun cancelOnceReached(job: Job, reached: CompletableDeferred<Unit>, release: CompletableDeferred<Unit>) {
        try {
            withTimeout(10_000) { reached.await() }
        } finally {
            job.cancel()
            release.complete(Unit)
        }
        withTimeout(10_000) { job.join() }
    }

    @Test
    fun unknownOutcome_isRecorded() {
        val api = RecordingApi(broadcastFailure = IOException("timeout"))

        val error = assertThrows(TransactionSender.SendError.PossiblyAccepted::class.java) {
            runBlocking { send(api, kitSigner) }
        }

        assertEquals(listOf(error.txHash), recorded)
    }
}

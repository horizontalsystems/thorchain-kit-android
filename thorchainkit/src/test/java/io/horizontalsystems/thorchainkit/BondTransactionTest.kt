package io.horizontalsystems.thorchainkit

import com.google.gson.JsonParser
import cosmos.tx.v1beta1.TxOuterClass
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.AccountResponse
import io.horizontalsystems.thorchainkit.network.BroadcastRequest
import io.horizontalsystems.thorchainkit.network.BroadcastResponse
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import io.horizontalsystems.thorchainkit.network.TxResponse
import io.horizontalsystems.thorchainkit.transaction.Signer
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import io.horizontalsystems.thorchainkit.transaction.TxBuilder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import types.MsgDepositOuterClass.MsgDeposit
import java.math.BigInteger
import java.util.Base64

// key/address pair from SignerTest (BIP39 "abandon ... about" at m/44'/931'/0'/0/0)
private const val BONDER = "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"
private const val NODE = "thor10czf2s89h79fsjmqqck85cdqeq536hw5ngz4lt"

// accepts every broadcast and keeps the bytes that were sent
private class CapturingApi : FakeThornodeApi() {
    var txBytes: ByteArray? = null

    override suspend fun account(address: String): AccountResponse =
        AccountResponse(
            JsonParser.parseString(
                """{"@type": "/cosmos.auth.v1beta1.BaseAccount", "address": "$BONDER", "account_number": "12345", "sequence": "7"}"""
            ).asJsonObject
        )

    override suspend fun broadcast(request: BroadcastRequest): BroadcastResponse {
        txBytes = Base64.getDecoder().decode(request.txBytes)
        return BroadcastResponse(TxResponse(height = "0", txhash = null, codespace = null, code = 0, rawLog = null))
    }
}

class BondTransactionTest {

    private val signer = Signer(BigInteger("cd48c8b23a5d619cb67b7a4886d25127acf2e8c023e42a1e9ae14c6194532aa9", 16))
    private val address = Address.fromString(BONDER, Network.Mainnet)
    private val node = Address.fromString(NODE, Network.Mainnet)

    private fun sender(api: FakeThornodeApi) = TransactionSender(address, Network.Mainnet, ThornodeApiProvider(listOf(api)))

    // the single MsgDeposit of the broadcast transaction, plus the tx-level memo and gas
    private fun decode(txBytes: ByteArray): Triple<MsgDeposit, String, Long> {
        val txRaw = TxOuterClass.TxRaw.parseFrom(txBytes)
        val body = TxOuterClass.TxBody.parseFrom(txRaw.bodyBytes)
        val authInfo = TxOuterClass.AuthInfo.parseFrom(txRaw.authInfoBytes)

        assertEquals(1, body.messagesCount)
        assertEquals(TxBuilder.TYPE_URL_MSG_DEPOSIT, body.getMessages(0).typeUrl)

        return Triple(MsgDeposit.parseFrom(body.getMessages(0).value), body.memo, authInfo.fee.gasLimit)
    }

    @Test
    fun bond_depositsRuneWithBondMemo() = runBlocking {
        val api = CapturingApi()

        val txHash = sender(api).bond(node, BigInteger("150000000"), signer)

        val (message, txMemo, gasLimit) = decode(api.txBytes!!)
        assertEquals(TxBuilder.txHash(api.txBytes!!), txHash)
        assertEquals("BOND:$NODE", message.memo)
        assertEquals("", txMemo)
        assertEquals(TxBuilder.DEPOSIT_GAS_LIMIT, gasLimit)
        assertEquals(1, message.coinsCount)
        assertEquals("150000000", message.getCoins(0).amount)
        assertEquals("THOR", message.getCoins(0).asset.chain)
        assertEquals("RUNE", message.getCoins(0).asset.symbol)
        assertEquals("RUNE", message.getCoins(0).asset.ticker)
        assertEquals(address.payload.toHexString(), message.signer.toByteArray().toHexString())
    }

    // thornode requires exactly one coin and rejects an UNBOND whose coin is non-zero:
    // the amount to return travels in the memo only
    @Test
    fun unbond_depositsZeroRuneWithAmountInMemo() = runBlocking {
        val api = CapturingApi()

        sender(api).unbond(node, BigInteger("10000000000000"), signer)

        val (message, _, _) = decode(api.txBytes!!)
        assertEquals("UNBOND:$NODE:10000000000000", message.memo)
        assertEquals(1, message.coinsCount)
        assertEquals("0", message.getCoins(0).amount)
        assertEquals("RUNE", message.getCoins(0).asset.symbol)
    }

    @Test
    fun unbond_all() = runBlocking {
        val api = CapturingApi()

        sender(api).unbond(node, BigInteger.ZERO, signer)

        assertEquals("UNBOND:$NODE:0", decode(api.txBytes!!).first.memo)
    }

    @Test
    fun bond_zeroAmountRejectedBeforeBroadcast() {
        val api = CapturingApi()

        assertThrows(IllegalArgumentException::class.java) {
            runBlocking { sender(api).bond(node, BigInteger.ZERO, signer) }
        }
        assertEquals(null, api.txBytes)
    }
}

package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.transaction.BondMemo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.math.BigInteger

class BondMemoTest {

    private val nodeString = "thor10czf2s89h79fsjmqqck85cdqeq536hw5ngz4lt"
    private val node = Address.fromString(nodeString, Network.Mainnet)

    @Test
    fun bond() {
        assertEquals("BOND:$nodeString", BondMemo.bond(node))
    }

    @Test
    fun unbond() {
        assertEquals("UNBOND:$nodeString:10000000000000", BondMemo.unbond(node, BigInteger("10000000000000")))
        assertEquals("UNBOND:$nodeString:0", BondMemo.unbond(node, BigInteger.ZERO))
    }

    @Test
    fun unbond_negativeAmount() {
        assertThrows(IllegalArgumentException::class.java) {
            BondMemo.unbond(node, BigInteger.valueOf(-1))
        }
    }

    @Test
    fun parse_bond() {
        val parsed = BondMemo.parse("BOND:$nodeString")!!

        assertEquals(BondMemo.Type.Bond, parsed.type)
        assertEquals(nodeString, parsed.nodeAddress)
        assertNull(parsed.amount)
    }

    // the operator's form carries a provider to whitelist and a fee
    @Test
    fun parse_bondWithProvider() {
        val parsed = BondMemo.parse("bond:$nodeString:thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a:2000")!!

        assertEquals(BondMemo.Type.Bond, parsed.type)
        assertEquals(nodeString, parsed.nodeAddress)
    }

    @Test
    fun parse_unbond() {
        val parsed = BondMemo.parse("UNBOND:$nodeString:10000000000000")!!

        assertEquals(BondMemo.Type.Unbond, parsed.type)
        assertEquals(nodeString, parsed.nodeAddress)
        assertEquals(BigInteger("10000000000000"), parsed.amount)
    }

    @Test
    fun parse_roundTrip() {
        assertEquals(nodeString, BondMemo.parse(BondMemo.bond(node))!!.nodeAddress)
        assertEquals(BigInteger.TEN, BondMemo.parse(BondMemo.unbond(node, BigInteger.TEN))!!.amount)
    }

    @Test
    fun parse_other() {
        assertNull(BondMemo.parse(null))
        assertNull(BondMemo.parse(""))
        assertNull(BondMemo.parse("hello"))
        assertNull(BondMemo.parse("BOND"))
        assertNull(BondMemo.parse("BOND:"))
        assertNull(BondMemo.parse("=:ETH.ETH:0x1c7b17362df9a7cc4f4a733792d81ee5b3b40331"))
        assertNull(BondMemo.parse("LEAVE:$nodeString"))
    }

    // memos of mainnet transactions B0717583FA… and 2495C12CEC…, sent by a node operator
    @Test
    fun parse_readsTheProviderAnOperatorNames() {
        val provider = "thor12mpnw4stg9fw8yngs3rpzzc6zdprepev3e0346"

        val unbond = BondMemo.parse("UNBOND:$nodeString:0:$provider")!!
        assertEquals(BondMemo.Type.Unbond, unbond.type)
        assertEquals(BigInteger.ZERO, unbond.amount)
        assertEquals(provider, unbond.providerAddress)

        val bond = BondMemo.parse("BOND:$nodeString:$provider:500")!!
        assertEquals(provider, bond.providerAddress)

        assertEquals(provider, BondMemo.parse("unbond:$nodeString:1:${provider.uppercase()}")!!.providerAddress)
    }

    @Test
    fun parse_withoutAProvider_namesNone() {
        assertNull(BondMemo.parse("BOND:$nodeString")!!.providerAddress)
        assertNull(BondMemo.parse("BOND:$nodeString::500")!!.providerAddress)
        assertNull(BondMemo.parse("UNBOND:$nodeString:10")!!.providerAddress)
        assertNull(BondMemo.parse("UNBOND:$nodeString:10:")!!.providerAddress)
    }
}

package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.MidgardProvider
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

// live-API smoke tests; run manually (remove @Ignore) when network is available
@Ignore("hits live mainnet endpoints")
class ApiIntegrationTest {

    private val thornode = ThornodeApiProvider.create(Network.Mainnet.thornodeUrls)
    private val midgard = MidgardProvider.create(Network.Mainnet.midgardUrls)

    // reserve module account — always exists and holds RUNE
    private val reserve = Address.fromString("thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt", Network.Mainnet)

    @Test
    fun fetchBalances() = runBlocking {
        val balances = thornode.fetchBalances(reserve)

        assertTrue(balances.any { it.denom == "rune" && it.amount.signum() > 0 })
    }

    @Test
    fun fetchAccount() = runBlocking {
        val accountInfo = thornode.fetchAccount(reserve)

        assertEquals(8L, accountInfo?.accountNumber)
    }

    @Test
    fun fetchNativeTxFee() = runBlocking {
        val fee = thornode.fetchNativeTxFee()

        assertTrue(fee.signum() > 0)
    }

    @Test
    fun fetchLastBlockHeight() = runBlocking {
        assertTrue(thornode.fetchLastBlockHeight() > 27_000_000L)
    }

    @Test
    fun fetchChainId() = runBlocking {
        assertEquals("thorchain-1", thornode.fetchChainId())
    }

    @Test
    fun fetchTransaction_notFound() = runBlocking {
        assertEquals(null, thornode.fetchTransaction("0000000000000000000000000000000000000000000000000000000000000000"))
    }

    // address with a long-standing bond on a mainnet node (as of 2026-12)
    @Test
    fun fetchBonds() = runBlocking {
        val bonds = midgard.fetchBonds("thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a")

        assertTrue(bonds.isNotEmpty())
        assertTrue(bonds.all { it.nodeAddress.startsWith("thor1") && it.amount.signum() >= 0 })
    }

    @Test
    fun fetchBonds_none() = runBlocking {
        assertTrue(midgard.fetchBonds(reserve.toString()).isEmpty())
    }

    @Test
    fun fetchNode() = runBlocking {
        val bond = midgard.fetchBonds("thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a").first()
        val node = thornode.fetchNode(Address.fromString(bond.nodeAddress, Network.Mainnet))

        assertEquals(bond.nodeAddress, node?.address)
        assertTrue(node!!.isBondProvider("thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a"))
    }

    @Test
    fun fetchNode_notANode() = runBlocking {
        assertEquals(null, thornode.fetchNode(reserve))
    }

    @Test
    fun fetchActions() = runBlocking {
        val (actions, nextPageToken) = midgard.fetchActions(reserve.toString(), limit = 5)

        assertTrue(actions.isNotEmpty())
        assertTrue(nextPageToken != null)
    }
}

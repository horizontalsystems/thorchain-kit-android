package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.account.BondManager
import io.horizontalsystems.thorchainkit.database.BondStorage
import io.horizontalsystems.thorchainkit.models.Bond
import io.horizontalsystems.thorchainkit.models.NodeStatus
import io.horizontalsystems.thorchainkit.network.ActionsResponse
import io.horizontalsystems.thorchainkit.network.BondsResponse
import io.horizontalsystems.thorchainkit.network.ChurnResponse
import io.horizontalsystems.thorchainkit.network.InvalidProviderResponse
import io.horizontalsystems.thorchainkit.network.MidgardApi
import io.horizontalsystems.thorchainkit.network.MidgardProvider
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.NodeResponse
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.math.BigInteger

private const val WALLET = "thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a"
private const val OPERATOR = "thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt"
private const val NODE_A = "thor10czf2s89h79fsjmqqck85cdqeq536hw5ngz4lt"
private const val NODE_B = "thor1wd59r6pn0fdaxpu2vcgjypfzr9qh34rhml07ns"

private class BondsFakeApi(var answer: () -> BondsResponse) : MidgardApi {
    override suspend fun actions(address: String, limit: Int, nextPageToken: String?, txId: String?): ActionsResponse =
        throw NotImplementedError("actions")

    var calls = 0

    override suspend fun bonds(address: String): BondsResponse {
        calls++
        return answer()
    }

    override suspend fun churns(): List<ChurnResponse?> = throw NotImplementedError("churns")
}

// answers per node address; a missing entry is a node the provider cannot be asked about
private open class NodesFakeApi(val nodes: MutableMap<String, NodeResponse> = mutableMapOf()) : FakeThornodeApi() {
    override suspend fun node(protocol: String, address: String): NodeResponse =
        nodes[address] ?: throw IOException("thornode down")
}

private class FakeBondStorage(var stored: List<Bond> = emptyList()) : BondStorage {
    var saves = 0

    override fun getBonds(): List<Bond> = stored
    override fun saveBonds(bonds: List<Bond>) {
        saves++
        stored = bonds
    }
}

private fun midgard(vararg nodes: BondsResponse.BondNode, address: String? = WALLET) =
    BondsResponse(address, nodes.toList())

private fun node(address: String, status: String, walletBond: String?, operator: String = OPERATOR) = NodeResponse(
    nodeAddress = address,
    status = status,
    nodeOperatorAddress = operator,
    totalBond = "70558815523299",
    bondProviders = NodeResponse.BondProviders(
        nodeOperatorFee = "2000",
        providers = listOfNotNull(
            NodeResponse.Provider(OPERATOR, "293064120"),
            walletBond?.let { NodeResponse.Provider(WALLET, it) }
        )
    )
)

private fun notANode(address: String) = NodeResponse(
    nodeAddress = address,
    status = "Unknown",
    nodeOperatorAddress = "",
    totalBond = "0",
    bondProviders = NodeResponse.BondProviders("0", null)
)

class BondManagerTest {

    private var time = 1_000_000L

    private fun manager(midgard: MidgardApi, thornode: NodesFakeApi, storage: BondStorage) = BondManager(
        WALLET,
        Network.Mainnet,
        MidgardProvider(listOf(midgard)),
        ThornodeApiProvider(listOf(thornode)),
        storage
    ) { time }

    private val midgardDown = BondsFakeApi { throw IOException("midgard down") }

    @Test
    fun init_readsStoredBonds() {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.TEN, "Active")))

        val manager = manager(midgardDown, NodesFakeApi(), storage)

        assertEquals(BigInteger.TEN, manager.totalBonded)
    }

    @Test
    fun sync_storesBondsPerNode() = runBlocking {
        val storage = FakeBondStorage()
        val midgard = BondsFakeApi {
            midgard(
                BondsResponse.BondNode(NODE_A, "59573523", "Active"),
                BondsResponse.BondNode(NODE_B, "100000000", "Standby")
            )
        }
        val thornode = NodesFakeApi(
            mutableMapOf(
                NODE_A to node(NODE_A, "Active", "59573523"),
                NODE_B to node(NODE_B, "Standby", "100000000")
            )
        )
        val manager = manager(midgard, thornode, storage)

        manager.sync()

        assertEquals(2, manager.bonds.size)
        assertEquals(BigInteger("159573523"), manager.totalBonded)
        assertEquals(NodeStatus.Standby, manager.bonds.first { it.nodeAddress == NODE_B }.nodeStatus)
        assertEquals(manager.bonds, storage.stored)
        assertEquals(manager.bonds, manager.bondsFlow.value)
    }

    // Midgard names the node; the amount and the status are the node's own, read after it
    @Test
    fun sync_amountAndStatusComeFromTheNode() = runBlocking {
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "0", "Whitelisted")) }
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Standby", "100000000")))
        val manager = manager(midgard, thornode, FakeBondStorage())

        manager.sync()

        assertEquals(listOf(Bond(NODE_A, BigInteger("100000000"), "Standby")), manager.bonds)
    }

    // a node bonded to moments ago, which the last reading of Midgard did not name
    @Test
    fun track_keepsANodeMidgardHasNotNamed() = runBlocking {
        val storage = FakeBondStorage()
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Whitelisted", "100000000")))
        val manager = manager(BondsFakeApi { midgard() }, thornode, storage)

        manager.track(NODE_A)
        assertEquals(listOf(Bond(NODE_A, BigInteger.ZERO, "Unknown")), manager.bonds)

        manager.sync()

        assertEquals(listOf(Bond(NODE_A, BigInteger("100000000"), "Whitelisted")), manager.bonds)
        assertEquals(manager.bonds, storage.stored)
    }

    // The bond is already broadcast when track() runs. A sync holds the list while it waits
    // on the network; a caller made to wait there would show the sent bond as still going out.
    @Test
    fun track_doesNotWaitForARunningSync() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slowMidgard = object : MidgardApi {
            override suspend fun actions(address: String, limit: Int, nextPageToken: String?, txId: String?): ActionsResponse =
                throw NotImplementedError("actions")

            override suspend fun bonds(address: String): BondsResponse {
                entered.complete(Unit)
                release.await()
                return midgard()
            }

            override suspend fun churns(): List<ChurnResponse?> = throw NotImplementedError("churns")
        }
        val storage = FakeBondStorage()
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Whitelisted", "100000000")))
        val manager = manager(slowMidgard, thornode, storage)

        val running = launch(Dispatchers.Default) { manager.sync() }
        entered.await()

        // returns at once, and leaves the list to the sync that holds it
        manager.track(NODE_A)
        assertTrue(manager.bonds.isEmpty())

        release.complete(Unit)
        running.join()
        // that sync had already chosen its nodes; the next one takes the tracked node up
        assertTrue(manager.bonds.isEmpty())

        manager.sync()
        assertEquals(listOf(Bond(NODE_A, BigInteger("100000000"), "Whitelisted")), manager.bonds)
        assertEquals(manager.bonds, storage.stored)
    }

    // bookkeeping after a broadcast must not turn a sent bond into a reported failure
    @Test
    fun track_survivesAStorageFailure_andTheNextSyncTakesTheNodeUp() = runBlocking {
        val storage = object : BondStorage {
            var stored: List<Bond> = emptyList()
            var failing = true

            override fun getBonds(): List<Bond> = stored
            override fun saveBonds(bonds: List<Bond>) {
                if (failing) throw IOException("disk full")
                stored = bonds
            }
        }
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Whitelisted", "100000000")))
        val manager = manager(BondsFakeApi { midgard() }, thornode, storage)

        manager.track(NODE_A)
        assertTrue(manager.bonds.isEmpty())

        storage.failing = false
        manager.sync()
        assertEquals(listOf(Bond(NODE_A, BigInteger("100000000"), "Whitelisted")), manager.bonds)
        assertEquals(manager.bonds, storage.stored)
    }

    @Test
    fun track_knownNodeIsLeftAlone() = runBlocking {
        val stored = listOf(Bond(NODE_A, BigInteger.TEN, "Active"))
        val manager = manager(midgardDown, NodesFakeApi(), FakeBondStorage(stored))

        manager.track(NODE_A)

        assertEquals(stored, manager.bonds)
    }

    // the bond never went through, or the operator removed the provider: neither
    // Midgard nor the node connects the address to it
    @Test
    fun sync_dropsANodeNeitherSourceConnectsToTheAddress() = runBlocking {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.ZERO, "Unknown")))
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Whitelisted", walletBond = null)))
        val manager = manager(BondsFakeApi { midgard() }, thornode, storage)

        manager.sync()

        assertTrue(manager.bonds.isEmpty())
        assertTrue(storage.stored.isEmpty())
    }

    @Test
    fun sync_dropsAStoredAddressThatIsNotANode() = runBlocking {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.ZERO, "Unknown")))
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to notANode(NODE_A)))
        val manager = manager(BondsFakeApi { midgard() }, thornode, storage)

        manager.sync()

        assertTrue(manager.bonds.isEmpty())
    }

    // Midgard reads the same list from its own thornode a moment earlier. Where the two
    // differ the node's answer is the newer one, and no bond is shown on Midgard's word alone.
    @Test
    fun sync_theNodesOwnListDecides_whateverMidgardSaid() = runBlocking {
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "200000000", "Whitelisted")) }
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Standby", walletBond = null)))
        val manager = manager(midgard, thornode, FakeBondStorage())

        manager.sync()

        assertTrue(manager.bonds.isEmpty())
    }

    // Each call makes Midgard read the whole node list from its thornode. The amounts do not
    // need it: they come from the nodes, on every sync.
    @Test
    fun sync_asksMidgardOnTheFirstSync_thenOnlyEveryFewMinutes_butTheNodesEveryTime() = runBlocking {
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "10", "Active")) }
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Active", "10")))
        val manager = manager(midgard, thornode, FakeBondStorage())

        manager.sync()
        thornode.nodes[NODE_A] = node(NODE_A, "Active", "25")
        time += 15_000
        manager.sync()

        assertEquals(1, midgard.calls)
        assertEquals(listOf(Bond(NODE_A, BigInteger("25"), "Active")), manager.bonds)

        time += 5 * 60_000
        manager.sync()

        assertEquals(2, midgard.calls)
    }

    @Test
    fun sync_asksMidgardAtOnce_whenAskedTo_andAfterABondWasSentToANewNode() = runBlocking {
        val midgard = BondsFakeApi { midgard() }
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Standby", "0")))
        val manager = manager(midgard, thornode, FakeBondStorage())
        manager.sync()

        manager.requestDiscovery()
        manager.sync()
        assertEquals(2, midgard.calls)

        manager.track(NODE_A)
        manager.sync()
        assertEquals(3, midgard.calls)
    }

    // an outage or a spent quota is not answered with a call every fifteen seconds
    @Test
    fun sync_midgardDown_isAskedAgainOnlyAfterAPause() = runBlocking {
        val midgard = BondsFakeApi { throw IOException("midgard down") }
        val manager = manager(midgard, NodesFakeApi(), FakeBondStorage())

        manager.sync()
        time += 15_000
        manager.sync()
        assertEquals(1, midgard.calls)

        time += 60_000
        manager.sync()
        assertEquals(2, midgard.calls)
    }

    // A wallet whose nodes have never been read has an empty list, like one that is on no
    // node. Only the second is "nothing bonded".
    @Test
    fun bondsKnown_isFalseUntilMidgardHasAnswered_whenNothingWasStored() = runBlocking {
        val midgard = BondsFakeApi { throw IOException("midgard down") }
        val manager = manager(midgard, NodesFakeApi(), FakeBondStorage())
        assertFalse(manager.bondsKnownFlow.value)

        manager.sync()
        assertTrue(manager.bonds.isEmpty())
        assertFalse(manager.bondsKnownFlow.value)

        midgard.answer = { midgard() }
        time += 60_000
        manager.sync()
        assertTrue(manager.bonds.isEmpty())
        assertTrue(manager.bondsKnownFlow.value)
    }

    // Midgard has answered, the nodes are still being read, and the list is still the empty
    // one from before: "known" at that moment would show a wallet with bonds as having none.
    @Test
    fun bondsKnown_turnsTrueOnlyTogetherWithTheListTheAnswerLedTo() = runBlocking {
        lateinit var manager: BondManager
        val knownWhileReadingNodes = mutableListOf<Boolean>()
        val thornode = object : NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Active", "10"))) {
            override suspend fun node(protocol: String, address: String): NodeResponse {
                knownWhileReadingNodes += manager.bondsKnownFlow.value
                return super.node(protocol, address)
            }
        }
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "10", "Active")) }
        manager = manager(midgard, thornode, FakeBondStorage())

        manager.sync()

        assertEquals(listOf(false), knownWhileReadingNodes)
        assertTrue(manager.bondsKnownFlow.value)
        assertEquals(listOf(Bond(NODE_A, BigInteger.TEN, "Active")), manager.bonds)
    }

    @Test
    fun bondsKnown_isTrueWithBondsStoredEarlier_alsoWhileMidgardIsDown() {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.TEN, "Active")))

        val manager = manager(midgardDown, NodesFakeApi(), storage)

        assertTrue(manager.bondsKnownFlow.value)
    }

    // a Midgard outage must neither fail the caller's sync nor freeze the amounts
    @Test
    fun sync_midgardDown_knownNodesStillFollowTheNode() = runBlocking {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.TEN, "Active")))
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Standby", "25")))
        val manager = manager(midgardDown, thornode, storage)

        manager.sync()

        assertEquals(listOf(Bond(NODE_A, BigInteger("25"), "Standby")), manager.bonds)
    }

    @Test
    fun sync_midgardMalformed_keepsLastKnownBonds() = runBlocking {
        val stored = listOf(Bond(NODE_A, BigInteger.TEN, "Active"))
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "abc", "Active")) }
        val manager = manager(midgard, NodesFakeApi(), FakeBondStorage(stored))

        manager.sync()

        assertEquals(stored, manager.bonds)
    }

    @Test
    fun sync_thornodeDown_fallsBackToTheIndexer() = runBlocking {
        val midgard = BondsFakeApi { midgard(BondsResponse.BondNode(NODE_A, "59573523", "Active")) }
        val manager = manager(midgard, NodesFakeApi(), FakeBondStorage())

        manager.sync()

        assertEquals(listOf(Bond(NODE_A, BigInteger("59573523"), "Active")), manager.bonds)
    }

    @Test
    fun sync_bothDown_keepsLastKnownBonds() = runBlocking {
        val stored = listOf(Bond(NODE_A, BigInteger.TEN, "Active"))
        val storage = FakeBondStorage(stored)
        val manager = manager(midgardDown, NodesFakeApi(), storage)

        manager.sync()

        assertEquals(stored, manager.bonds)
        assertEquals(0, storage.saves)
    }

    // everything was unbonded and the operator removed the provider
    @Test
    fun sync_emptyEverywhereClearsStoredBonds() = runBlocking {
        val storage = FakeBondStorage(listOf(Bond(NODE_A, BigInteger.TEN, "Standby")))
        val thornode = NodesFakeApi(mutableMapOf(NODE_A to node(NODE_A, "Standby", walletBond = null)))
        val manager = manager(BondsFakeApi { midgard() }, thornode, storage)

        manager.sync()

        assertTrue(manager.bonds.isEmpty())
        assertTrue(storage.stored.isEmpty())
        assertEquals(BigInteger.ZERO, manager.totalBonded)
    }

    @Test
    fun sync_cancellationPropagates() {
        val manager = manager(BondsFakeApi { throw CancellationException("stopped") }, NodesFakeApi(), FakeBondStorage())

        assertThrows(CancellationException::class.java) {
            runBlocking { manager.sync() }
        }
    }

    @Test
    fun fetchBonds_rejectsMalformedResponses() {
        fun fetch(answer: () -> BondsResponse) = runBlocking {
            MidgardProvider(listOf(BondsFakeApi(answer))).fetchBonds(WALLET)
        }

        // a response about another address must never be shown as this wallet's bond
        assertThrows(InvalidProviderResponse::class.java) {
            fetch { midgard(BondsResponse.BondNode(NODE_A, "1", "Active"), address = NODE_B) }
        }
        assertThrows(InvalidProviderResponse::class.java) { fetch { BondsResponse(WALLET, null) } }
        assertThrows(InvalidProviderResponse::class.java) { fetch { midgard(BondsResponse.BondNode(null, "1", "Active")) } }
        assertThrows(InvalidProviderResponse::class.java) { fetch { midgard(BondsResponse.BondNode(NODE_A, null, "Active")) } }
        assertThrows(InvalidProviderResponse::class.java) { fetch { midgard(BondsResponse.BondNode(NODE_A, "-5", "Active")) } }
        assertThrows(InvalidProviderResponse::class.java) { fetch { midgard(BondsResponse.BondNode(NODE_A, "1", null)) } }
    }
}

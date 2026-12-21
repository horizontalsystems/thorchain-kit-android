package io.horizontalsystems.thorchainkit.account

import io.horizontalsystems.thorchainkit.database.BondStorage
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.models.Bond
import io.horizontalsystems.thorchainkit.models.NodeStatus
import io.horizontalsystems.thorchainkit.network.MidgardProvider
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.math.BigInteger
import java.util.concurrent.ConcurrentHashMap

// Bonded RUNE sits in the bond module, not in the wallet's bank balance, so it is
// tracked separately from BalanceManager, per node.
//
// Two sources, each for what only it can answer:
//  - Midgard says WHICH nodes list this address as a bond provider — thornode has no
//    per-address query. It is an indexer and can run minutes behind the chain.
//  - thornode says HOW MUCH is bonded on a known node, and the node's status, as of
//    the current block. So a bond or unbond shows here seconds after it is included.
class BondManager(
    private val address: String,
    private val network: Network,
    private val midgardProvider: MidgardProvider,
    private val thornodeApiProvider: ThornodeApiProvider,
    private val storage: BondStorage
) {

    // sync() and track() both read, change and write the list
    private val mutex = Mutex()

    // Nodes a bond was just sent to, until a sync has taken them into the list. track() is
    // called right after a broadcast and must not wait: sync() holds the mutex across its
    // network calls, and a caller left waiting there would see a sent bond as one still going out.
    private val tracked = ConcurrentHashMap.newKeySet<String>()

    private val _bondsFlow = MutableStateFlow(storage.getBonds())
    val bondsFlow: StateFlow<List<Bond>> = _bondsFlow

    val bonds: List<Bond>
        get() = _bondsFlow.value

    val totalBonded: BigInteger
        get() = bonds.fold(BigInteger.ZERO) { total, bond -> total + bond.amount }

    // A failure of either source keeps what is known: showing a stale amount is better
    // than dropping it to zero, and an outage must not fail the balance sync this runs in.
    suspend fun sync() = mutex.withLock {
        val pending = tracked.toSet()
        // a tracked node counts as known with nothing bonded yet, as track() would have stored it
        val stored = bonds + pending
            .filter { nodeAddress -> bonds.none { it.nodeAddress == nodeAddress } }
            .map { Bond(it, BigInteger.ZERO, NodeStatus.Unknown.name) }

        // null: Midgard is unreachable, so it neither confirms nor rules out any node
        val listed = try {
            midgardProvider.fetchBonds(address)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            null
        }

        // stored nodes stay candidates: a node bonded to moments ago is not listed yet
        val nodeAddresses = (listed.orEmpty() + stored).map { it.nodeAddress }.distinct()

        val updated = nodeAddresses.mapNotNull { nodeAddress ->
            current(
                nodeAddress = nodeAddress,
                listed = listed?.firstOrNull { it.nodeAddress == nodeAddress },
                stored = stored.firstOrNull { it.nodeAddress == nodeAddress },
                midgardAnswered = listed != null
            )
        }

        if (updated != bonds) {
            storage.saveBonds(updated)
            _bondsFlow.update { updated }
        }
        // kept or dropped, each has had its sync; one tracked meanwhile waits for the next
        tracked.removeAll(pending)
    }

    // Makes a node known before Midgard lists it — called when a bond to it was sent, so
    // the next syncs read the new amount from the node instead of waiting for the indexer.
    //
    // Never waits and never fails the caller: the bond is already on its way, and this is
    // bookkeeping. With a sync running the node is taken up by the next one; otherwise it is
    // stored at once, so it also survives the app being closed before that sync.
    fun track(nodeAddress: String) {
        if (bonds.any { it.nodeAddress == nodeAddress }) return

        tracked.add(nodeAddress)
        if (!mutex.tryLock()) return
        try {
            if (bonds.none { it.nodeAddress == nodeAddress }) {
                val updated = bonds + Bond(nodeAddress, BigInteger.ZERO, NodeStatus.Unknown.name)
                storage.saveBonds(updated)
                _bondsFlow.update { updated }
            }
        } catch (error: Throwable) {
            // the next sync still knows the node from `tracked`
        } finally {
            mutex.unlock()
        }
    }

    // the bond on one node as of now, or null when the node no longer concerns this address
    private suspend fun current(nodeAddress: String, listed: Bond?, stored: Bond?, midgardAnswered: Boolean): Bond? {
        val node = try {
            thornodeApiProvider.fetchNode(Address.fromString(nodeAddress, network))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // the node could not be read: nothing newer than what the indexer or the last sync said
            return listed ?: stored
        }

        // not a node (any more): only the indexer still knows it
        node ?: return listed

        val amount = when {
            node.providers.any { it.address == address } -> node.bondOf(address)
            // An operator bonded before provider lists existed is not on its own node's
            // list; the indexer's amount is the only one there is.
            listed != null -> listed.amount
            !midgardAnswered && stored != null -> stored.amount
            // neither source connects this address to the node: unbonded and removed, or
            // a bond that never went through
            else -> return null
        }

        return Bond(nodeAddress, amount, node.status.name)
    }
}

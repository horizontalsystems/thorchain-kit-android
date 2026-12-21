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
import java.util.concurrent.atomic.AtomicBoolean

// Bonded RUNE sits in the bond module, not in the wallet's bank balance, so it is
// tracked separately from BalanceManager, per node.
//
// Two sources, each for what only it can answer:
//  - Midgard says WHICH nodes list this address as a bond provider — thornode has no
//    per-address query. Midgard keeps no index for this: on every call it reads the whole
//    node list from its thornode and picks the address out. So its answer is current, and
//    each call is costly for the provider. It is asked on the first sync, when the wallet
//    sends a bond or asks for a refresh, and otherwise every few minutes.
//  - thornode says HOW MUCH is bonded on a known node, and the node's status, as of
//    the current block, on every sync. So a bond or unbond shows here seconds after it is
//    included, and a node that has dropped the address leaves the list at once.
class BondManager(
    private val address: String,
    private val network: Network,
    private val midgardProvider: MidgardProvider,
    private val thornodeApiProvider: ThornodeApiProvider,
    private val storage: BondStorage,
    private val now: () -> Long = System::currentTimeMillis
) {

    // sync() and track() both read, change and write the list
    private val mutex = Mutex()

    // Nodes a bond was just sent to, until a sync has taken them into the list. track() is
    // called right after a broadcast and must not wait: sync() holds the mutex across its
    // network calls, and a caller left waiting there would see a sent bond as one still going out.
    private val tracked = ConcurrentHashMap.newKeySet<String>()

    private val _bondsFlow = MutableStateFlow(storage.getBonds())
    val bondsFlow: StateFlow<List<Bond>> = _bondsFlow

    // Whether the list is an answer or only the lack of one. A wallet whose nodes have never
    // been read has an empty list, and so has one that is on no node: only the second may be
    // shown as "nothing bonded". True once Midgard has answered, or with nodes stored earlier.
    private val _bondsKnownFlow = MutableStateFlow(_bondsFlow.value.isNotEmpty())
    val bondsKnownFlow: StateFlow<Boolean> = _bondsKnownFlow

    // set when the list of nodes should be read on the next sync whatever its age
    private val discoveryRequested = AtomicBoolean(true)

    // read and written under the mutex
    private var nextDiscoveryAt = 0L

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

        // null: Midgard was not asked this time or could not be reached, so it neither names
        // new nodes nor rules out any
        val listed = discover()

        // stored nodes are asked about on every sync, listed or not
        val nodeAddresses = (listed.orEmpty() + stored).map { it.nodeAddress }.distinct()

        val updated = nodeAddresses.mapNotNull { nodeAddress ->
            current(
                nodeAddress = nodeAddress,
                listed = listed?.firstOrNull { it.nodeAddress == nodeAddress },
                stored = stored.firstOrNull { it.nodeAddress == nodeAddress }
            )
        }

        if (updated != bonds) {
            storage.saveBonds(updated)
            _bondsFlow.update { updated }
        }
        // Only now, with the list that Midgard's answer led to already out. Set when the answer
        // came, "known" would stand beside the empty list from before it for as long as the
        // nodes take to read, and say "nothing bonded" of a wallet that has bonds.
        if (listed != null) _bondsKnownFlow.update { true }
        // kept or dropped, each has had its sync; one tracked meanwhile waits for the next
        tracked.removeAll(pending)
    }

    /** Has the list of nodes read from Midgard on the next sync, however recently it was. */
    fun requestDiscovery() {
        discoveryRequested.set(true)
    }

    // The nodes Midgard lists for the address, when it is time to ask and it answers.
    private suspend fun discover(): List<Bond>? {
        val time = now()
        if (!discoveryRequested.getAndSet(false) && time < nextDiscoveryAt) return null

        return try {
            midgardProvider.fetchBonds(address).also { nextDiscoveryAt = time + DISCOVERY_INTERVAL }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // an outage or a spent quota: not asked again on every sync
            nextDiscoveryAt = time + DISCOVERY_RETRY
            null
        }
    }

    // Makes a node known without waiting for the next reading of Midgard — called when a bond
    // to it was sent, so the next syncs read the new amount from the node. Without it a bond to
    // a node that listed the address since that reading would not show until the next one.
    //
    // Never waits and never fails the caller: the bond is already on its way, and this is
    // bookkeeping. With a sync running the node is taken up by the next one; otherwise it is
    // stored at once, so it also survives the app being closed before that sync.
    fun track(nodeAddress: String) {
        if (bonds.any { it.nodeAddress == nodeAddress }) return

        discoveryRequested.set(true)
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
    private suspend fun current(nodeAddress: String, listed: Bond?, stored: Bond?): Bond? {
        val node = try {
            thornodeApiProvider.fetchNode(Address.fromString(nodeAddress, network))
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            // the node could not be read: nothing newer than what Midgard or the last sync said
            return listed ?: stored
        }

        // not a node (any more): only Midgard still knows it
        node ?: return listed

        // The node's own list decides. An address it does not list has nothing bonded there:
        // unbonded and removed, or a bond that never went through. Midgard's answer is a
        // reading of the same list a moment earlier, so it is no second opinion.
        return if (node.providers.any { it.address == address }) {
            Bond(nodeAddress, node.bondOf(address), node.status.name)
        } else {
            null
        }
    }

    companion object {
        // how long a reading of the node list stands; the amounts are read on every sync
        private const val DISCOVERY_INTERVAL = 5 * 60 * 1000L

        // how soon Midgard is asked again after it failed to answer
        private const val DISCOVERY_RETRY = 60 * 1000L
    }
}

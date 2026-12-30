package io.horizontalsystems.thorchainkit

import android.content.Context
import io.horizontalsystems.thorchainkit.account.BalanceManager
import io.horizontalsystems.thorchainkit.account.BondManager
import io.horizontalsystems.thorchainkit.database.Storage
import io.horizontalsystems.thorchainkit.database.ThorchainDatabaseManager
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.models.Asset
import io.horizontalsystems.thorchainkit.models.Bond
import io.horizontalsystems.thorchainkit.models.Churn
import io.horizontalsystems.thorchainkit.models.CoinTransfer
import io.horizontalsystems.thorchainkit.models.NodeInfo
import io.horizontalsystems.thorchainkit.models.Transaction
import io.horizontalsystems.thorchainkit.network.ConnectionManager
import io.horizontalsystems.thorchainkit.network.MidgardProvider
import io.horizontalsystems.thorchainkit.network.Network
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import io.horizontalsystems.thorchainkit.sync.SyncTimer
import io.horizontalsystems.thorchainkit.sync.Syncer
import io.horizontalsystems.thorchainkit.sync.TransactionSyncer
import io.horizontalsystems.thorchainkit.transaction.BondMemo
import io.horizontalsystems.thorchainkit.transaction.ISigner
import io.horizontalsystems.thorchainkit.transaction.Signer
import io.horizontalsystems.thorchainkit.transaction.TransactionSender
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.math.BigInteger
import java.net.URL
import java.util.Objects

class ThorchainKit private constructor(
    val address: Address,
    val network: Network,
    private val syncer: Syncer,
    private val transactionSyncer: TransactionSyncer,
    private val balanceManager: BalanceManager,
    private val bondManager: BondManager?,
    private val transactionSender: TransactionSender,
    private val thornodeApiProvider: ThornodeApiProvider,
    private val midgardProvider: MidgardProvider,
    private val storage: Storage
) {

    private var started = false
    private var scope: CoroutineScope? = null

    val receiveAddress: String
        get() = address.toString()

    // decimals of the chain's native settlement asset (e.g. 8 for RUNE) — per-chain,
    // so consumers format amounts without hardcoding a constant
    val decimals: Int
        get() = network.assetResolver.decimals

    // bank denom of the chain's native settlement asset (e.g. "rune")
    val nativeDenom: String
        get() = network.assetResolver.nativeDenom

    val lastBlockHeight: Long
        get() = syncer.lastBlockHeight

    val lastBlockHeightFlow: StateFlow<Long>
        get() = syncer.lastBlockHeightFlow

    val runeBalance: BigInteger
        get() = balanceManager.runeBalance

    val runeBalanceFlow: StateFlow<BigInteger>
        get() = balanceManager.runeBalanceFlow

    val balances: Map<String, BigInteger>
        get() = balanceManager.balancesFlow.value

    val balancesFlow: StateFlow<Map<String, BigInteger>>
        get() = balanceManager.balancesFlow

    // RUNE bonded to nodes, per node. Not part of the bank balances above: it sits in
    // the bond module until unbonded. Always empty on networks without node bonding.
    val bonds: List<Bond>
        get() = bondManager?.bonds ?: emptyList()

    val bondsFlow: StateFlow<List<Bond>>
        get() = bondManager?.bondsFlow ?: noBondsFlow

    val totalBonded: BigInteger
        get() = bondManager?.totalBonded ?: BigInteger.ZERO

    // False while the nodes that list the address have never been read: an empty [bonds] is
    // then the lack of an answer, not "nothing bonded".
    val bondsKnownFlow: StateFlow<Boolean>
        get() = bondManager?.bondsKnownFlow ?: bondsAlwaysKnownFlow

    val syncState: SyncState
        get() = syncer.syncState

    val syncStateFlow: StateFlow<SyncState>
        get() = syncer.syncStateFlow

    val transactionsSyncState: SyncState
        get() = transactionSyncer.syncState

    val transactionsSyncStateFlow: StateFlow<SyncState>
        get() = transactionSyncer.syncStateFlow

    val transactionsFlow: SharedFlow<List<Transaction>>
        get() = transactionSyncer.transactionsFlow

    fun getDenomBalance(denom: String): BigInteger {
        return balanceManager.balance(denom)
    }

    fun getDenomBalanceFlow(denom: String): Flow<BigInteger> {
        return balanceManager.balancesFlow
            .map { it[denom] ?: BigInteger.ZERO }
            .distinctUntilChanged()
    }

    fun getTransactions(fromTimestamp: Long? = null, limit: Int? = null): List<Transaction> {
        return storage.getTransactions(fromTimestamp, limit)
    }

    fun getPendingTransactions(): List<Transaction> {
        return storage.getPendingTransactions()
    }

    fun start() {
        if (started) return
        started = true

        scope = CoroutineScope(Dispatchers.IO).also {
            syncer.start(it)
        }
    }

    fun stop() {
        started = false
        syncer.stop()

        scope?.cancel()
    }

    fun pause() {
        syncer.pause()
    }

    fun resume() {
        syncer.resume()
    }

    fun refresh() {
        bondManager?.requestDiscovery()
        syncer.refresh()
    }

    suspend fun estimateFee(): BigInteger {
        return thornodeApiProvider.fetchNativeTxFee()
    }

    suspend fun send(
        to: Address,
        amount: BigInteger,
        denom: String = network.assetResolver.nativeDenom,
        memo: String? = null,
        signer: ISigner
    ): String {
        require(to.prefix == network.addressPrefix) { "Address prefix mismatch: ${to.prefix}" }

        return sent({ record -> transactionSender.send(to, amount, denom, memo, signer, record) }) { txHash ->
            // Only the native asset: its Midgard notation is known, and the record must name
            // the asset exactly as Midgard will, or consumers see two different transfers.
            if (denom == network.nativeDenom) {
                recordSent(
                    hash = txHash,
                    type = Transaction.TYPE_SEND,
                    memo = memo,
                    incoming = listOf(CoinTransfer(address.toString(), nativeAsset, amount)),
                    outgoing = listOf(CoinTransfer(to.toString(), nativeAsset, amount))
                )
            }
        }
    }

    suspend fun deposit(
        asset: Asset,
        amount: BigInteger,
        memo: String,
        signer: ISigner
    ): String {
        val txHash = transactionSender.deposit(asset, amount, memo, signer)
        refresh()
        return txHash
    }

    // null when the address is not a node
    suspend fun fetchNode(nodeAddress: Address): NodeInfo? {
        require(nodeAddress.prefix == network.addressPrefix) { "Address prefix mismatch: ${nodeAddress.prefix}" }

        return thornodeApiProvider.fetchNode(nodeAddress)
    }

    // The latest churn: node rewards were last paid then, and what a node shows as its current
    // award has built up since. Null when Midgard knows of none.
    suspend fun fetchLastChurn(): Churn? {
        require(network.supportsBonding) { "Bonding is not supported on $network" }

        return midgardProvider.fetchLastChurn()
    }

    // Adds `amount` of the native asset to the node's bond. Only the node's operator and
    // the bond providers it whitelisted can bond — check NodeInfo.isBondProvider first,
    // a bond from anyone else fails on-chain.
    suspend fun bond(nodeAddress: Address, amount: BigInteger, signer: ISigner): String {
        require(network.supportsBonding) { "Bonding is not supported on $network" }
        require(nodeAddress.prefix == network.addressPrefix) { "Address prefix mismatch: ${nodeAddress.prefix}" }

        return sent({ record -> transactionSender.bond(nodeAddress, amount, signer, record) }) { txHash ->
            bondManager?.track(nodeAddress.toString())
            recordSent(
                hash = txHash,
                type = Transaction.TYPE_BOND,
                memo = BondMemo.bond(nodeAddress),
                incoming = listOf(CoinTransfer(address.toString(), nativeAsset, amount)),
                outgoing = emptyList()
            )
        }
    }

    // Returns `amount` of the wallet's bond on the node; 0 returns all of it. Fails
    // on-chain while the node is active or ready — check NodeStatus.canUnbond first.
    suspend fun unbond(nodeAddress: Address, amount: BigInteger, signer: ISigner): String {
        require(network.supportsBonding) { "Bonding is not supported on $network" }
        require(nodeAddress.prefix == network.addressPrefix) { "Address prefix mismatch: ${nodeAddress.prefix}" }

        return sent({ record -> transactionSender.unbond(nodeAddress, amount, signer, record) }) { txHash ->
            // What comes back is known only once the node has processed it. Until then the
            // record carries what is expected: the requested amount, or for "everything"
            // (amount 0) the bond last seen on the node — a 0 would read as nothing returned.
            val expected = if (amount.signum() > 0) {
                amount
            } else {
                bonds.firstOrNull { it.nodeAddress == nodeAddress.toString() }?.amount ?: BigInteger.ZERO
            }
            recordSent(
                hash = txHash,
                type = Transaction.TYPE_UNBOND,
                memo = BondMemo.unbond(nodeAddress, amount),
                incoming = emptyList(),
                outgoing = if (expected.signum() > 0) {
                    listOf(CoinTransfer(nodeAddress.toString(), nativeAsset, expected))
                } else {
                    emptyList()
                }
            )
        }
    }

    private val nativeAsset: String
        get() = network.assetResolver.assetFor(network.nativeDenom).toString()

    // A broadcast with its bookkeeping. The transaction is noted down, and the balances and
    // history read again, whether it was accepted or its outcome is unknown: see sendAndRecord.
    private suspend fun sent(
        send: suspend (record: suspend (hash: String) -> Unit) -> String,
        record: suspend (hash: String) -> Unit
    ): String {
        try {
            return send(record)
        } finally {
            refresh()
        }
    }

    // The transaction is already broadcast: failing to note it down must not be reported
    // as a failure to send, which would invite sending it again.
    private suspend fun recordSent(
        hash: String,
        type: String,
        memo: String?,
        incoming: List<CoinTransfer>,
        outgoing: List<CoinTransfer>
    ) {
        try {
            transactionSyncer.addSent(
                Transaction.sent(hash, System.currentTimeMillis() / 1000, type, memo, incoming, outgoing)
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
        }
    }

    fun statusInfo(): Map<String, Any> {
        val statusInfo = LinkedHashMap<String, Any>()

        statusInfo["Started"] = started
        statusInfo["Address"] = receiveAddress
        statusInfo["Last Block Height"] = lastBlockHeight
        statusInfo["Sync State"] = syncState
        statusInfo["Transactions Sync State"] = transactionsSyncState
        statusInfo["RUNE Balance"] = runeBalance
        statusInfo["Bonded"] = totalBonded

        return statusInfo
    }

    sealed class SyncState {
        class Synced : SyncState()
        class NotSynced(val error: Throwable) : SyncState()
        class Syncing(val progress: Double? = null) : SyncState()

        override fun toString(): String = when (this) {
            is Syncing -> "Syncing ${progress?.let { "${it * 100}" } ?: ""}"
            is NotSynced -> "NotSynced ${error.javaClass.simpleName} - message: ${error.message}"
            else -> this.javaClass.simpleName
        }

        override fun equals(other: Any?): Boolean {
            if (other !is SyncState) return false
            if (other.javaClass != this.javaClass) return false
            if (other is Syncing && this is Syncing) return other.progress == this.progress
            return true
        }

        override fun hashCode(): Int {
            if (this is Syncing) return Objects.hashCode(this.progress)
            return Objects.hashCode(this.javaClass.name)
        }
    }

    sealed class SyncError : Throwable() {
        class NotStarted : SyncError()
        class NoNetworkConnection : SyncError()
    }

    // The signer returned something the kit cannot use. Nothing was broadcast or recorded.
    sealed class SignError(message: String) : Exception(message) {
        // the signature is not the 64 bytes of a compact `r | s` signature
        class InvalidSignatureLength : SignError("Signer returned a signature of the wrong length")

        // the signature has a high `s`, or was not made by the signer's public key over the digest
        // the kit asked to sign
        class InvalidSignature : SignError("Signer returned an invalid signature")
    }

    companion object {

        private val noBondsFlow: StateFlow<List<Bond>> = MutableStateFlow(emptyList())
        // a network without bonding has no bonds, and that is known
        private val bondsAlwaysKnownFlow: StateFlow<Boolean> = MutableStateFlow(true)

        fun getAddress(seed: ByteArray, network: Network): Address {
            val privateKey = Signer.privateKey(seed, network)
            return Signer.address(privateKey, network)
        }

        fun getInstance(
            context: Context,
            seed: ByteArray,
            network: Network,
            walletId: String,
            syncInterval: Long = 15,
            thornodeUrls: List<URL> = network.thornodeUrls,
            midgardUrls: List<URL> = network.midgardUrls
        ): ThorchainKit {
            return getInstance(context, getAddress(seed, network), network, walletId, syncInterval, thornodeUrls, midgardUrls)
        }

        // watch-account mode: address only; send/deposit will fail with SignerMismatch
        fun getInstance(
            context: Context,
            address: Address,
            network: Network,
            walletId: String,
            syncInterval: Long = 15,
            thornodeUrls: List<URL> = network.thornodeUrls,
            midgardUrls: List<URL> = network.midgardUrls
        ): ThorchainKit {
            require(address.prefix == network.addressPrefix) { "Address prefix mismatch: ${address.prefix}" }

            val thornodeApiProvider = ThornodeApiProvider.create(thornodeUrls, network.protocolPath)
            val midgardProvider = MidgardProvider.create(midgardUrls)

            val mainDatabase = ThorchainDatabaseManager.getMainDatabase(context, network, walletId)
            val storage = Storage(mainDatabase)

            val balanceManager = BalanceManager(storage, network)
            val bondManager = if (network.supportsBonding) {
                BondManager(address.toString(), network, midgardProvider, thornodeApiProvider, storage)
            } else {
                null
            }
            val transactionSyncer = TransactionSyncer(address.toString(), midgardProvider, storage, thornodeApiProvider)
            val syncTimer = SyncTimer(syncInterval, ConnectionManager(context))
            val syncer = Syncer(address, syncTimer, thornodeApiProvider, balanceManager, bondManager, transactionSyncer, storage)
            val transactionSender = TransactionSender(address, network, thornodeApiProvider)

            return ThorchainKit(
                address = address,
                network = network,
                syncer = syncer,
                transactionSyncer = transactionSyncer,
                balanceManager = balanceManager,
                bondManager = bondManager,
                transactionSender = transactionSender,
                thornodeApiProvider = thornodeApiProvider,
                midgardProvider = midgardProvider,
                storage = storage
            )
        }

        fun clear(context: Context, network: Network, walletId: String) {
            ThorchainDatabaseManager.clear(context, network, walletId)
        }
    }
}

package io.horizontalsystems.thorchainkit.transaction

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// Runs a broadcast and has the transaction noted down, also when its outcome is unknown.
//
// A lost or ambiguous answer is not a failure: the transaction may be on its way. It is noted
// down as pending exactly like one that was accepted, so the history shows it and the wallet
// does not look as if nothing was sent. The error still reaches the caller, who must not build
// a new transaction for the same payment. The record then settles as any the kit made does:
// the indexer's record replaces it, or the node's verdict marks it failed.
//
// `record` runs after the broadcast. The hash of a transaction that was refused outright is
// never noted down.
//
// Once started, the broadcast and its bookkeeping run to their end even when the caller is
// cancelled, as when the user leaves the screen that sent it. A cancelled wait would otherwise
// drop a transaction that is already with the node: no record, nothing in the history, and
// nothing to stop the same payment being made again.
internal suspend fun sendAndRecord(send: suspend () -> String, record: suspend (hash: String) -> Unit): String =
    withContext(NonCancellable) {
        val txHash = try {
            send()
        } catch (error: TransactionSender.SendError.PossiblyAccepted) {
            record(error.txHash)
            throw error
        }
        record(txHash)
        txHash
    }

package io.horizontalsystems.thorchainkit.transaction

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
internal suspend fun sendAndRecord(send: suspend () -> String, record: suspend (hash: String) -> Unit): String {
    val txHash = try {
        send()
    } catch (error: TransactionSender.SendError.PossiblyAccepted) {
        record(error.txHash)
        throw error
    }
    record(txHash)

    return txHash
}

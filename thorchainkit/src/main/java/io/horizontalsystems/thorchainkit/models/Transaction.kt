package io.horizontalsystems.thorchainkit.models

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.math.BigInteger

@Entity
data class Transaction(
    @PrimaryKey
    val hash: String,
    val blockHeight: Long,
    val timestamp: Long,
    val type: String,
    val status: String,
    val memo: String?,
    val incoming: List<CoinTransfer>,
    val outgoing: List<CoinTransfer>
) {

    val isPending: Boolean
        get() = status == STATUS_PENDING

    val isFailed: Boolean
        get() = status == STATUS_FAILED

    // recorded by the kit when it broadcast the transaction; Midgard has not reported it
    // yet (its records always carry the block they were included in)
    val isSentLocally: Boolean
        get() = isPending && blockHeight == 0L

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_FAILED = "failed"
        const val TYPE_FAILED = "failed"
        const val TYPE_SEND = "send"
        const val TYPE_BOND = "bond"
        const val TYPE_UNBOND = "unbond"

        // a transaction the kit has just broadcast, as it stands until Midgard reports it
        fun sent(
            hash: String,
            timestamp: Long,
            type: String,
            memo: String?,
            incoming: List<CoinTransfer>,
            outgoing: List<CoinTransfer>
        ) = Transaction(
            hash = hash,
            blockHeight = 0,
            timestamp = timestamp,
            type = type,
            status = STATUS_PENDING,
            memo = memo,
            incoming = incoming,
            outgoing = outgoing
        )
    }
}

data class CoinTransfer(
    val address: String,
    val asset: String,
    val amount: BigInteger
)

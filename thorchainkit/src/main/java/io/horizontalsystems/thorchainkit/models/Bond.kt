package io.horizontalsystems.thorchainkit.models

import androidx.room.Entity
import androidx.room.PrimaryKey
import java.math.BigInteger

// the wallet's bond on one node, as last reported by Midgard
@Entity
data class Bond(
    @PrimaryKey
    val nodeAddress: String,
    val amount: BigInteger,
    val status: String
) {

    val nodeStatus: NodeStatus
        get() = NodeStatus.from(status)
}

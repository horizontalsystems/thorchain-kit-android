package io.horizontalsystems.thorchainkit.transaction

import io.horizontalsystems.thorchainkit.models.Address
import java.math.BigInteger

// MsgDeposit memos of the node bond module: BOND:<node>[:<provider>[:<fee>]] and
// UNBOND:<node>:<amount>[:<provider>]
object BondMemo {

    enum class Type { Bond, Unbond }

    data class Parsed(
        val type: Type,
        val nodeAddress: String,
        // UNBOND only: requested amount in base units, 0 meaning everything
        val amount: BigInteger?
    )

    private const val BOND = "BOND"
    private const val UNBOND = "UNBOND"

    fun bond(nodeAddress: Address): String = "$BOND:$nodeAddress"

    // amount is in base units; 0 (or more than the provider's bond) unbonds everything
    fun unbond(nodeAddress: Address, amount: BigInteger): String {
        require(amount.signum() >= 0) { "Negative unbond amount: $amount" }
        return "$UNBOND:$nodeAddress:$amount"
    }

    // null for any memo that is not a bond or an unbond
    fun parse(memo: String?): Parsed? {
        val parts = memo?.split(':') ?: return null
        val nodeAddress = parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: return null

        // thornode matches the memo function case-insensitively
        return when (parts[0].uppercase()) {
            BOND -> Parsed(Type.Bond, nodeAddress, null)
            UNBOND -> Parsed(Type.Unbond, nodeAddress, parts.getOrNull(2)?.toBigIntegerOrNull())
            else -> null
        }
    }
}

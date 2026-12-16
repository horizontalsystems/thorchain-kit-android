package io.horizontalsystems.thorchainkit.models

import java.math.BigInteger

enum class NodeStatus {
    Active, Ready, Standby, Whitelisted, Disabled, Unknown;

    // thornode rejects a BOND only while the node is ready to churn in
    val canBond: Boolean
        get() = this != Ready

    // bond is locked while the node secures the vaults, or is about to
    val canUnbond: Boolean
        get() = this != Active && this != Ready

    companion object {
        fun from(value: String?): NodeStatus {
            return entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: Unknown
        }
    }
}

data class BondProvider(
    val address: String,
    val bond: BigInteger
)

data class NodeInfo(
    val address: String,
    val status: NodeStatus,
    val operatorAddress: String,
    val totalBond: BigInteger,
    // share of the providers' rewards kept by the operator, in basis points
    val operatorFeeBps: Int,
    val providers: List<BondProvider>
) {

    // only the operator and the providers it whitelisted may bond to the node;
    // a BOND from anyone else fails on-chain
    fun isBondProvider(address: String): Boolean {
        return address == operatorAddress || providers.any { it.address == address }
    }

    fun bondOf(address: String): BigInteger {
        return providers.firstOrNull { it.address == address }?.bond ?: BigInteger.ZERO
    }
}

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
    val providers: List<BondProvider>,
    // What the node would be paid if the churn came now; shared out among its providers at the
    // next one. Zero for a node that is not active. It is the node's share of the whole reward
    // pool, and the pool is not empty after a churn: what was withheld for slash points stays in
    // it. So this is not "earned since the last churn", and no rate can be read from its size
    // and the time since that churn.
    val currentAward: BigInteger = BigInteger.ZERO
) {

    /**
     * The part of [currentAward] that [address] is due at the next churn, as thornode shares it
     * out: the operator's fee comes off the whole award first, the rest is split by bond.
     *
     * An estimate until the churn happens: the award keeps growing, and slash points or a change
     * of anyone's bond move the shares.
     */
    fun pendingRewardOf(address: String): BigInteger {
        val bonded = providers.fold(BigInteger.ZERO) { total, provider -> total + provider.bond }
        // No bond recorded per provider: a node bonded before provider lists existed, whose
        // bond is its operator's alone. thornode gives such a node's whole award to the operator.
        if (bonded.signum() == 0) return if (address == operatorAddress) currentAward else BigInteger.ZERO

        val fee = currentAward * BigInteger.valueOf(operatorFeeBps.toLong()) / MAX_BASIS_POINTS
        val share = (currentAward - fee) * bondOf(address) / bonded

        // the fee is the operator's too, though it is paid to the wallet and not into the bond
        return if (address == operatorAddress) share + fee else share
    }

    // only the operator and the providers it whitelisted may bond to the node;
    // a BOND from anyone else fails on-chain
    fun isBondProvider(address: String): Boolean {
        return address == operatorAddress || providers.any { it.address == address }
    }

    fun bondOf(address: String): BigInteger {
        return providers.firstOrNull { it.address == address }?.bond ?: BigInteger.ZERO
    }

    private companion object {
        val MAX_BASIS_POINTS: BigInteger = BigInteger.valueOf(10_000)
    }
}

/** A change of the active node set; node rewards are paid out at each one. */
data class Churn(
    val height: Long,
    // seconds since the epoch
    val timestamp: Long
)

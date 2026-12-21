package io.horizontalsystems.thorchainkit

import io.horizontalsystems.thorchainkit.models.BondProvider
import io.horizontalsystems.thorchainkit.models.Churn
import io.horizontalsystems.thorchainkit.models.NodeInfo
import io.horizontalsystems.thorchainkit.models.NodeStatus
import io.horizontalsystems.thorchainkit.network.ActionsResponse
import io.horizontalsystems.thorchainkit.network.BondsResponse
import io.horizontalsystems.thorchainkit.network.ChurnResponse
import io.horizontalsystems.thorchainkit.network.InvalidProviderResponse
import io.horizontalsystems.thorchainkit.network.MidgardApi
import io.horizontalsystems.thorchainkit.network.MidgardProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.math.BigInteger

class BondRewardTest {

    private val operator = "thor1operator"
    private val provider = "thor1provider"
    private val other = "thor1other"

    private fun node(award: String, feeBps: Int = 2000, providers: List<BondProvider>) = NodeInfo(
        address = "thor1node",
        status = NodeStatus.Active,
        operatorAddress = operator,
        totalBond = providers.fold(BigInteger.ZERO) { total, it -> total + it.bond },
        operatorFeeBps = feeBps,
        providers = providers,
        currentAward = BigInteger(award),
    )

    private fun bond(address: String, amount: String) = BondProvider(address, BigInteger(amount))

    // mainnet node thor1fj6z…r8rtpq on 2026-12-18: award 4925.44293977, fee 20%, a provider with
    // 191380.60453659 of 1122096.28774198 bonded is due 672.05 RUNE
    @Test
    fun pendingReward_isTheProvidersShare_afterTheOperatorsFee() {
        val node = node(
            award = "492544293977",
            providers = listOf(
                bond(operator, "93071568320539"),
                bond(provider, "19138060453659"),
            )
        )

        assertEquals(BigInteger("67205230618"), node.pendingRewardOf(provider))
    }

    @Test
    fun pendingReward_ofTheOperator_includesTheFee() {
        val node = node(
            award = "1000",
            feeBps = 1000,
            providers = listOf(bond(operator, "300"), bond(provider, "700")),
        )

        // fee 100; the other 900 is split 30/70
        assertEquals(BigInteger("630"), node.pendingRewardOf(provider))
        assertEquals(BigInteger("370"), node.pendingRewardOf(operator))
    }

    // A node bonded before provider lists existed has none, and its bond is the operator's
    // alone. thornode pays such a node's whole award to the operator, fee and all.
    @Test
    fun pendingReward_ofANodeWithNoProviderList_isTheOperators() {
        val legacy = NodeInfo(
            address = "thor1node",
            status = NodeStatus.Active,
            operatorAddress = operator,
            totalBond = BigInteger("30000000000000"),
            operatorFeeBps = 2000,
            providers = emptyList(),
            currentAward = BigInteger("1000"),
        )

        assertEquals(BigInteger("1000"), legacy.pendingRewardOf(operator))
        assertEquals(BigInteger.ZERO, legacy.pendingRewardOf(provider))

        // the same when the list is there but holds no bond
        val unbonded = node(award = "1000", providers = listOf(bond(operator, "0"), bond(provider, "0")))
        assertEquals(BigInteger("1000"), unbonded.pendingRewardOf(operator))
        assertEquals(BigInteger.ZERO, unbonded.pendingRewardOf(provider))
    }

    @Test
    fun pendingReward_isZero_withoutABondOrAnAward() {
        val providers = listOf(bond(operator, "300"), bond(provider, "0"))

        assertEquals(BigInteger.ZERO, node("1000", providers = providers).pendingRewardOf(provider))
        assertEquals(BigInteger.ZERO, node("1000", providers = providers).pendingRewardOf(other))
        assertEquals(BigInteger.ZERO, node("0", providers = listOf(bond(provider, "5"))).pendingRewardOf(provider))
        assertEquals(BigInteger.ZERO, node("1000", providers = emptyList()).pendingRewardOf(provider))
    }

    private class FakeMidgardApi(private val churns: List<ChurnResponse?>) : MidgardApi {
        override suspend fun actions(address: String, limit: Int, nextPageToken: String?, txId: String?): ActionsResponse =
            throw NotImplementedError("actions")

        override suspend fun bonds(address: String): BondsResponse = throw NotImplementedError("bonds")

        override suspend fun churns(): List<ChurnResponse?> = churns
    }

    private fun lastChurn(vararg churns: ChurnResponse?) = runBlocking {
        MidgardProvider(listOf(FakeMidgardApi(churns.toList()))).fetchLastChurn()
    }

    @Test
    fun lastChurn_isTheFirstOfTheList_inSeconds() {
        val churn = lastChurn(
            ChurnResponse("1797456072684030487", "29125592"),
            ChurnResponse("1797189814905940406", "29081664"),
        )

        assertEquals(Churn(height = 29125592, timestamp = 1797456072), churn)
    }

    @Test
    fun lastChurn_isNull_whenThereIsNone() {
        assertNull(lastChurn())
    }

    @Test(expected = InvalidProviderResponse::class)
    fun lastChurn_withABadDate_isRefused() {
        lastChurn(ChurnResponse("yesterday", "29125592"))
    }

    @Test(expected = InvalidProviderResponse::class)
    fun lastChurn_withoutAHeight_isRefused() {
        lastChurn(ChurnResponse("1797456072684030487", null))
    }
}

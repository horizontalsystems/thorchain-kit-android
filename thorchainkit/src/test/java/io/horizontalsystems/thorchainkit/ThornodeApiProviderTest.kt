package io.horizontalsystems.thorchainkit

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.horizontalsystems.thorchainkit.models.NodeStatus
import io.horizontalsystems.thorchainkit.network.InvalidProviderResponse
import io.horizontalsystems.thorchainkit.network.NodeResponse
import io.horizontalsystems.thorchainkit.network.ThornodeApiProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Test
import java.math.BigInteger

class ThornodeApiProviderTest {

    private val baseAccountJson = """
        {
          "@type": "/cosmos.auth.v1beta1.BaseAccount",
          "address": "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0",
          "pub_key": null,
          "account_number": "123456",
          "sequence": "42"
        }
        """

    @Test
    fun parseAccountInfo_baseAccount() {
        val json = JsonParser.parseString(baseAccountJson).asJsonObject

        val accountInfo = ThornodeApiProvider.parseAccountInfo(json)

        assertEquals(123456L, accountInfo.accountNumber)
        assertEquals(42L, accountInfo.sequence)
    }

    @Test
    fun parseAccountInfo_moduleAccount() {
        // real payload shape returned for thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt (reserve)
        val json = JsonParser.parseString(
            """
            {
              "@type": "/cosmos.auth.v1beta1.ModuleAccount",
              "base_account": {
                "address": "thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt",
                "pub_key": null,
                "account_number": "8",
                "sequence": "0"
              },
              "name": "reserve",
              "permissions": []
            }
            """
        ).asJsonObject

        val accountInfo = ThornodeApiProvider.parseAccountInfo(json)

        assertEquals(8L, accountInfo.accountNumber)
        assertEquals(0L, accountInfo.sequence)
    }

    @Test
    fun parseAccountInfo_unsupportedType() {
        val json = JsonParser.parseString("""{"@type": "/cosmos.auth.v1beta1.SomethingElse"}""").asJsonObject

        assertThrows(IllegalArgumentException::class.java) {
            ThornodeApiProvider.parseAccountInfo(json)
        }
    }

    @Test
    fun parseAccountInfo_addressMatch() {
        val json = JsonParser.parseString(baseAccountJson).asJsonObject

        val accountInfo = ThornodeApiProvider.parseAccountInfo(json, "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0")

        assertEquals(123456L, accountInfo.accountNumber)
    }

    @Test
    fun parseAccountInfo_addressMismatch() {
        // the response must be about the queried account — a provider answering for a
        // different address must be rejected, not signed over
        val json = JsonParser.parseString(baseAccountJson).asJsonObject

        assertThrows(InvalidProviderResponse::class.java) {
            ThornodeApiProvider.parseAccountInfo(json, "thor1dheycdevq39qlkxs2a6wuuzyn4aqxhve4qxtxt")
        }
    }

    @Test
    fun parseAccountInfo_missingSequence() {
        val json = JsonParser.parseString(
            """
            {
              "@type": "/cosmos.auth.v1beta1.BaseAccount",
              "address": "thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0",
              "account_number": "123456"
            }
            """
        ).asJsonObject

        assertThrows(InvalidProviderResponse::class.java) {
            ThornodeApiProvider.parseAccountInfo(json)
        }
    }

    private val nodeAddress = "thor10czf2s89h79fsjmqqck85cdqeq536hw5ngz4lt"

    // trimmed real payload of /thorchain/node/{address}
    private fun nodeJson(
        status: String = "Active",
        address: String = nodeAddress,
        fee: String = "2000",
        providers: String = """[
            {"bond_address": "thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt", "bond": "293064120"},
            {"bond_address": "thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a", "bond": "59573523"}
        ]"""
    ) = """
        {
          "node_address": "$address",
          "status": "$status",
          "node_operator_address": "thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt",
          "total_bond": "70558815523299",
          "bond_providers": {"node_operator_fee": "$fee", "providers": $providers},
          "current_award": "1368821229029"
        }
    """

    private fun parseNode(json: String) =
        ThornodeApiProvider.parseNodeInfo(Gson().fromJson(json, NodeResponse::class.java), nodeAddress)

    @Test
    fun parseNodeInfo_active() {
        val node = parseNode(nodeJson())!!

        assertEquals(nodeAddress, node.address)
        assertEquals(NodeStatus.Active, node.status)
        assertEquals("thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt", node.operatorAddress)
        assertEquals(BigInteger("70558815523299"), node.totalBond)
        assertEquals(2000, node.operatorFeeBps)
        assertEquals(2, node.providers.size)
        assertEquals(BigInteger("59573523"), node.bondOf("thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a"))
        assertEquals(BigInteger("1368821229029"), node.currentAward)
    }

    @Test
    fun parseNodeInfo_bondProviders() {
        val node = parseNode(nodeJson())!!

        // the operator and whitelisted providers may bond; nobody else
        assertTrue(node.isBondProvider("thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt"))
        assertTrue(node.isBondProvider("thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a"))
        assertFalse(node.isBondProvider("thor1gm00vwsfcp48enm4uv9e5dhm37jtd0ye27wrx0"))
    }

    @Test
    fun parseNodeInfo_statusRules() {
        assertFalse(parseNode(nodeJson(status = "Active"))!!.status.canUnbond)
        assertFalse(parseNode(nodeJson(status = "Ready"))!!.status.canUnbond)
        assertFalse(parseNode(nodeJson(status = "Ready"))!!.status.canBond)
        assertTrue(parseNode(nodeJson(status = "Standby"))!!.status.canUnbond)
        assertTrue(parseNode(nodeJson(status = "Active"))!!.status.canBond)
    }

    // thornode answers 200 with an empty "Unknown" record for an address that is not a node
    @Test
    fun parseNodeInfo_notANode() {
        val json = """
            {
              "node_address": "$nodeAddress",
              "status": "Unknown",
              "node_operator_address": "",
              "total_bond": "0",
              "bond_providers": {"node_operator_fee": "0", "providers": null}
            }
        """

        assertNull(parseNode(json))
    }

    @Test
    fun parseNodeInfo_noProviders() {
        val node = parseNode(nodeJson(providers = "null"))!!

        assertTrue(node.providers.isEmpty())
        assertTrue(node.isBondProvider("thor1tfm4q8u57qzsznpvh02s8j483aga63cl02k6jt"))
    }

    @Test
    fun parseNodeInfo_addressMismatch() {
        assertThrows(InvalidProviderResponse::class.java) {
            parseNode(nodeJson(address = "thor1wd59r6pn0fdaxpu2vcgjypfzr9qh34rhml07ns"))
        }
    }

    @Test
    fun parseNodeInfo_malformed() {
        assertThrows(InvalidProviderResponse::class.java) { parseNode(nodeJson(fee = "abc")) }
        assertThrows(InvalidProviderResponse::class.java) { parseNode(nodeJson(fee = "10001")) }
        assertThrows(InvalidProviderResponse::class.java) {
            parseNode(nodeJson(providers = """[{"bond_address": "thor1gldel9ltf7tlmfrtuual8f05z20ds00kwpmr7a", "bond": "-1"}]"""))
        }
        assertThrows(InvalidProviderResponse::class.java) {
            parseNode(nodeJson(providers = """[{"bond": "1"}]"""))
        }
    }
}

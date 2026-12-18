package io.horizontalsystems.thorchainkit.network

import io.horizontalsystems.thorchainkit.models.Bond
import io.horizontalsystems.thorchainkit.models.Churn
import kotlinx.coroutines.CancellationException
import retrofit2.HttpException
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.math.BigInteger
import java.net.URL

// the api list is the injection point for tests; real instances come from `create`.
// it cannot be a second constructor: List<URL> and List<MidgardApi> erase to the
// same JVM signature
class MidgardProvider internal constructor(
    private val apis: List<MidgardApi>
) {

    suspend fun fetchActions(
        address: String,
        limit: Int = 50,
        nextPageToken: String? = null,
        txId: String? = null
    ): Pair<List<MidgardAction>, String?> =
        withFailover { api ->
            val response = api.actions(address, limit, nextPageToken, txId)
            val actions = response.actions
                ?: throw InvalidProviderResponse("actions: missing 'actions' field")

            Pair(actions, response.meta?.nextPageToken?.takeIf { it.isNotEmpty() })
        }

    // null when Midgard knows of no churn
    suspend fun fetchLastChurn(): Churn? =
        withFailover { api ->
            val latest = api.churns().firstOrNull() ?: return@withFailover null

            val height = latest.height?.toLongOrNull()?.takeIf { it > 0 }
                ?: throw InvalidProviderResponse("churns: invalid height: ${latest.height}")
            val nanoseconds = latest.date?.toLongOrNull()?.takeIf { it > 0 }
                ?: throw InvalidProviderResponse("churns: invalid date: ${latest.date}")

            Churn(height = height, timestamp = nanoseconds / NANOSECONDS_IN_SECOND)
        }

    // the address's bond on every node it bonded to; empty when it has none
    suspend fun fetchBonds(address: String): List<Bond> =
        withFailover { api ->
            val response = api.bonds(address)

            // the response must be about the address we asked for
            if (response.address != address) {
                throw InvalidProviderResponse("bonds: address mismatch: ${response.address}, expected: $address")
            }

            val nodes = response.nodes
                ?: throw InvalidProviderResponse("bonds: missing 'nodes' field")

            nodes.map { node ->
                val amountString = node.bond
                    ?: throw InvalidProviderResponse("bonds: missing bond")
                val amount = try {
                    BigInteger(amountString)
                } catch (error: NumberFormatException) {
                    throw InvalidProviderResponse("bonds: invalid bond: $amountString")
                }
                if (amount.signum() < 0) {
                    throw InvalidProviderResponse("bonds: negative bond: $amountString")
                }

                Bond(
                    nodeAddress = node.address?.takeIf { it.isNotEmpty() }
                        ?: throw InvalidProviderResponse("bonds: missing node address"),
                    amount = amount,
                    status = node.status
                        ?: throw InvalidProviderResponse("bonds: missing status")
                )
            }
        }

    private suspend fun <T> withFailover(block: suspend (MidgardApi) -> T): T {
        var lastError: Throwable? = null

        apis.forEach { api ->
            try {
                return block(api)
            } catch (error: HttpException) {
                // client errors are definitive answers, not provider outages
                if (error.code() < 500) throw error
                lastError = error
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                lastError = error
            }
        }

        throw lastError ?: IllegalStateException("No midgard providers configured")
    }

    companion object {
        private const val NANOSECONDS_IN_SECOND = 1_000_000_000L

        fun create(baseUrls: List<URL>) = MidgardProvider(
            baseUrls.map {
                Retrofit.Builder()
                    .baseUrl(it.toString())
                    .client(ApiClient.build())
                    .addConverterFactory(GsonConverterFactory.create())
                    .build()
                    .create(MidgardApi::class.java)
            }
        )
    }
}

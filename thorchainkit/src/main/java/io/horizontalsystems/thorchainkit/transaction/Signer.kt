package io.horizontalsystems.thorchainkit.transaction

import fr.acinq.secp256k1.Secp256k1
import fr.acinq.secp256k1.Secp256k1Exception
import io.horizontalsystems.hdwalletkit.ECKey
import io.horizontalsystems.hdwalletkit.HDWallet
import io.horizontalsystems.hdwalletkit.Utils
import io.horizontalsystems.thorchainkit.models.Address
import io.horizontalsystems.thorchainkit.network.Network
import java.math.BigInteger

// Holds the private key in memory. Prefer an own ISigner that keeps the key out of the process
// memory between signatures.
class Signer(
    private val privateKey: BigInteger
) : ISigner {

    override val publicKey: ByteArray = ECKey(privateKey, true).pubKey

    // Signs a 32-byte digest, returns a 64-byte r||s signature (RFC6979 deterministic, low-S),
    // the format Cosmos SIGN_MODE_DIRECT expects
    override suspend fun sign(digest: ByteArray): ByteArray {
        require(digest.size == 32) { "Invalid digest size: ${digest.size}" }

        return Secp256k1.get().sign(digest, Utils.bigIntegerToBytes(privateKey, 32))
    }

    companion object {
        @Deprecated("Implement ISigner and pass it to the kit, so that the seed never reaches the kit")
        fun getInstance(seed: ByteArray, network: Network): Signer {
            return Signer(privateKey(seed, network))
        }

        fun privateKey(seed: ByteArray, network: Network): BigInteger {
            val hdWallet = HDWallet(seed, network.coinType, HDWallet.Purpose.BIP44)
            return hdWallet.privateKey(0, 0, true).privKey
        }

        fun address(privateKey: BigInteger, network: Network): Address {
            val publicKey = ECKey(privateKey, true).pubKey
            return Address.fromPublicKey(publicKey, network)
        }

        // The address of a 33-byte compressed secp256k1 public key. Bytes that are not such a key
        // have no address: nobody could spend from it.
        fun address(publicKey: ByteArray, network: Network): Address {
            require(isPublicKey(publicKey)) { "Not a compressed secp256k1 public key" }

            return Address.fromPublicKey(publicKey, network)
        }

        internal fun isPublicKey(publicKey: ByteArray): Boolean {
            if (publicKey.size != 33) return false

            return try {
                Secp256k1.get().pubkeyParse(publicKey)
                true
            } catch (_: Secp256k1Exception) {
                // not a point on the curve
                false
            }
        }
    }
}

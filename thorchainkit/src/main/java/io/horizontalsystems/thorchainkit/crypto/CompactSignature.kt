package io.horizontalsystems.thorchainkit.crypto

import fr.acinq.secp256k1.Secp256k1
import fr.acinq.secp256k1.Secp256k1Exception
import io.horizontalsystems.hdwalletkit.ECKey
import io.horizontalsystems.thorchainkit.ThorchainKit
import java.math.BigInteger

// Checks the compact secp256k1 signature an `ISigner` returns.
internal object CompactSignature {
    private const val LENGTH = 64

    // Throws unless `signature` is a 64-byte low-S signature of `digest` made by the key of `publicKey`.
    fun validate(signature: ByteArray, digest: ByteArray, publicKey: ByteArray) {
        if (signature.size != LENGTH) {
            throw ThorchainKit.SignError.InvalidSignatureLength()
        }

        val s = BigInteger(1, signature.copyOfRange(LENGTH / 2, LENGTH))
        if (s > ECKey.HALF_CURVE_ORDER || !isValid(signature, digest, publicKey)) {
            throw ThorchainKit.SignError.InvalidSignature()
        }
    }

    private fun isValid(signature: ByteArray, digest: ByteArray, publicKey: ByteArray): Boolean = try {
        Secp256k1.get().verify(signature, digest, publicKey)
    } catch (_: Secp256k1Exception) {
        // r or s is not below the curve order
        false
    }
}

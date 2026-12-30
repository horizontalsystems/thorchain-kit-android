package io.horizontalsystems.thorchainkit.transaction

/**
 * Signs THORChain and MAYAChain transactions for the kit without giving it the private key.
 *
 * The kit builds the transaction, hashes it and hands over only the digest, so an implementation
 * can keep the key in a keystore or on a hardware device.
 *
 * The kit does not trust what comes back. Before the transaction is broadcast it checks that the
 * signature is 64 bytes, has a low `s` and verifies against [publicKey] and the digest it asked to
 * sign, and throws `ThorchainKit.SignError` otherwise. An exception thrown by the signer itself,
 * `CancellationException` included, is rethrown unchanged and nothing is broadcast or recorded.
 */
interface ISigner {
    /**
     * 33-byte compressed secp256k1 public key (prefix `02` or `03`). It goes into the transaction
     * and must derive the address the kit was created with.
     */
    val publicKey: ByteArray

    /**
     * Signs a transaction digest with secp256k1 ECDSA.
     *
     * @param digest 32 bytes, the SHA-256 of the serialized `SignDoc` (`SIGN_MODE_DIRECT`). It is
     *   signed as is, without hashing it again.
     * @return 64 bytes, compact `r | s` (32 bytes each, big-endian) with `s` in the lower half of
     *   the curve order. No recovery id and no DER.
     */
    suspend fun sign(digest: ByteArray): ByteArray
}

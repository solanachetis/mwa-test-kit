package io.github.solanachetis.mwatestkit

/**
 * A well-formed transaction for tests, not signed yet, that every one of [signers] has to sign. The first one pays.
 *
 * It holds no instruction and its blockhash is made up, so no network would ever accept it. The same arguments always
 * give the same bytes. Change [number], from 0 to 255, to get different transactions.
 */
public fun sampleTransaction(vararg signers: FakeAccount, number: Int = 1): ByteArray {
    // More signers would not fit in the 1232 bytes of a transaction.
    require(signers.size in 1..12) { "A sample transaction takes 1 to 12 signers" }
    require(signers.distinctBy { it.address }.size == signers.size) { "Each signer can appear only once" }
    require(number in 0..255) { "number must be from 0 to 255" }
    val count = signers.size.toByte()
    val signatures = byteArrayOf(count) + ByteArray(signers.size * FakeAccount.SIGNATURE_SIZE)
    val accounts = byteArrayOf(count, 0, 0, count) + signers.flatMap { it.publicKey.asList() }
    val blockhash = ByteArray(32) { number.toByte() }
    return signatures + accounts + blockhash + 0
}

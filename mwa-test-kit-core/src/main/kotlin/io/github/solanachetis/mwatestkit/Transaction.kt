package io.github.solanachetis.mwatestkit

/**
 * A serialized Solana transaction, legacy or version 0. It is read to its last byte, because the network refuses a
 * transaction that is cut, too long or badly built. What it does is not checked.
 */
internal class Transaction private constructor(
    private val bytes: ByteArray,
    private val signaturesStart: Int,
    private val message: ByteArray,
    private val signers: List<ByteArray>,
) {
    fun isSignedBy(account: FakeAccount): Boolean = signers.any { it.contentEquals(account.publicKey) }

    /** A copy where each of [accounts] has signed in its own place. Other signatures are kept. */
    fun sign(accounts: List<FakeAccount>): ByteArray = bytes.copyOf().also { signed ->
        signers.forEachIndexed { i, signer ->
            accounts.find { it.publicKey.contentEquals(signer) }?.sign(message)?.copyInto(signed, signaturesStart + i * SIGNATURE)
        }
    }

    private fun signature(i: Int) = (signaturesStart + i * SIGNATURE).let { bytes.copyOfRange(it, it + SIGNATURE) }

    companion object {
        /** The most bytes a legacy or version 0 transaction may have (Solana's `PACKET_DATA_SIZE`). */
        private const val MAX_SIZE = 1232
        private const val MAX_ACCOUNTS = 256
        private const val SIGNATURE = FakeAccount.SIGNATURE_SIZE
        private const val KEY = 32

        /** The first signature, which names the transaction on the network. */
        fun idOf(signed: ByteArray): ByteArray = parse(signed)!!.signature(0)

        /** True if every signature is there and right, those of other wallets included. */
        fun isFullySigned(signed: ByteArray): Boolean = parse(signed)!!.run {
            signers.withIndex().all { (i, signer) -> isSignatureOf(signer, message, signature(i)) }
        }

        /** Null if [bytes] is not a well-formed transaction. */
        fun parse(bytes: ByteArray): Transaction? = try {
            if (bytes.size > MAX_SIZE) null else Reader(bytes).transaction()
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private class Reader(private val bytes: ByteArray) {
        private var at = 0

        private fun byte() = bytes[at++].toInt() and 0xff

        private fun take(size: Int) = bytes.copyOfRange(at, at + size).also {
            require(at + size <= bytes.size)
            at += size
        }

        /** Solana's "compact-u16": 7 bits per byte, at most 3 bytes. */
        private fun size(): Int {
            var value = 0
            for (shift in 0..14 step 7) {
                val next = byte()
                require(shift == 0 || next != 0) // the same number has a shorter form
                value = value or ((next and 0x7f) shl shift)
                if (next and 0x80 == 0) return value.also { require(it <= 0xffff) }
            }
            throw IllegalArgumentException()
        }

        private fun indexes() = take(size()).map { it.toInt() and 0xff }

        fun transaction(): Transaction {
            val signatureCount = size()
            val signaturesStart = at
            take(signatureCount * SIGNATURE)
            val messageStart = at

            val first = byte()
            val versioned = first and 0x80 != 0
            require(!versioned || first == 0x80) // only version 0 exists so far
            val signerCount = if (versioned) byte() else first
            val readOnlySigners = byte()
            val readOnlyOthers = byte()
            val keys = List(size()) { take(KEY) }
            require(signatureCount == signerCount && readOnlySigners < signerCount && signerCount + readOnlyOthers <= keys.size)
            take(KEY) // blockhash

            var highestAccount = 0
            repeat(size()) {
                require(byte() in 1..<keys.size) // the program, which cannot be the fee payer
                highestAccount = maxOf(highestAccount, indexes().maxOrNull() ?: 0)
                take(size()) // data
            }
            var accountCount = keys.size
            if (versioned) repeat(size()) {
                take(KEY) // address table
                accountCount += (indexes().size + indexes().size).also { require(it > 0) }
            }
            require(highestAccount < accountCount && accountCount <= MAX_ACCOUNTS && at == bytes.size)
            return Transaction(bytes, signaturesStart, bytes.copyOfRange(messageStart, bytes.size), keys.take(signerCount))
        }
    }
}

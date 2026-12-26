package io.github.solanachetis.mwatestkit

/** A serialized Solana transaction, read only as far as signing needs: legacy or version 0. */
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

    companion object {
        private const val SIGNATURE = FakeAccount.SIGNATURE_SIZE
        private const val KEY = 32

        /** The first signature, which names the transaction on the network. */
        fun idOf(signed: ByteArray): ByteArray = parse(signed)!!.run { bytes.copyOfRange(signaturesStart, signaturesStart + SIGNATURE) }

        /** True if a signature is still missing, so the network would refuse it. */
        fun isIncomplete(signed: ByteArray): Boolean = parse(signed)!!.run {
            signers.indices.any { i -> (0 until SIGNATURE).all { bytes[signaturesStart + i * SIGNATURE + it] == 0.toByte() } }
        }

        /** Null if [bytes] is not a transaction we can sign. */
        fun parse(bytes: ByteArray): Transaction? = try {
            var at = 0
            fun byte() = bytes[at++].toInt() and 0xff
            fun size(): Int {
                var value = 0
                for (shift in 0..14 step 7) {
                    val next = byte()
                    value = value or ((next and 0x7f) shl shift)
                    if (next and 0x80 == 0) return value
                }
                throw IndexOutOfBoundsException()
            }

            val signatureCount = size()
            val signaturesStart = at
            at += signatureCount * SIGNATURE
            val messageStart = at
            val first = byte()
            val version = if (first and 0x80 != 0) first and 0x7f else null
            val signerCount = if (version != null) byte() else first
            at += 2 // read-only counts
            val keyCount = size()
            val signers = List(signerCount) { i -> bytes.copyOfRange(at + i * KEY, at + (i + 1) * KEY) }
            // After the keys there is at least a blockhash.
            val longEnough = at + (keyCount + 1) * KEY <= bytes.size
            Transaction(bytes, signaturesStart, bytes.copyOfRange(messageStart, bytes.size), signers).takeIf {
                (version == null || version == 0) && signerCount in 1..keyCount && signatureCount == signerCount && longEnough
            }
        } catch (_: IndexOutOfBoundsException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

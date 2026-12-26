package io.github.solanachetis.mwatestkit

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.math.BigInteger

/**
 * A test account with a real Ed25519 key pair, so its signatures can really be verified.
 *
 * **Never send funds to it.** Its private key is made from a number anybody can guess.
 */
public class FakeAccount private constructor(
    private val privateKey: Ed25519PrivateKeyParameters,
    public val label: String,
) {
    private val publicKeyBytes: ByteArray = privateKey.generatePublicKey().encoded

    /** The 32-byte public key. */
    public val publicKey: ByteArray get() = publicKeyBytes.copyOf()

    /** The address as people read it, in base58. */
    public val address: String = base58(publicKeyBytes)

    internal fun sign(message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, privateKey)
        update(message, 0, message.size)
        generateSignature()
    }

    /** True if [signature] is this account's signature of exactly [message]. */
    public fun verify(message: ByteArray, signature: ByteArray): Boolean =
        signature.size == SIGNATURE_SIZE && Ed25519Signer().run {
            init(false, Ed25519PublicKeyParameters(publicKeyBytes, 0))
            update(message, 0, message.size)
            verifySignature(signature)
        }

    override fun toString(): String = "FakeAccount($label, $address)"

    public companion object {
        /** Size in bytes of an Ed25519 signature. */
        public const val SIGNATURE_SIZE: Int = 64

        /** Always the same account for the same [number], on every computer. */
        public fun numbered(number: Int, label: String = "Test account $number"): FakeAccount {
            val seed = ByteArray(32)
            for (i in 0 until 4) seed[31 - i] = (number ushr (8 * i)).toByte()
            return FakeAccount(Ed25519PrivateKeyParameters(seed, 0), label)
        }
    }
}

private const val BASE58 = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"

internal fun base58(bytes: ByteArray): String {
    val digits = StringBuilder()
    var rest = BigInteger(1, bytes)
    while (rest.signum() > 0) {
        val (quotient, digit) = rest.divideAndRemainder(BigInteger.valueOf(58))
        digits.append(BASE58[digit.toInt()])
        rest = quotient
    }
    repeat(bytes.takeWhile { it == 0.toByte() }.size) { digits.append(BASE58[0]) }
    return digits.reverse().toString()
}

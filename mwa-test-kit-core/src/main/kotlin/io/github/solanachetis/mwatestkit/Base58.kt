package io.github.solanachetis.mwatestkit

import java.math.BigInteger

/** The text form of Solana addresses. */
public object Base58 {
    private const val ALPHABET = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    private val BASE = BigInteger.valueOf(58)

    public fun encode(bytes: ByteArray): String {
        val digits = StringBuilder()
        var rest = BigInteger(1, bytes)
        while (rest.signum() > 0) {
            val (quotient, digit) = rest.divideAndRemainder(BASE)
            digits.append(ALPHABET[digit.toInt()])
            rest = quotient
        }
        repeat(bytes.takeWhile { it == 0.toByte() }.size) { digits.append(ALPHABET[0]) }
        return digits.reverse().toString()
    }

    /** @throws IllegalArgumentException if [text] is not base58. */
    public fun decode(text: String): ByteArray {
        val number = text.foldIndexed(BigInteger.ZERO) { i, sum, letter ->
            val digit = ALPHABET.indexOf(letter)
            require(digit >= 0) { "Character '$letter' at [$i] is not a valid base58 character" }
            sum * BASE + BigInteger.valueOf(digit.toLong())
        }
        val zeros = ByteArray(text.takeWhile { it == ALPHABET[0] }.length)
        return zeros + number.toByteArray().dropWhile { it == 0.toByte() }
    }
}

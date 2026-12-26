package io.github.solanachetis.mwatestkit

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FakeWalletTest {
    private val alice = FakeAccount.numbered(1)
    private val bob = FakeAccount.numbered(2)
    private val hello = "Bonjour Seeker".encodeToByteArray()

    @Test
    fun `signs the message for real, in the format of the specification`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        val signed = session.sign(listOf(alice), hello).signedPayloads().single()
        assertContentEquals(hello, signed.copyOf(hello.size))
        assertTrue(javaVerifies(alice, hello, signed.copyOfRange(hello.size, signed.size)))
    }

    @Test
    fun `can reply with the signature alone, as seen on a real Seeker`() {
        val wallet = FakeWallet(listOf(alice)).apply { signedMessageFormat = SignedMessageFormat.SIGNATURES_ONLY }
        val session = wallet.newSession().apply { authorize() }
        val signed = session.sign(listOf(alice), hello).signedPayloads().single()
        assertEquals(64, signed.size)
        assertTrue(javaVerifies(alice, hello, signed))
    }

    @Test
    fun `appends one signature per address, in the order asked`() {
        val session = FakeWallet(listOf(alice, bob)).newSession().apply { authorize() }
        val signed = session.sign(listOf(bob, alice), hello).signedPayloads().single()
        assertEquals(hello.size + 128, signed.size)
        assertTrue(javaVerifies(bob, hello, signed.copyOfRange(hello.size, hello.size + 64)))
        assertTrue(javaVerifies(alice, hello, signed.copyOfRange(hello.size + 64, signed.size)))
    }

    @Test
    fun `an altered message or signature does not verify`() {
        val signature = alice.sign(hello)
        assertTrue(alice.verify(hello, signature))
        assertFalse(alice.verify(hello + 1, signature))
        assertFalse(bob.verify(hello, signature))
        assertFalse(alice.verify(hello, signature.copyOf().also { it[0] = (it[0] + 1).toByte() }))
        assertFalse(alice.verify(hello, ByteArray(0)))
    }

    @Test
    fun `an account number always gives the same account`() {
        assertEquals(alice.address, FakeAccount.numbered(1).address)
        assertNotEquals(alice.address, bob.address)
        // The System Program address, then a known base58 pair.
        assertEquals("1".repeat(32), base58(ByteArray(32)))
        assertEquals("2g", base58(byteArrayOf(0x61)))
    }

    @Test
    fun `refuses to sign before authorize, and in a new session`() {
        val wallet = FakeWallet(listOf(alice))
        assertEquals(-1, wallet.newSession().sign(listOf(alice), hello).errorCode())
        wallet.newSession().authorize()
        assertEquals(-1, wallet.newSession().sign(listOf(alice), hello).errorCode())
    }

    @Test
    fun `the user can decline, then accept`() {
        val wallet = FakeWallet(listOf(alice))
        val session = wallet.newSession()
        wallet.willAnswer(Answer.DECLINE, Answer.APPROVE, Answer.DECLINE)
        assertEquals(-1, session.call("authorize", "{}").errorCode())
        session.authorize()
        assertEquals(-3, session.sign(listOf(alice), hello).errorCode())
        assertEquals(1, session.sign(listOf(alice), hello).signedPayloads().size)
        assertEquals(listOf(-1, null, -3, null), wallet.calls.map { it.errorCode })
    }

    @Test
    fun `a silent wallet returns nothing, and it is recorded`() {
        val wallet = FakeWallet().apply { willAnswer(Answer.NO_REPLY) }
        assertNull(wallet.newSession().handle("""{"jsonrpc":"2.0","id":1,"method":"authorize","params":{}}"""))
        assertFalse(wallet.calls.single().replied)
    }

    @Test
    fun `a known token reconnects without asking the user`() {
        val wallet = FakeWallet(listOf(alice))
        val token = wallet.newSession().authorize()
        wallet.willAnswer(Answer.DECLINE)
        for (method in listOf("authorize", "reauthorize")) {
            val session = wallet.newSession()
            val reply = session.call(method, """{"auth_token":"$token","chain":"solana:mainnet"}""")
            assertEquals(token, reply.result()["auth_token"]!!.jsonPrimitive.content)
        }
        // The planned refusal is still waiting for a request that needs the user.
        assertEquals(-1, wallet.newSession().call("authorize", "{}").errorCode())
    }

    @Test
    fun `a token for another chain asks the user again and gives a new token`() {
        val wallet = FakeWallet()
        val token = wallet.newSession().authorize()
        val devnet = """{"auth_token":"$token","chain":"solana:devnet"}"""
        assertNotEquals(token, wallet.newSession().call("authorize", devnet).result()["auth_token"]!!.jsonPrimitive.content)
        wallet.willAnswer(Answer.DECLINE)
        assertEquals(-1, wallet.newSession().call("authorize", devnet).errorCode())
    }

    @Test
    fun `an expired or removed token no longer works`() {
        val wallet = FakeWallet(listOf(alice))
        val expired = wallet.newSession()
        val first = expired.authorize()
        wallet.expireAuthorizations()
        assertEquals(-1, expired.sign(listOf(alice), hello).errorCode())
        assertEquals(-1, wallet.newSession().call("authorize", """{"auth_token":"$first"}""").errorCode())

        val removed = wallet.newSession()
        val second = removed.authorize()
        removed.call("deauthorize", """{"auth_token":"$second"}""").result()
        assertEquals(-1, removed.sign(listOf(alice), hello).errorCode())
    }

    @Test
    fun `a failed authorize removes the access the session had`() {
        val wallet = FakeWallet(listOf(alice))
        val session = wallet.newSession().apply { authorize() }
        wallet.willAnswer(Answer.DECLINE)
        session.call("authorize", "{}")
        assertEquals(-1, session.sign(listOf(alice), hello).errorCode())
    }

    @Test
    fun `records the chain in its full form and the messages`() {
        val wallet = FakeWallet(listOf(alice))
        val session = wallet.newSession()
        session.call("authorize", """{"cluster":"devnet"}""").result()
        session.sign(listOf(alice), hello)
        assertEquals("solana:devnet", wallet.calls[0].chain)
        assertContentEquals(hello, wallet.calls[1].messages.single())
    }

    @Test
    fun `refuses an unknown chain, address, or too many messages`() {
        val wallet = FakeWallet(listOf(alice), chains = setOf("solana:devnet"), maxMessagesPerRequest = 1)
        val session = wallet.newSession()
        assertEquals(-7, session.call("authorize", "{}").errorCode())
        session.call("authorize", """{"chain":"solana:devnet"}""").result()
        assertEquals(-32602, session.sign(listOf(bob), hello).errorCode())
        assertEquals(-6, session.sign(listOf(alice), hello, hello).errorCode())
    }

    @Test
    fun `badly formed requests get an error, never a crash`() {
        val session = FakeWallet().newSession().apply { authorize() }
        fun code(text: String) = parseJson(session.handle(text)!!).jsonObject.errorCode()
        assertEquals(-32700, code("{oops"))
        for (bad in listOf("[]", "{}", "1", """{"id":1,"method":5}""", """{"method":"authorize"}""")) {
            assertEquals(-32600, code(bad), bad)
        }
        assertEquals(-32601, session.call("sign_transactions", "{}").errorCode())
        assertEquals(-32602, code("""{"id":1,"method":"authorize","params":[]}"""))
        assertEquals(-32602, code("""{"id":1,"method":"sign_messages","params":[]}"""))
        for (bad in listOf(
            "{}",
            """{"addresses":[],"payloads":[]}""",
            """{"addresses":["AA=="],"payloads":"AA=="}""",
            """{"addresses":[1],"payloads":["AA=="]}""",
            """{"addresses":["%"],"payloads":["AA=="]}""",
        )) assertEquals(-32602, session.call("sign_messages", bad).errorCode(), bad)
        assertEquals(-32602, session.call("authorize", """{"chain":3}""").errorCode())
        assertEquals(-32602, session.call("deauthorize", "{}").errorCode())
    }

    private fun FakeWallet.Session.call(method: String, params: String): JsonObject =
        parseJson(handle("""{"jsonrpc":"2.0","id":7,"method":"$method","params":$params}""")!!).jsonObject
            .also { assertEquals(7, it["id"]!!.jsonPrimitive.int) }

    private fun FakeWallet.Session.authorize(): String =
        call("authorize", "{}").result()["auth_token"]!!.jsonPrimitive.content

    private fun FakeWallet.Session.sign(signers: List<FakeAccount>, vararg messages: ByteArray): JsonObject {
        fun list(items: List<ByteArray>) = items.joinToString(",", "[", "]") { "\"${Base64.getEncoder().encodeToString(it)}\"" }
        return call("sign_messages", """{"addresses":${list(signers.map { it.publicKey })},"payloads":${list(messages.toList())}}""")
    }

    private fun JsonObject.result(): JsonObject = this["result"]!!.jsonObject
    private fun JsonObject.errorCode(): Int = this["error"]!!.jsonObject["code"]!!.jsonPrimitive.int
    private fun JsonObject.signedPayloads(): List<ByteArray> =
        result()["signed_payloads"]!!.jsonArray.map { Base64.getDecoder().decode(it.jsonPrimitive.content) }

    /** Checks with the JDK, so that our own cryptography library is not its own judge. */
    private fun javaVerifies(account: FakeAccount, message: ByteArray, signature: ByteArray): Boolean {
        val header = BigInteger("302a300506032b6570032100", 16).toByteArray()
        val key = KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(header + account.publicKey))
        return Signature.getInstance("Ed25519").run { initVerify(key); update(message); verify(signature) }
    }
}

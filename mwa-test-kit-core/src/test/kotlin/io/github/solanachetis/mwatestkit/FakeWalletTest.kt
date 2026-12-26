package io.github.solanachetis.mwatestkit

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.Message
import com.solana.transaction.Transaction
import com.solana.transaction.TransactionInstruction
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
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
import kotlin.test.assertFailsWith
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
        assertEquals("1".repeat(32), Base58.encode(ByteArray(32)))
        assertEquals("2g", Base58.encode(byteArrayOf(0x61)))
        for (bytes in listOf(ByteArray(0), ByteArray(3), byteArrayOf(0, 0, -1, 5), alice.publicKey)) {
            assertContentEquals(bytes, Base58.decode(Base58.encode(bytes)))
        }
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
        wallet.willAnswer(Answer.Decline, Answer.Approve, Answer.Decline)
        assertEquals(-1, session.call("authorize", "{}").errorCode())
        session.authorize()
        assertEquals(-3, session.sign(listOf(alice), hello).errorCode())
        assertEquals(1, session.sign(listOf(alice), hello).signedPayloads().size)
        assertEquals(listOf(-1, null, -3, null), wallet.calls.map { it.errorCode })
    }

    @Test
    fun `a silent wallet returns nothing, and it is recorded`() {
        val wallet = FakeWallet().apply { willAnswer(Answer.NoReply) }
        assertNull(wallet.newSession().handle("""{"jsonrpc":"2.0","id":1,"method":"authorize","params":{}}"""))
        assertFalse(wallet.calls.single().replied)
    }

    @Test
    fun `a known token reconnects without asking the user`() {
        val wallet = FakeWallet(listOf(alice))
        val token = wallet.newSession().authorize()
        wallet.willAnswer(Answer.Decline)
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
        wallet.willAnswer(Answer.Decline)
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
        wallet.willAnswer(Answer.Decline)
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
        assertContentEquals(hello, wallet.calls[1].payloads.single())
        assertEquals(listOf(alice.address), wallet.calls[1].addresses)
    }

    @Test
    fun `refuses an unknown chain, address, or too many messages`() {
        val wallet = FakeWallet(listOf(alice), chains = setOf("solana:devnet")).apply { maxMessagesPerRequest = 1 }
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
        assertEquals(-32601, session.call("clone_authorization", "{}").errorCode())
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
        for (bad in listOf(
            """{"identity":5}""",
            """{"identity":{"uri":"example.com"}}""",
            """{"identity":{"uri":"mailto:a:/b"}}""",
            """{"identity":{"icon":"https://example.com/i.png"}}""",
            """{"identity":{"name":""}}""",
            """{"features":3}""",
            """{"addresses":"x"}""",
        )) assertEquals(-32602, session.call("authorize", bad).errorCode(), bad)
        for (depth in listOf(101, 1_500, 2_000, 100_000)) {
            assertEquals(-32700, code("[".repeat(depth)))
            assertEquals(-32700, code("""{"id":1,"method":"authorize","params":{"x":${"[".repeat(depth) + "]".repeat(depth)}}}"""))
        }
        assertNull(parseJson(session.handle("""{"id":1,"method":"authorize","params":{"x":"\"${"[".repeat(200)}"}}""")!!).jsonObject["error"])
    }

    @Test
    fun `signs a real transaction in the place of the account`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        val unsigned = transaction(alice, bob)
        val signed = session.signTransactions("sign_transactions", unsigned).signedPayloads().single()
        val message = unsigned.copyOfRange(1 + 128, unsigned.size)
        assertEquals(2, signed[0])
        assertTrue(javaVerifies(alice, message, signed.copyOfRange(1, 65)))
        assertContentEquals(ByteArray(64), signed.copyOfRange(65, 129), "bob still has to sign")
        assertContentEquals(message, signed.copyOfRange(129, signed.size))
    }

    @Test
    fun `signs a version 0 transaction`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        val legacy = transaction(alice)
        // Version 0 is the same message with a version in front and a list of address tables, here empty, at the end.
        val unsigned = legacy.copyOf(65) + 0x80.toByte() + legacy.copyOfRange(65, legacy.size) + 0
        val signed = session.signTransactions("sign_transactions", unsigned).signedPayloads().single()
        assertTrue(javaVerifies(alice, unsigned.copyOfRange(65, unsigned.size), signed.copyOfRange(1, 65)))
    }

    @Test
    fun `pretends to send and returns the first signature`() {
        val wallet = FakeWallet(listOf(alice, bob))
        val session = wallet.newSession().apply { authorize() }
        val unsigned = transaction(alice, bob)
        val id = session.signTransactions("sign_and_send_transactions", unsigned).result()["signatures"]!!.jsonArray.single()
        val signature = Base64.getDecoder().decode(id.jsonPrimitive.content)
        assertTrue(javaVerifies(alice, unsigned.copyOfRange(129, unsigned.size), signature))
        assertContentEquals(unsigned, wallet.calls.last().payloads.single())
    }

    @Test
    fun `refuses transactions it cannot sign, and says which`() {
        val wallet = FakeWallet(listOf(alice)).apply { maxTransactionsPerRequest = 3 }
        val session = wallet.newSession()
        val good = transaction(alice)
        assertEquals(-1, session.signTransactions("sign_transactions", good).errorCode())
        session.authorize()
        fun valid(method: String, vararg payloads: ByteArray): List<String> {
            val error = session.signTransactions(method, *payloads)
            assertEquals(-2, error.errorCode())
            return error["error"]!!.jsonObject["data"]!!.jsonObject["valid"]!!.jsonArray.map { it.jsonPrimitive.content }
        }
        assertEquals(listOf("true", "false", "false"), valid("sign_transactions", good, transaction(bob), byteArrayOf(40, 50, 60, 70)))
        // Every cut transaction, and a version that does not exist.
        for (length in 1..<good.size) assertEquals(listOf("false"), valid("sign_transactions", good.copyOf(length)), "$length")
        assertEquals(listOf("false"), valid("sign_transactions", good.copyOf(65) + 0x81.toByte() + good.copyOfRange(65, good.size) + 0))
        // Sending needs every signature, signing does not.
        assertEquals(listOf("false"), valid("sign_and_send_transactions", transaction(alice, bob)))
        assertEquals(-6, session.signTransactions("sign_transactions", good, good, good, good).errorCode())
        wallet.willAnswer(Answer.Decline)
        assertEquals(-3, session.signTransactions("sign_transactions", good).errorCode())
    }

    @Test
    fun `signs in with a real signature`() {
        val wallet = FakeWallet(listOf(alice, bob))
        val params = """{"sign_in_payload":{"domain":"example.com","address":"${bob.address}","statement":"Bonjour","nonce":"12345678"}}"""
        val proof = wallet.newSession().call("authorize", params).result()["sign_in_result"]!!.jsonObject
        fun bytes(key: String) = Base64.getDecoder().decode(proof[key]!!.jsonPrimitive.content)
        assertEquals(
            "example.com wants you to sign in with your Solana account:\n${bob.address}\n\nBonjour\n\nNonce: 12345678",
            bytes("signed_message").decodeToString(),
        )
        assertTrue(javaVerifies(bob, bytes("signed_message"), bytes("signature")))
    }

    @Test
    fun `a sign-in always asks the user, even with a known token`() {
        val wallet = FakeWallet().apply { willAnswer(Answer.Decline) }
        val token = wallet.approveBeforehand()
        val params = """{"auth_token":"$token","sign_in_payload":{"domain":"example.com"}}"""
        assertEquals(-1, wallet.newSession().call("authorize", params).errorCode())
        assertEquals(token, wallet.newSession().call("authorize", params).result()["auth_token"]!!.jsonPrimitive.content)
    }

    @Test
    fun `badly formed sign-ins get an error, and an old wallet ignores them`() {
        for (bad in listOf("1", "{}", """{"domain":1}""", """{"domain":"a","address":"0OIl"}""", """{"domain":"a","nonce":"a-b"}""", """{"domain":"a","notBefore":"26/12/2026"}""", """{"domain":"a","resources":[1]}""")) {
            assertEquals(-32602, FakeWallet(listOf(alice)).newSession().call("authorize", """{"sign_in_payload":$bad}""").errorCode(), bad)
        }
        val old = FakeWallet().apply { supportsSignIn = false }.newSession().call("authorize", """{"sign_in_payload":{"domain":"a"}}""")
        assertNull(old.result()["sign_in_result"])
    }

    @Test
    fun `sends only what the network could accept`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        fun code(bytes: ByteArray) =
            session.signTransactions("sign_and_send_transactions", bytes)["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int
        val good = transaction(alice)
        assertNull(code(good))
        assertEquals(-2, code(good + 0), "one byte too many")
        // 1 232 bytes is the limit. A long instruction takes one more byte to write its length.
        val largest = 1232 - good.size
        assertEquals(1232, transaction(alice, size = largest).size)
        assertNull(code(transaction(alice, size = largest)))
        assertEquals(-2, code(transaction(alice, size = largest + 1)))
        // The other signer has signed, then the app changed the transaction.
        val both = transaction(alice, bob)
        val message = both.copyOfRange(129, both.size)
        bob.sign(message).copyInto(both, 65)
        assertNull(code(both))
        assertEquals(-2, code(both.copyOf().also { it[it.lastIndex]++ }))
        assertEquals(-2, code(both.copyOf().also { it.fill(1, 65, 129) }))
        // An address that is not a public key: nobody can sign for it.
        assertEquals(-2, code(both.copyOf().also { it.fill(-1, 129 + 4 + 32, 129 + 4 + 64) }))
        // The number of signatures, 1, written in two bytes instead of one.
        assertEquals(-2, code(byteArrayOf(0x81.toByte(), 0) + good.copyOfRange(1, good.size)))
    }

    @Test
    fun `refuses transactions whose accounts do not add up`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        val good = transaction(alice)
        fun refused(at: Int, value: Int) =
            assertEquals(-2, session.signTransactions("sign_transactions", good.copyOf().also { it[at] = value.toByte() }).errorCode(), "$at")
        refused(65, 2) // two signers for one signature
        refused(66, 1) // the fee payer cannot be read-only
        refused(67, 2) // more read-only accounts than accounts
        val program = 65 + 4 + 2 * 32 + 32 + 1
        assertEquals(1, good[program])
        refused(program, 0) // the fee payer is not a program
        refused(program, 2)
        refused(program + 2, 2) // an account that is not in the list
    }

    @Test
    fun `reads address tables`() {
        val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
        val legacy = transaction(alice)
        fun code(tables: ByteArray, account: Int): Int? {
            val bytes = legacy.copyOf(65) + 0x80.toByte() + legacy.copyOfRange(65, legacy.size) + tables
            bytes[65 + 1 + 4 + 2 * 32 + 32 + 1 + 2] = account.toByte()
            return session.signTransactions("sign_transactions", bytes)["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int
        }
        val table = byteArrayOf(1) + ByteArray(32) { 9 } + byteArrayOf(1, 0, 1, 4)
        assertNull(code(table, account = 3))
        assertEquals(-2, code(table, account = 4))
        assertEquals(-2, code(table.copyOf(table.size - 1), account = 3))
        // 256 accounts at most, 2 of them in the transaction itself.
        fun big(count: Int) = byteArrayOf(1) + ByteArray(32) { 9 } + byteArrayOf((count or 0x80).toByte(), 1) + ByteArray(count) + 0
        assertNull(code(big(254), account = 0))
        assertEquals(-2, code(big(255), account = 0))
        assertEquals(-2, code(byteArrayOf(1) + ByteArray(32) + byteArrayOf(0, 0), account = 0), "an empty table")
    }

    @Test
    fun `can sign without sending, in full or in part`() {
        val wallet = FakeWallet(listOf(alice))
        val session = wallet.newSession().apply { authorize() }
        wallet.willAnswer(Answer.NotSent(sent = 1), Answer.NotSent())
        fun signatures(): List<String?> {
            val error = session.signTransactions("sign_and_send_transactions", transaction(alice), transaction(alice, size = 2))
            assertEquals(-4, error.errorCode())
            return error["error"]!!.jsonObject["data"]!!.jsonObject["signatures"]!!.jsonArray.map { it.jsonPrimitive.contentOrNull }
        }
        val id = Base64.getEncoder().encodeToString(alice.sign(transaction(alice).let { it.copyOfRange(65, it.size) }))
        assertEquals(listOf(id, null), signatures())
        assertEquals(listOf<String?>(null, null), signatures())
        // Signing alone sends nothing: this answer is a mistake in the test, and it says so.
        wallet.willAnswer(Answer.NotSent())
        assertFailsWith<IllegalStateException> { session.sign(listOf(alice), hello) }
        wallet.willAnswer(Answer.NotSent(sent = 1))
        assertFailsWith<IllegalStateException> { session.signTransactions("sign_and_send_transactions", transaction(alice)) }
    }

    @Test
    fun `renews its tokens when asked`() {
        val wallet = FakeWallet(listOf(alice))
        val first = wallet.newSession().authorize()
        wallet.renewTokens()
        val session = wallet.newSession()
        val params = """{"auth_token":"$first","chain":"solana:mainnet"}"""
        val second = session.call("authorize", params).result()["auth_token"]!!.jsonPrimitive.content
        assertNotEquals(first, second)
        assertEquals(1, session.sign(listOf(alice), hello).signedPayloads().size)
        assertEquals(-1, wallet.newSession().call("authorize", params).errorCode())
        assertEquals(second, wallet.newSession().call("reauthorize", """{"auth_token":"$second"}""").result()["auth_token"]!!.jsonPrimitive.content)
    }

    @Test
    fun `a token of another wallet does not work`() {
        val token = FakeWallet().approveBeforehand()
        val other = FakeWallet().apply { approveBeforehand() }
        assertEquals(-1, other.newSession().call("authorize", """{"auth_token":"$token"}""").errorCode())
    }

    @Test
    fun `a refused or badly formed reauthorize removes the access the session had`() {
        for (params in listOf("{}", """{"auth_token":"unknown"}""")) {
            val session = FakeWallet(listOf(alice)).newSession().apply { authorize() }
            session.call("reauthorize", params).errorCode()
            assertEquals(-1, session.sign(listOf(alice), hello).errorCode(), params)
        }
    }

    @Test
    fun `the user can close the wallet, and a planned answer never gets lost`() {
        val wallet = FakeWallet(listOf(alice))
        val session = wallet.newSession().apply { authorize() }
        wallet.willAnswer(Answer.CloseWallet, Answer.Decline)
        assertNull(session.handle("""{"id":1,"method":"sign_messages","params":{"addresses":["${base64(alice.publicKey)}"],"payloads":["AA=="]}}"""))
        assertTrue(session.isClosed)
        assertNull(session.handle("""{"id":2,"method":"get_capabilities"}"""))
        assertEquals(listOf<Answer>(Answer.Decline), wallet.pendingAnswers)
        assertFalse(wallet.newSession().isClosed)
    }

    @Test
    fun `gives its limits`() {
        val wallet = FakeWallet().apply { maxMessagesPerRequest = 2; maxTransactionsPerRequest = 3 }
        val limits = wallet.newSession().call("get_capabilities", "{}").result()
        assertEquals(2, limits["max_messages_per_request"]!!.jsonPrimitive.int)
        assertEquals(3, limits["max_transactions_per_request"]!!.jsonPrimitive.int)
    }

    @Test
    fun `signs in with another account or a default domain, as the specification allows`() {
        fun message(identity: String, payload: String): String {
            val reply = FakeWallet(listOf(alice)).newSession().call("authorize", """{"identity":$identity,"sign_in_payload":$payload}""")
            return Base64.getDecoder().decode(reply.result()["sign_in_result"]!!.jsonObject["signed_message"]!!.jsonPrimitive.content).decodeToString()
        }
        val asked = """{"domain":"example.com","address":"${bob.address}"}"""
        assertEquals("example.com wants you to sign in with your Solana account:\n${alice.address}", message("{}", asked))
        assertTrue(message("""{"uri":"https://my_app.example.com:80/x"}""", "{}").startsWith("my_app.example.com wants"))
        assertTrue(message("""{"name":"My app"}""", "{}").startsWith("My app wants"))
    }

    @Test
    fun `can be used from several threads`() {
        val wallet = FakeWallet(listOf(alice))
        val threads = List(8) {
            Thread { repeat(50) { wallet.newSession().apply { authorize() }.sign(listOf(alice), hello).signedPayloads() } }.apply { start() }
        }
        threads.forEach { it.join() }
        assertEquals(8 * 50 * 2, wallet.calls.size)
        assertTrue(wallet.calls.all { it.errorCode == null })
    }

    @Test
    fun `sample transactions are real ones, for one or many signers`() {
        val accounts = List(12) { FakeAccount.numbered(it + 1) }
        val wallet = FakeWallet(accounts)
        val session = wallet.newSession().apply { authorize() }
        for (count in 1..12) {
            val signers = accounts.take(count)
            val sample = sampleTransaction(*signers.toTypedArray())
            // Solana Mobile's own library reads it, and writes the same bytes.
            val read = Transaction.from(sample)
            assertContentEquals(sample, read.serialize())
            assertEquals(signers.map { it.address }, read.message.accounts.map { it.base58() })
            val message = sample.copyOfRange(1 + 64 * count, sample.size)
            val signed = session.signTransactions("sign_transactions", sample).signedPayloads().single()
            signers.forEachIndexed { i, signer ->
                assertTrue(javaVerifies(signer, message, signed.copyOfRange(1 + 64 * i, 65 + 64 * i)), "$i of $count")
            }
            session.signTransactions("sign_and_send_transactions", sample).result()
        }
    }

    @Test
    fun `sample transactions stay the same, and differ by their number`() {
        assertContentEquals(sampleTransaction(alice), sampleTransaction(alice, number = 1))
        assertEquals(256, (0..255).map { sampleTransaction(alice, number = it).toList() }.distinct().size)
        for (bad in listOf<() -> Unit>(
            { sampleTransaction() },
            { sampleTransaction(alice, alice) },
            { sampleTransaction(*Array(13) { FakeAccount.numbered(it + 1) }) },
            { sampleTransaction(alice, number = 256) },
        )) assertFailsWith<IllegalArgumentException> { bad() }
    }

    private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private fun transaction(vararg signers: FakeAccount, size: Int = 1): ByteArray {
        val program = SolanaPublicKey(ByteArray(32) { 7 })
        val metas = signers.map { AccountMeta(SolanaPublicKey(it.publicKey), true, true) }
        val message = Message.Builder()
            .addInstruction(TransactionInstruction(program, metas, ByteArray(size) { 1 }))
            .setRecentBlockhash(Base58.encode(ByteArray(32) { 5 }))
            .build()
        return Transaction(message).serialize()
    }

    private fun FakeWallet.Session.signTransactions(method: String, vararg transactions: ByteArray): JsonObject =
        call(method, transactions.joinToString(",", """{"payloads":[""", "]}") { "\"${Base64.getEncoder().encodeToString(it)}\"" })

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

package io.github.solanachetis.mwatestkit

import android.net.Uri
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient
import com.solana.mobilewalletadapter.common.ProtocolContract
import com.solana.mobilewalletadapter.common.signin.SignInWithSolana
import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.Message
import com.solana.transaction.Transaction
import com.solana.transaction.TransactionInstruction
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Solana Mobile's own Android client, unchanged, talks to [FakeWallet]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class OfficialClientTest {
    private val alice = FakeAccount.numbered(1)
    private val bob = FakeAccount.numbered(2)
    private val wallet = FakeWallet(listOf(alice, bob)).apply { maxMessagesPerRequest = 5 }
    private val messages = arrayOf("un".encodeToByteArray(), "deux".encodeToByteArray())

    private val replies = Executors.newSingleThreadExecutor()

    @AfterTest
    fun stopReplies() {
        replies.shutdownNow()
    }

    private fun connect(timeoutMs: Int = 5_000): MobileWalletAdapterClient {
        val client = MobileWalletAdapterClient(timeoutMs)
        val session = wallet.newSession()
        client.receiverConnected { request ->
            // The client only expects a reply once its send has returned, as over a network: answer from another thread.
            replies.execute {
                session.handle(request.decodeToString())?.let { client.receiverMessageReceived(it.encodeToByteArray()) }
            }
        }
        return client
    }

    private fun MobileWalletAdapterClient.authorizeOnDevnet() =
        authorize(Uri.parse("https://example.com"), Uri.parse("icon.png"), "Test app", ProtocolContract.CHAIN_SOLANA_DEVNET, null, null, null, null)
            .get(5, TimeUnit.SECONDS)

    @Test
    fun `connects and reads the accounts`() {
        val result = connect().authorizeOnDevnet()
        assertEquals(listOf(alice.label, bob.label), result.accounts.map { it.accountLabel })
        assertContentEquals(alice.publicKey, result.accounts[0].publicKey)
        assertEquals("solana:devnet", wallet.calls.single().chain)
    }

    @Test
    fun `reads valid signatures in both formats`() {
        for (format in SignedMessageFormat.entries) {
            wallet.signedMessageFormat = format
            val client = connect().apply { authorizeOnDevnet() }
            val signed = client.signMessagesDetached(messages, arrayOf(bob.publicKey, alice.publicKey)).get(5, TimeUnit.SECONDS).messages
            assertEquals(2, signed.size)
            signed.forEachIndexed { i, item ->
                assertContentEquals(messages[i], item.message, "$format")
                assertTrue(bob.verify(messages[i], item.signatures[0]), "$format")
                assertTrue(alice.verify(messages[i], item.signatures[1]), "$format")
            }
        }
    }

    @Test
    fun `reads the wallet limits`() {
        assertEquals(5, connect().getCapabilities().get(5, TimeUnit.SECONDS).maxMessagesPerSigningRequest)
    }

    @Test
    fun `reads signed and sent transactions, and invalid ones`() {
        val client = connect().apply { authorizeOnDevnet() }
        val message = Message.Builder()
            .addInstruction(TransactionInstruction(SolanaPublicKey(ByteArray(32) { 7 }), listOf(AccountMeta(SolanaPublicKey(alice.publicKey), true, true)), byteArrayOf(1)))
            .setRecentBlockhash(Base58.encode(ByteArray(32) { 5 }))
            .build()
        val unsigned = Transaction(message).serialize()
        @Suppress("DEPRECATION")
        val signed = client.signTransactions(arrayOf(unsigned)).get(5, TimeUnit.SECONDS).signedPayloads.single()
        val signature = Transaction.from(signed).signatures.single()
        assertTrue(alice.verify(message.serialize(), signature))
        val sent = client.signAndSendTransactions(arrayOf(unsigned), null, null, null, null, null).get(5, TimeUnit.SECONDS)
        assertContentEquals(signature, sent.signatures.single())
        val failure = assertFailsWith<ExecutionException> {
            client.signAndSendTransactions(arrayOf(unsigned, byteArrayOf(1)), null, null, null, null, null).get(5, TimeUnit.SECONDS)
        }
        assertContentEquals(booleanArrayOf(true, false), assertIs<MobileWalletAdapterClient.InvalidPayloadsException>(failure.cause).validPayloads)
    }

    @Test
    fun `writes the same sign-in text as the official library`() {
        val date = "2026-12-26T10:00:00Z"
        val full = SignInWithSolana.Payload(
            "example.com", bob.publicKey, "Bonjour", Uri.parse("https://example.com/login"), "1", "solana:devnet", "12345678",
            date, date, date, "id-1", arrayOf(Uri.parse("https://example.com/a"), Uri.parse("https://example.com/b")),
        )
        val withoutStatement = SignInWithSolana.Payload("example.com", bob.publicKey, null, null, "1", null, null, null, null, null, null, null)
        val shortest = SignInWithSolana.Payload("example.com", bob.publicKey, null, null, null, null, null, null, null, null, null, null)
        val statementOnly = SignInWithSolana.Payload("example.com", bob.publicKey, "Bonjour", null, null, null, null, null, null, null, null, null)
        for (payload in listOf(full, withoutStatement, shortest, statementOnly)) {
            val proof = connect().authorize(null, null, "Test app", ProtocolContract.CHAIN_SOLANA_DEVNET, null, null, null, payload)
                .get(5, TimeUnit.SECONDS).signInResult!!
            assertEquals(payload.prepareMessage(bob.publicKey), proof.signedMessage.decodeToString())
            assertTrue(bob.verify(proof.signedMessage, proof.signature))
        }
    }

    @Test
    fun `sees a refusal as an MWA error`() {
        val client = connect().apply { authorizeOnDevnet() }
        wallet.willAnswer(Answer.Decline)
        val failure = assertFailsWith<ExecutionException> {
            client.signMessagesDetached(messages, arrayOf(alice.publicKey)).get(5, TimeUnit.SECONDS)
        }
        assertEquals(ProtocolContract.ERROR_NOT_SIGNED, assertIs<JsonRpc20Client.JsonRpc20RemoteException>(failure.cause).code)
    }

    @Test
    fun `reports a timeout when the wallet stays silent`() {
        wallet.willAnswer(Answer.NoReply)
        val pending = connect(timeoutMs = 300)
            .authorize(null, null, "Test app", ProtocolContract.CHAIN_SOLANA_DEVNET, null, null, null, null)
        val failure = assertFailsWith<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
        assertIs<TimeoutException>(failure.cause)
    }
}

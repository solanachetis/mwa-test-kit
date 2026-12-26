package io.github.solanachetis.mwatestkit

import android.net.Uri
import com.solana.mobilewalletadapter.clientlib.protocol.JsonRpc20Client
import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient
import com.solana.mobilewalletadapter.common.ProtocolContract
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
    private val wallet = FakeWallet(listOf(alice, bob), maxMessagesPerRequest = 5)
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
    fun `sees a refusal as an MWA error`() {
        val client = connect().apply { authorizeOnDevnet() }
        wallet.willAnswer(Answer.DECLINE)
        val failure = assertFailsWith<ExecutionException> {
            client.signMessagesDetached(messages, arrayOf(alice.publicKey)).get(5, TimeUnit.SECONDS)
        }
        assertEquals(ProtocolContract.ERROR_NOT_SIGNED, assertIs<JsonRpc20Client.JsonRpc20RemoteException>(failure.cause).code)
    }

    @Test
    fun `reports a timeout when the wallet stays silent`() {
        wallet.willAnswer(Answer.NO_REPLY)
        val pending = connect(timeoutMs = 300)
            .authorize(null, null, "Test app", ProtocolContract.CHAIN_SOLANA_DEVNET, null, null, null, null)
        val failure = assertFailsWith<ExecutionException> { pending.get(5, TimeUnit.SECONDS) }
        assertIs<TimeoutException>(failure.cause)
    }
}

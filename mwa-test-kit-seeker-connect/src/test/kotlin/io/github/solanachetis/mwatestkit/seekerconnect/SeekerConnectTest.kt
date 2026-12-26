package io.github.solanachetis.mwatestkit.seekerconnect

import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.Message
import com.solana.transaction.Transaction
import com.solana.transaction.TransactionInstruction
import com.solanamobile.seekerconnect.DappIdentity
import com.solanamobile.seekerconnect.SeekerConnect
import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerConnectException
import com.solanamobile.seekerconnect.SeekerConnectException.Code
import com.solanamobile.seekerconnect.SeekerSignAndSendOptions
import com.solanamobile.seekerconnect.SeekerSignInPayload
import com.solanamobile.seekerconnect.SeekerWallet
import io.github.solanachetis.mwatestkit.Answer
import io.github.solanachetis.mwatestkit.Base58
import io.github.solanachetis.mwatestkit.FakeAccount
import io.github.solanachetis.mwatestkit.FakeWallet
import io.github.solanachetis.mwatestkit.SignedMessageFormat
import io.github.solanachetis.mwatestkit.sampleTransaction
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An app's own tests would look like this: the real `SeekerConnect` class, with our link. */
class SeekerConnectTest {
    private val alice = FakeAccount.numbered(1)
    private val wallet = FakeWallet(listOf(alice)).apply { walletUriBase = "https://wallet.example.com" }
    private val link = FakeSeekerLink<Unit>(wallet)
    private val seeker = SeekerConnect(SeekerConnectConfig(DappIdentity("My app", "https://example.com"), "solana:devnet"), link)
    private val hello = "Bonjour".encodeToByteArray()
    private val message = Message.Builder()
        .addInstruction(TransactionInstruction(SolanaPublicKey(ByteArray(32) { 7 }), listOf(AccountMeta(SolanaPublicKey(alice.publicKey), true, true)), byteArrayOf(1)))
        .setRecentBlockhash(Base58.encode(ByteArray(32) { 5 }))
        .build()
    private val transaction = Transaction(message).serialize()

    @AfterTest
    fun `no session stays open`() = assertEquals(0, link.openSessions)

    @Test
    fun `connects, then signs without asking to connect again`() = runTest {
        assertEquals(alice.address, seeker.connect(Unit).accounts.single().address)
        wallet.willAnswer(Answer.Approve)
        val signed = seeker.signMessages(Unit, listOf(alice.address), listOf(hello)).single()
        assertTrue(alice.verify(hello, signed.copyOfRange(hello.size, signed.size)))
        assertEquals(listOf<String?>("https://connect.solanamobile.com", "https://wallet.example.com"), link.launches)
        assertTrue(wallet.calls.filter { it.method == "authorize" }.all { it.chain == "solana:devnet" })
    }

    @Test
    fun `the example of the README works`() = runTest {
        val config = SeekerConnectConfig(DappIdentity("My app", "https://example.com"))
        val alice = FakeAccount.numbered(1)
        val wallet = FakeWallet(listOf(alice))
        val seeker = SeekerConnect(config, FakeSeekerLink<Unit>(wallet))

        seeker.connect(Unit)
        wallet.willAnswer(Answer.Decline)
        val error = assertFailsWith<SeekerConnectException> {
            seeker.signMessages(Unit, listOf(alice.address), listOf("Hello".encodeToByteArray()))
        }
        assertEquals(SeekerConnectException.Code.REQUEST_DECLINED, error.code)

        val signed = seeker.signTransactions(Unit, listOf(sampleTransaction(alice)))
        assertTrue(alice.verify(sampleTransaction(alice).drop(65).toByteArray(), signed.single().copyOfRange(1, 65)))
    }

    @Test
    fun `gives the app the signature alone, exactly as the wallet wrote it`() = runTest {
        wallet.signedMessageFormat = SignedMessageFormat.SIGNATURES_ONLY
        val signed = seeker.signMessages(Unit, listOf(alice.address), listOf(hello)).single()
        assertEquals(64, signed.size)
        assertTrue(alice.verify(hello, signed))
    }

    @Test
    fun `signs and sends real transactions`() = runTest {
        val signed = seeker.signTransactions(Unit, listOf(transaction)).single()
        val signature = Transaction.from(signed).signatures.single()
        assertTrue(alice.verify(message.serialize(), signature))
        assertContentEquals(signature, seeker.signAndSendTransactions(Unit, listOf(transaction)).single())
    }

    @Test
    fun `tells the app about refusals`() = runTest {
        wallet.willAnswer(Answer.Decline)
        assertEquals(Code.AUTHORIZATION_DECLINED, failure { seeker.connect(Unit) })
        assertNull(seeker.authorization.value)
        seeker.connect(Unit)
        wallet.willAnswer(Answer.Decline, Answer.Decline)
        assertEquals(Code.REQUEST_DECLINED, failure { seeker.signTransactions(Unit, listOf(transaction)) })
        assertEquals(Code.REQUEST_DECLINED, failure { seeker.signMessages(Unit, listOf(alice.address), listOf(hello)) })
        assertEquals(Code.WALLET_ERROR, failure { seeker.signTransactions(Unit, listOf(byteArrayOf(40, 50, 60, 70))) })
    }

    /** What the wallet of a real Seeker replied to the same requests, on 2026-12-26. */
    @Test
    fun `behaves as the wallet of a Seeker`() = runTest {
        val phone = FakeWallet.likeSeeker(listOf(alice))
        val app = SeekerConnect(SeekerConnectConfig(DappIdentity("My app", "https://example.com")), FakeSeekerLink<Unit>(phone))
        phone.willAnswer(Answer.Decline)
        assertEquals(Code.SESSION_CLOSED, failure { app.connect(Unit) })

        val capabilities = assertNotNull(app.connect(Unit).capabilities)
        assertEquals(20, capabilities.maxMessagesPerRequest)
        assertEquals(20, capabilities.maxTransactionsPerRequest)
        assertEquals(listOf<Any>("legacy", 0, 1), capabilities.supportedTransactionVersions)
        assertEquals(listOf("solana:signTransactions"), capabilities.features)
        assertFalse(capabilities.supportsSignAndSendTransactions)

        val signed = app.signMessages(Unit, listOf(alice.address), listOf(hello, hello))
        assertEquals(listOf(true, true), signed.map { alice.verify(hello, it) })
        phone.willAnswer(Answer.Decline)
        app.transact(Unit) {
            assertEquals(Code.SESSION_CLOSED, failure { signMessages(listOf(alice.address), listOf(hello)) })
            assertEquals(Code.SESSION_CLOSED, failure { getCapabilities() })
        }
        val proof = app.signIn(Unit, SeekerSignInPayload(statement = "Bonjour"))
        assertTrue(alice.verify(proof.signedMessage, proof.signature))
        assertEquals("authorize", phone.calls.last { it.method != "get_capabilities" }.method)
    }

    @Test
    fun `an expired token disconnects the app`() = runTest {
        seeker.connect(Unit)
        wallet.expireAuthorizations()
        assertEquals(Code.AUTHORIZATION_DECLINED, failure { seeker.signTransactions(Unit, listOf(transaction)) })
        assertNull(seeker.authorization.value)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a silent wallet ends after 90 seconds of test time, not of real time`() = runTest {
        seeker.connect(Unit)
        wallet.willAnswer(Answer.NoReply)
        assertEquals(Code.SESSION_CLOSED, failure { seeker.signTransactions(Unit, listOf(transaction)) })
        assertTrue(currentTime in 90_000..90_010, "$currentTime")
    }

    @Test
    fun `signs in, whatever the wallet supports and however it writes`() = runTest {
        for (supportsSignIn in listOf(true, false)) for (format in SignedMessageFormat.entries) {
            val other = FakeWallet(listOf(alice)).apply {
                this.supportsSignIn = supportsSignIn
                signedMessageFormat = format
            }
            val app = SeekerConnect(SeekerConnectConfig(DappIdentity("My app", "https://example.com")), FakeSeekerLink<Unit>(other))
            val proof = app.signIn(Unit, SeekerSignInPayload(statement = "Bonjour"))
            assertTrue(proof.signedMessage.decodeToString().startsWith("example.com wants you to sign in"))
            assertTrue(alice.verify(proof.signedMessage, proof.signature))
        }
    }

    @Test
    fun `a wallet kept after its session no longer works`() = runTest {
        var kept: SeekerWallet? = null
        seeker.transact(Unit) { kept = this }
        assertEquals(Code.SESSION_CLOSED, failure { assertNotNull(kept).getCapabilities() })
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun `a wallet the user closes ends the session at once`() = runTest {
        link.walletLaunch = WalletLaunch.CLOSED_BEFORE_CONNECTING
        assertEquals(Code.ASSOCIATION_FAILED, failure { seeker.connect(Unit) })
        link.walletLaunch = WalletLaunch.CONNECTS
        seeker.connect(Unit)
        wallet.willAnswer(Answer.CloseWallet)
        seeker.transact(Unit) {
            assertEquals(Code.SESSION_CLOSED, failure { signTransactions(listOf(transaction)) })
            assertEquals(Code.SESSION_CLOSED, failure { getCapabilities() })
        }
        assertTrue(currentTime < 100, "$currentTime")
    }

    @Test
    fun `signed but not sent is reported as a refusal, as the official link does`() = runTest {
        seeker.connect(Unit)
        wallet.willAnswer(Answer.NotSent())
        assertEquals(Code.REQUEST_DECLINED, failure { seeker.signAndSendTransactions(Unit, listOf(transaction)) })
    }

    @Test
    fun `passes the sending options to the wallet`() = runTest {
        seeker.signAndSendTransactions(Unit, listOf(transaction), SeekerSignAndSendOptions(1, "confirmed", true, 2, false))
        val sent = Json.parseToJsonElement(wallet.calls.last().paramsJson).jsonObject["options"]
        assertEquals(
            """{"min_context_slot":1,"commitment":"confirmed","skip_preflight":true,"max_retries":2,"wait_for_commitment_to_send_next_transaction":false}""",
            sent.toString(),
        )
    }

    @Test
    fun `the app can be seen waiting for the wallet`() = runTest {
        val request = async(start = CoroutineStart.UNDISPATCHED) { seeker.connect(Unit) }
        assertTrue(request.isActive)
        request.await()
    }

    @Test
    fun `a cancelled request leaves the session usable`() = runTest {
        seeker.transact(Unit) {
            val request = launch(start = CoroutineStart.UNDISPATCHED) { getCapabilities() }
            request.cancelAndJoin()
            getCapabilities()
        }
    }

    private suspend fun failure(action: suspend () -> Unit): Code {
        var error: SeekerConnectException? = null
        try {
            action()
        } catch (e: SeekerConnectException) {
            error = e
        }
        return assertNotNull(error, "It should have failed").code
    }
}

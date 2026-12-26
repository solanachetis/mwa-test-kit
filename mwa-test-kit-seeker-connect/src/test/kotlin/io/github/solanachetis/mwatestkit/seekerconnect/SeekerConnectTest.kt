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
import com.solanamobile.seekerconnect.SeekerSignInPayload
import com.solanamobile.seekerconnect.SeekerWallet
import io.github.solanachetis.mwatestkit.Answer
import io.github.solanachetis.mwatestkit.Base58
import io.github.solanachetis.mwatestkit.FakeAccount
import io.github.solanachetis.mwatestkit.FakeWallet
import io.github.solanachetis.mwatestkit.SignedMessageFormat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An app's own tests would look like this: the real `SeekerConnect` class, with our link. */
class SeekerConnectTest {
    private val alice = FakeAccount.numbered(1)
    private val wallet = FakeWallet(listOf(alice), walletUriBase = "https://wallet.example.com")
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
        wallet.willAnswer(Answer.APPROVE)
        val signed = seeker.signMessages(Unit, listOf(alice.address), listOf(hello)).single()
        assertTrue(alice.verify(hello, signed.copyOfRange(hello.size, signed.size)))
        assertEquals(listOf<String?>("https://connect.solanamobile.com", "https://wallet.example.com"), link.launches)
        assertTrue(wallet.calls.filter { it.method == "authorize" }.all { it.chain == "solana:devnet" })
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
        wallet.willAnswer(Answer.DECLINE)
        assertEquals(Code.AUTHORIZATION_DECLINED, failure { seeker.connect(Unit) })
        assertNull(seeker.authorization.value)
        seeker.connect(Unit)
        wallet.willAnswer(Answer.DECLINE, Answer.DECLINE)
        assertEquals(Code.REQUEST_DECLINED, failure { seeker.signTransactions(Unit, listOf(transaction)) })
        assertEquals(Code.REQUEST_DECLINED, failure { seeker.signMessages(Unit, listOf(alice.address), listOf(hello)) })
        assertEquals(Code.WALLET_ERROR, failure { seeker.signTransactions(Unit, listOf(byteArrayOf(40, 50, 60, 70))) })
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
        wallet.willAnswer(Answer.NO_REPLY)
        assertEquals(Code.SESSION_CLOSED, failure { seeker.signTransactions(Unit, listOf(transaction)) })
        assertEquals(90_000, currentTime)
    }

    @Test
    fun `signs in, whatever the wallet supports and however it writes`() = runTest {
        for (supportsSignIn in listOf(true, false)) for (format in SignedMessageFormat.entries) {
            val other = FakeWallet(listOf(alice), supportsSignIn = supportsSignIn).apply { signedMessageFormat = format }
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

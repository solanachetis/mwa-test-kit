package io.github.solanachetis.mwatestkit

import com.solana.mobilewalletadapter.clientlib.protocol.MobileWalletAdapterClient
import com.solana.publickey.SolanaPublicKey
import com.solana.transaction.AccountMeta
import com.solana.transaction.Message
import com.solana.transaction.Transaction
import com.solana.transaction.TransactionInstruction
import com.solanamobile.seekerconnect.DappIdentity
import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerConnectException
import com.solanamobile.seekerconnect.SeekerConnectException.Code
import com.solanamobile.seekerconnect.SeekerSignAndSendOptions
import com.solanamobile.seekerconnect.SeekerSignInPayload
import com.solanamobile.seekerconnect.SeekerWallet
import io.github.solanachetis.mwatestkit.seekerconnect.FakeSeekerLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Seeker Connect's own Android code and our stand-in get the same calls, in front of the same fake wallet, and must
 * give the app the same results and the same exceptions.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
@OptIn(ExperimentalStdlibApi::class)
class ComparisonTest {
    private val alice = FakeAccount.numbered(1)
    private val hello = "Bonjour".encodeToByteArray()
    private val replies = Executors.newSingleThreadExecutor()

    /** While closed, the official side waits for its replies. */
    @Volatile
    private var gate = CountDownLatch(0)

    @AfterTest
    fun stopReplies() {
        replies.shutdownNow()
    }

    private fun officialWallet(session: FakeWallet.Session, config: SeekerConnectConfig): SeekerWallet {
        val client = MobileWalletAdapterClient(5_000)
        client.receiverConnected { request ->
            val opened = gate
            replies.execute {
                opened.await()
                val reply = session.handle(request.decodeToString())
                if (reply != null) client.receiverMessageReceived(reply.encodeToByteArray())
                if (session.isClosed) client.receiverDisconnected()
            }
        }
        return OfficialSeekerWallet.over(client, config)
    }

    /** What the app gets, as text. */
    private suspend fun outcome(action: suspend () -> Any?): String = try {
        show(action())
    } catch (e: SeekerConnectException) {
        "SeekerConnectException ${e.code}"
    } catch (e: Exception) {
        "${e.javaClass.simpleName}: ${e.message}"
    }


    private fun show(value: Any?): String = when (value) {
        is ByteArray -> value.toHexString()
        is List<*> -> value.joinToString(prefix = "[", postfix = "]") { show(it) }
        else -> value.toString()
    }

    /** Checks both sides agree, and returns what they gave. */
    private fun same(
        name: String,
        identity: DappIdentity = DappIdentity("My app", "https://example.com", "icon.png"),
        chain: String = "solana:devnet",
        prepare: FakeWallet.() -> Unit = {},
        action: suspend SeekerWallet.() -> Any?,
    ): String = runBlocking {
        val config = SeekerConnectConfig(identity, chain)
        val official = FakeWallet(listOf(alice)).apply(prepare)
        val fake = FakeWallet(listOf(alice)).apply(prepare)
        val expected = outcome { officialWallet(official.newSession(), config).action() }
        val actual = outcome { FakeSeekerLink<Unit>(fake).transact(Unit, config, null) { it.action() } }
        assertEquals(expected, actual, name)
        assertEquals(official.calls.map { it.method to it.errorCode }, fake.calls.map { it.method to it.errorCode }, name)
        expected
    }

    private fun accepted(result: String) = assertTrue(result.startsWith("["), result)
    private fun failed(code: SeekerConnectException.Code, result: String) = assertEquals("SeekerConnectException $code", result)
    private fun refused(result: String) = assertTrue(result.startsWith("IllegalArgumentException"), result)

    private suspend fun SeekerWallet.connect(signIn: SeekerSignInPayload? = null): Any =
        authorize(null, null, signIn).let { listOf(it.accounts.map { account -> account.address + account.label }, it.walletUriBase, proof(it.signInResult)) }

    private fun proof(result: com.solanamobile.seekerconnect.SeekerSignInResult?) =
        result?.let { listOf(it.address, it.publicKey, it.signedMessage, it.signature) }

    private fun transaction(size: Int = 1): ByteArray {
        val account = AccountMeta(SolanaPublicKey(alice.publicKey), true, true)
        val message = Message.Builder()
            .addInstruction(TransactionInstruction(SolanaPublicKey(ByteArray(32) { 7 }), listOf(account), ByteArray(size)))
            .setRecentBlockhash(Base58.encode(ByteArray(32) { 5 }))
            .build()
        return Transaction(message).serialize()
    }

    @Test
    fun `the app's identity`() {
        fun connect(uri: String, icon: String? = null) = same("$uri $icon", DappIdentity("My app", uri, icon)) { connect(SeekerSignInPayload()) }
        for (uri in listOf("example.com", "", "mailto:me", "https:", "mailto:a:/b")) refused(connect(uri))
        for (icon in listOf("https://example.com/i.png", "data:image/png;base64,AA==", "a/b:c")) refused(connect("https://example.com", icon))
        for (uri in listOf("https://my_app.example.com", "https://me@example.com:8080/a?b#c", "https://example.com?x=1", "https://EXAMPLE.com")) {
            assertTrue(connect(uri, "/i.png").startsWith("["), uri)
        }
    }

    @Test
    fun `the chain`() {
        for (chain in listOf("devnet", "mainnet-beta", "", ":", "solana:dev net")) refused(same(chain, chain = chain) { connect() })
        assertTrue(same("devnet", chain = "solana:devnet") { connect() }.startsWith("["))
        assertEquals("SeekerConnectException WALLET_ERROR", same("unknown", chain = "solana:other") { connect() })
    }

    @Test
    fun `sign-ins`() {
        fun signIn(name: String, payload: SeekerSignInPayload, prepare: FakeWallet.() -> Unit = {}) = same(name, prepare = prepare) { connect(payload) }
        for (nonce in listOf("", "1234567", "a1b2-c3d4-e5f6", "12345678 ")) refused(signIn(nonce, SeekerSignInPayload(nonce = nonce)))
        val badDates = listOf("26/12/2026", "2026-12-26", "2026-12-26T10:00:00", "2026-12-26T10:00Z", "2026-12-26T1:2:3Z", "2026-12-26T10:00:00Z ", "2026-12-26T10:00:00+24:00", "")
        for (date in badDates) {
            refused(signIn("issuedAt $date", SeekerSignInPayload(issuedAt = date)))
            refused(signIn("expirationTime $date", SeekerSignInPayload(expirationTime = date)))
            refused(signIn("notBefore $date", SeekerSignInPayload(notBefore = date)))
        }
        refused(signIn("address", SeekerSignInPayload(address = "0OIl")))
        val dates = listOf("2026-12-26T10:00:00Z", "2026-12-26T10:00:00.123Z", "2026-12-26T10:00:00+02:00", "2026-12-26T10:00:00.123456-0530")
        for (date in dates) assertTrue(signIn(date, SeekerSignInPayload(issuedAt = date)).startsWith("["), date)
        val full = SeekerSignInPayload(
            "example.com", alice.address, "Bonjour", "https://example.com/login", "1", "solana:devnet", "12345678",
            dates[0], dates[1], dates[2], "id-1", listOf("https://example.com/a", "https://example.com/b"),
        )
        for (supported in listOf(true, false)) for (format in SignedMessageFormat.entries) {
            for (payload in listOf(full, SeekerSignInPayload(), SeekerSignInPayload(statement = "Bonjour"))) {
                val result = signIn("$supported $format", payload) {
                    supportsSignIn = supported
                    signedMessageFormat = format
                }
                assertTrue(result.startsWith("["), result)
            }
        }
        for (supported in listOf(true, false)) same("no domain", DappIdentity("My app", "app:/x"), prepare = { supportsSignIn = supported }) {
            connect(SeekerSignInPayload())
        }
    }

    @Test
    fun `messages and transactions`() {
        val good = transaction()
        refused(same("empty message") { connect(); signMessages(listOf(alice.address), listOf(hello, ByteArray(0))) })
        refused(same("bad address") { connect(); signMessages(listOf("0OIl"), listOf(hello)) })
        refused(same("empty transaction") { connect(); signTransactions(listOf(good, ByteArray(0))) })
        refused(same("empty transaction to send") { connect(); signAndSendTransactions(listOf(ByteArray(0)), null) })
        for ((name, bytes) in listOf("cut" to good.copyOf(good.size - 1), "too long" to transaction(2000), "extra" to good + 0)) {
            assertEquals("SeekerConnectException WALLET_ERROR", same(name) { connect(); signTransactions(listOf(bytes)) })
            assertEquals("SeekerConnectException WALLET_ERROR", same(name) { connect(); signAndSendTransactions(listOf(bytes), null) })
        }
        failed(Code.WALLET_ERROR, same("no address") { connect(); signMessages(emptyList(), listOf(hello)) })
        failed(Code.WALLET_ERROR, same("nothing to sign") { connect(); signTransactions(emptyList()) })
        failed(Code.AUTHORIZATION_DECLINED, same("not connected") { signTransactions(listOf(good)) })
        for (format in SignedMessageFormat.entries) {
            accepted(same("messages", prepare = { signedMessageFormat = format }) { connect(); signMessages(listOf(alice.address), listOf(hello, hello)) })
        }
        accepted(same("sign") { connect(); signTransactions(listOf(good, good)) })
        accepted(same("send") { connect(); signAndSendTransactions(listOf(good), SeekerSignAndSendOptions(minContextSlot = 1, commitment = "confirmed")) })
    }

    @Test
    fun `answers of the user, tokens and limits`() {
        fun connect(answer: Answer) = same("connect $answer", prepare = { willAnswer(answer) }) { connect() }
        failed(Code.AUTHORIZATION_DECLINED, connect(Answer.Decline))
        failed(Code.SESSION_CLOSED, connect(Answer.CloseWallet))
        fun send(answer: Answer) =
            same("send $answer", prepare = { willAnswer(Answer.Approve, answer) }) { connect(); signAndSendTransactions(listOf(transaction()), null) }
        failed(Code.REQUEST_DECLINED, send(Answer.Decline))
        failed(Code.SESSION_CLOSED, send(Answer.CloseWallet))
        failed(Code.REQUEST_DECLINED, send(Answer.NotSent()))
        same("after closing", prepare = { willAnswer(Answer.Approve, Answer.CloseWallet) }) {
            connect()
            listOf(outcome { signTransactions(listOf(transaction())) })
        }
        failed(Code.AUTHORIZATION_DECLINED, same("unknown token") { authorize(null, "unknown", null) })
        failed(Code.AUTHORIZATION_DECLINED, same("forget") { deauthorize(authorize(null, null, null).authToken); signTransactions(listOf(transaction())) })
        same("limits") { getCapabilities() }
        same("limits", prepare = { maxMessagesPerRequest = 2; maxTransactionsPerRequest = 3; supportsSignIn = false }) { getCapabilities() }
        failed(Code.WALLET_ERROR, same("too many", prepare = { maxTransactionsPerRequest = 1 }) { connect(); signTransactions(listOf(transaction(), transaction())) })
    }

    @Test
    fun `two requests at the same time`() {
        val result = same("two") {
            connect()
            gate = CountDownLatch(1)
            supervisorScope {
                val requests = List(2) { async { outcome { signMessages(listOf(alice.address), listOf(hello)) } } }
                // Runs after both requests have left.
                launch { gate.countDown() }
                requests.awaitAll()
            }
        }
        assertTrue("UnsupportedOperationException: Only a single request may be outstanding" in result, result)
        assertTrue(hello.toHexString() in result, result)
    }
}

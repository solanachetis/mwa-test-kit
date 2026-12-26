package io.github.solanachetis.mwatestkit.seekerconnect

import com.solanamobile.seekerconnect.DappIdentity
import com.solanamobile.seekerconnect.SeekerAccount
import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerSignInResult
import com.solanamobile.seekerconnect.SeekerWalletCapabilities
import com.solanamobile.seekerconnect.WalletAvailability
import com.solanamobile.seekerconnect.testing.ObservedAuthorizeRequest
import com.solanamobile.seekerconnect.testing.SeekerLinkContractContext
import com.solanamobile.seekerconnect.testing.SeekerLinkContractExpectations
import com.solanamobile.seekerconnect.testing.SeekerLinkContractObservations
import com.solanamobile.seekerconnect.testing.SeekerLinkContractTest
import io.github.solanachetis.mwatestkit.Answer
import io.github.solanachetis.mwatestkit.FakeAccount
import io.github.solanachetis.mwatestkit.FakeWallet
import io.github.solanachetis.mwatestkit.SignInMessage
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The tests Solana Mobile publishes for every implementation of its `SeekerLink`. Three are left out, see build.gradle.kts. */
class OfficialContractTest : SeekerLinkContractTest<Unit>() {
    override fun createContext(): SeekerLinkContractContext<Unit> = Context()

    private class Context : SeekerLinkContractContext<Unit>, SeekerLinkContractObservations {
        private val alice = FakeAccount.numbered(1)
        private fun wallet(supportsSignIn: Boolean) =
            FakeWallet(listOf(alice)).apply {
                maxMessagesPerRequest = 5
                walletUriBase = "https://wallet.example.com"
                this.supportsSignIn = supportsSignIn
            }

        override var link = FakeSeekerLink<Unit>(wallet(supportsSignIn = true))
        override val host = Unit
        override val config = SeekerConnectConfig(DappIdentity("Test Dapp", "https://dapp.example.com"))
        override val observed get() = this
        override val expected = SeekerLinkContractExpectations(
            accounts = listOf(SeekerAccount(alice.address, alice.publicKey, alice.label)),
            authToken = link.wallet.approveBeforehand(),
            walletUriBase = "https://wallet.example.com",
            capabilities = SeekerWalletCapabilities(
                maxMessagesPerRequest = 5,
                supportedTransactionVersions = listOf("legacy", 0),
                features = listOf("solana:signTransactions", "solana:signAndSendTransaction", "solana:signInWithSolana"),
                supportsSignAndSendTransactions = true,
            ),
            signedPayload = { it + sign(it) },
            transactionSignature = { sign(it) },
            messageSignature = { sign(it) },
            signInResult = SignInMessage("dapp.example.com", alice.address, "hi").toString().encodeToByteArray()
                .let { SeekerSignInResult(alice.address, alice.publicKey, it, sign(it)) },
        )

        private fun sign(message: ByteArray): ByteArray {
            // A separate wallet, so that this does not appear among the observed calls.
            val session = FakeWallet(listOf(alice)).newSession()
            session.handle("""{"id":1,"method":"authorize"}""")
            fun base64(bytes: ByteArray) = java.util.Base64.getEncoder().encodeToString(bytes)
            val reply = session.handle(
                """{"id":2,"method":"sign_messages","params":{"addresses":["${base64(alice.publicKey)}"],"payloads":["${base64(message)}"]}}""",
            )!!
            val signed = Regex("\"signed_payloads\":\\[\"([^\"]+)").find(reply)!!.groupValues[1]
            return java.util.Base64.getDecoder().decode(signed).copyOfRange(message.size, message.size + 64)
        }

        override fun scriptInstalledWallets(certified: Boolean, generic: Boolean, walletUriBases: Set<String>) {
            link.availability = when {
                certified -> WalletAvailability.CERTIFIED
                generic -> WalletAvailability.OTHER
                else -> WalletAvailability.NONE
            }
            link.otherWalletUris = walletUriBases
        }

        override fun scriptAuthorizeDecline() = link.wallet.willAnswer(Answer.Decline)
        override fun scriptSigningDecline() = link.wallet.willAnswer(Answer.Approve, Answer.Decline)
        override fun scriptNoSignInSupport() {
            link = FakeSeekerLink(wallet(supportsSignIn = false))
        }

        override fun scriptUnresponsiveWallet() {
            link.walletLaunch = WalletLaunch.NEVER_CONNECTS
        }

        override fun sessionsOpened() = link.sessionsOpened
        override fun sessionsStarted() = link.launches.size
        override fun openSessions() = link.openSessions
        override fun targetedBaseUris() = link.launches
        override fun signedMessageAddresses() = link.wallet.calls.filter { it.method == "sign_messages" }.map { it.addresses }
        override fun deauthorizedTokens() = params("deauthorize").map { it.getValue("auth_token").jsonPrimitive.content }
        override fun authorizeRequests() = link.wallet.calls.filter { it.method == "authorize" }.map {
            val params = Json.parseToJsonElement(it.paramsJson).jsonObject
            ObservedAuthorizeRequest(params["auth_token"]?.jsonPrimitive?.content, it.chain, "sign_in_payload" in params)
        }

        private fun params(method: String): List<JsonObject> =
            link.wallet.calls.filter { it.method == method }.map { Json.parseToJsonElement(it.paramsJson).jsonObject }
    }
}

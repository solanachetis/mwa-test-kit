package io.github.solanachetis.mwatestkit.seekerconnect

import com.solanamobile.seekerconnect.SeekerAccount
import com.solanamobile.seekerconnect.SeekerAuthorization
import com.solanamobile.seekerconnect.SeekerConnectConfig
import com.solanamobile.seekerconnect.SeekerConnectException
import com.solanamobile.seekerconnect.SeekerConnectException.Code
import com.solanamobile.seekerconnect.SeekerSignAndSendOptions
import com.solanamobile.seekerconnect.SeekerSignInPayload
import com.solanamobile.seekerconnect.SeekerSignInResult
import com.solanamobile.seekerconnect.SeekerWallet
import com.solanamobile.seekerconnect.SeekerWalletCapabilities
import io.github.solanachetis.mwatestkit.Base58
import io.github.solanachetis.mwatestkit.FakeAccount
import io.github.solanachetis.mwatestkit.FakeWallet
import io.github.solanachetis.mwatestkit.InternalMwaTestKitApi
import io.github.solanachetis.mwatestkit.SignInMessage
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Turns Seeker Connect's calls into MWA requests, and the replies back, as the official Android link does. Like it, it
 * throws a plain [IllegalArgumentException] for what the official client refuses to send. `official-client-check`
 * compares the two.
 */
internal class FakeSeekerWallet(
    private val session: FakeWallet.Session,
    private val config: SeekerConnectConfig,
) : SeekerWallet {
    @Volatile
    private var closed = false
    private val lastId = AtomicInteger()
    private val waiting = AtomicBoolean()

    fun close() {
        closed = true
    }

    @OptIn(InternalMwaTestKitApi::class)
    override suspend fun authorize(chain: String?, authToken: String?, signInPayload: SeekerSignInPayload?): SeekerAuthorization {
        val payload = signInPayload?.let { it.copy(domain = it.domain ?: SignInMessage.domainOf(config.identity.uri)) }
        // Builds the message only for its checks.
        payload?.message(payload.address?.also(Base58::decode).orEmpty())
        require(config.identity.uri.substringAfter(':', "").startsWith("/")) {
            "If non-null, identityUri must be an absolute, hierarchical Uri"
        }
        require(config.identity.icon?.contains(':') != true) { "If non-null, iconRelativeUri must be a relative Uri" }
        require(CHAIN.matches(chain ?: config.chain)) { "provided chain is not a valid chain identifier" }
        val result = call("authorize", buildJsonObject {
            put("identity", buildJsonObject {
                put("uri", config.identity.uri)
                config.identity.icon?.let { put("icon", it) }
                put("name", config.identity.name)
            })
            put("chain", chain ?: config.chain)
            authToken?.let { put("auth_token", it) }
            payload?.let { put("sign_in_payload", it.toJson()) }
        })
        val accounts = result.getValue("accounts").jsonArray.map { it.jsonObject }.map { account ->
            val publicKey = account.bytes("address")
            SeekerAccount(Base58.encode(publicKey), publicKey, account.text("label"))
        }
        return SeekerAuthorization(
            accounts = accounts,
            authToken = result.text("auth_token")!!,
            walletUriBase = result.text("wallet_uri_base"),
            signInResult = payload?.let {
                result["sign_in_result"]?.jsonObject?.let { proof ->
                    val publicKey = proof.bytes("address")
                    SeekerSignInResult(Base58.encode(publicKey), publicKey, proof.bytes("signed_message"), proof.bytes("signature"))
                } ?: signInWithMessage(it, accounts.first().address)
            },
        )
    }

    /** What the official link does when the wallet does not know Sign in with Solana: it has the message signed. */
    private suspend fun signInWithMessage(payload: SeekerSignInPayload, firstAddress: String): SeekerSignInResult {
        val address = payload.address ?: firstAddress
        checkNotNull(payload.domain) { "cannot prepare sign in message, no domain provided" }
        val message = payload.message(address).toString().encodeToByteArray()
        // The signature comes last, whether or not the wallet repeats the message before it.
        val signature = signMessages(listOf(address), listOf(message)).single().takeLast(FakeAccount.SIGNATURE_SIZE).toByteArray()
        return SeekerSignInResult(address, Base58.decode(address), message, signature)
    }

    override suspend fun deauthorize(authToken: String) {
        call("deauthorize", buildJsonObject { put("auth_token", authToken) })
    }

    override suspend fun getCapabilities(): SeekerWalletCapabilities {
        val result = call("get_capabilities", JsonObject(emptyMap()))
        val features = result["features"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
        return SeekerWalletCapabilities(
            maxMessagesPerRequest = result["max_messages_per_request"]?.jsonPrimitive?.int,
            maxTransactionsPerRequest = result["max_transactions_per_request"]?.jsonPrimitive?.int,
            supportedTransactionVersions = result.getValue("supported_transaction_versions").jsonArray
                .map { it.jsonPrimitive }.map { it.intOrNull ?: it.content },
            features = features,
            supportsSignAndSendTransactions = "solana:signAndSendTransaction" in features,
        )
    }

    override suspend fun signMessages(addresses: List<String>, payloads: List<ByteArray>): List<ByteArray> {
        val signers = addresses.map(Base58::decode)
        require(payloads.none { it.isEmpty() }) { "messages must not be null or empty" }
        return call("sign_messages", buildJsonObject {
            put("addresses", base64List(signers))
            put("payloads", base64List(payloads))
        }).bytesList("signed_payloads")
    }

    override suspend fun signTransactions(payloads: List<ByteArray>): List<ByteArray> {
        require(payloads.none { it.isEmpty() }) { "transactions must not be null or empty" }
        return call("sign_transactions", buildJsonObject { put("payloads", base64List(payloads)) }).bytesList("signed_payloads")
    }

    override suspend fun signAndSendTransactions(payloads: List<ByteArray>, options: SeekerSignAndSendOptions?): List<ByteArray> {
        require(payloads.none { it.isEmpty() }) { "transactions must be null or empty" }
        return call("sign_and_send_transactions", buildJsonObject {
            put("payloads", base64List(payloads))
            options?.let {
                put("options", buildJsonObject {
                    it.minContextSlot?.let { value -> put("min_context_slot", value) }
                    it.commitment?.let { value -> put("commitment", value) }
                    it.skipPreflight?.let { value -> put("skip_preflight", value) }
                    it.maxRetries?.let { value -> put("max_retries", value) }
                    it.waitForCommitmentToSendNextTransaction?.let { value ->
                        put("wait_for_commitment_to_send_next_transaction", value)
                    }
                })
            }
        }).bytesList("signatures")
    }

    private suspend fun call(method: String, params: JsonObject): JsonObject {
        if (closed || session.isClosed) throw sessionEnded()
        if (!waiting.compareAndSet(false, true)) {
            throw UnsupportedOperationException("Only a single request may be outstanding")
        }
        try {
            return send(method, params)
        } finally {
            waiting.set(false)
        }
    }

    private fun sessionEnded() = SeekerConnectException(Code.SESSION_CLOSED, "The wallet session ended")

    private suspend fun send(method: String, params: JsonObject): JsonObject {
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", lastId.incrementAndGet())
            put("method", method)
            put("params", params)
        }
        val text = session.handle(request.toString())
        if (text == null) {
            delay(if (session.isClosed) REPLY_MS else REPLY_TIMEOUT_MS)
            throw sessionEnded()
        }
        delay(REPLY_MS)
        val reply = Json.parseToJsonElement(text).jsonObject
        val error = reply["error"]?.jsonObject ?: return reply.getValue("result").jsonObject
        val code = error.getValue("code").jsonPrimitive.int
        throw when (code) {
            -1 -> SeekerConnectException(Code.AUTHORIZATION_DECLINED, "The wallet declined authorization")
            -3, -4 -> SeekerConnectException(Code.REQUEST_DECLINED, "The wallet declined the request")
            else -> SeekerConnectException(Code.WALLET_ERROR, "The wallet reported error $code: ${error.text("message")}")
        }
    }

    private companion object {
        /** How long the official Android link waits for a reply. */
        const val REPLY_TIMEOUT_MS = 90_000L

        /** No reply comes at once, so that tests see the moment when the app waits. */
        const val REPLY_MS = 1L

        val CHAIN = Regex("""\S+:\S+""")
    }
}

private fun SeekerSignInPayload.message(address: String) = SignInMessage(
    domain = domain.orEmpty(),
    address = address,
    statement = statement,
    uri = uri,
    version = version,
    chainId = chainId,
    nonce = nonce,
    issuedAt = issuedAt,
    expirationTime = expirationTime,
    notBefore = notBefore,
    requestId = requestId,
    resources = resources,
)

private fun SeekerSignInPayload.toJson() = buildJsonObject {
    fun field(name: String, value: String?) {
        if (value != null) put(name, value)
    }
    field("domain", domain)
    field("address", address)
    field("statement", statement)
    field("uri", uri)
    field("version", version)
    field("chainId", chainId)
    field("nonce", nonce)
    field("issuedAt", issuedAt)
    field("expirationTime", expirationTime)
    field("notBefore", notBefore)
    field("requestId", requestId)
    resources?.let { put("resources", JsonArray(it.map(::JsonPrimitive))) }
}

private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content
private fun JsonObject.bytes(key: String): ByteArray = bytes(getValue(key))
private fun JsonObject.bytesList(key: String): List<ByteArray> = getValue(key).jsonArray.map(::bytes)
private fun bytes(element: JsonElement): ByteArray = Base64.getDecoder().decode(element.jsonPrimitive.content)
private fun base64List(items: List<ByteArray>) = JsonArray(items.map { JsonPrimitive(Base64.getEncoder().encodeToString(it)) })

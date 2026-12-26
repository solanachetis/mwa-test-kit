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
import java.net.URI
import java.util.Base64

/** Turns Seeker Connect's calls into MWA requests, and the replies back, as the official Android link does. */
internal class FakeSeekerWallet(
    private val session: FakeWallet.Session,
    private val config: SeekerConnectConfig,
) : SeekerWallet {
    @Volatile
    private var closed = false
    private var lastId = 0

    fun close() {
        closed = true
    }

    override suspend fun authorize(chain: String?, authToken: String?, signInPayload: SeekerSignInPayload?): SeekerAuthorization {
        val payload = signInPayload?.let { it.copy(domain = it.domain ?: URI(config.identity.uri).host) }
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
        val message = SignInMessage(
            domain = payload.domain!!,
            address = address,
            statement = payload.statement,
            uri = payload.uri,
            version = payload.version,
            chainId = payload.chainId,
            nonce = payload.nonce,
            issuedAt = payload.issuedAt,
            expirationTime = payload.expirationTime,
            notBefore = payload.notBefore,
            requestId = payload.requestId,
            resources = payload.resources,
        ).toString().encodeToByteArray()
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

    override suspend fun signMessages(addresses: List<String>, payloads: List<ByteArray>): List<ByteArray> =
        call("sign_messages", buildJsonObject {
            put("addresses", base64List(addresses.map(Base58::decode)))
            put("payloads", base64List(payloads))
        }).bytesList("signed_payloads")

    override suspend fun signTransactions(payloads: List<ByteArray>): List<ByteArray> =
        call("sign_transactions", buildJsonObject { put("payloads", base64List(payloads)) }).bytesList("signed_payloads")

    override suspend fun signAndSendTransactions(payloads: List<ByteArray>, options: SeekerSignAndSendOptions?): List<ByteArray> =
        call("sign_and_send_transactions", buildJsonObject {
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

    private suspend fun call(method: String, params: JsonObject): JsonObject {
        if (closed) throw SeekerConnectException(Code.SESSION_CLOSED, "The wallet session ended")
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", ++lastId)
            put("method", method)
            put("params", params)
        }
        val text = session.handle(request.toString())
        if (text == null) {
            delay(REPLY_TIMEOUT_MS)
            throw SeekerConnectException(Code.SESSION_CLOSED, "The wallet session ended")
        }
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
    }
}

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

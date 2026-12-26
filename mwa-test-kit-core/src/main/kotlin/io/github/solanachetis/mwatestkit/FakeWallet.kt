package io.github.solanachetis.mwatestkit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64

/** What the pretend user does when the wallet would show them a screen. */
public enum class Answer {
    APPROVE,

    /** The user refuses. */
    DECLINE,

    /** The wallet never replies: use it to test your timeouts. */
    NO_REPLY,
}

/** How the wallet writes a signed message. Real wallets do both. */
public enum class SignedMessageFormat {
    /** The message followed by the signatures, as the MWA specification asks. */
    MESSAGE_THEN_SIGNATURES,

    /** The signatures alone. Not in the specification, but seen on a real Seeker. */
    SIGNATURES_ONLY,
}

/** One request the wallet received, and how it ended. */
public class RecordedCall internal constructor(
    /** The MWA method, such as `authorize` or `sign_messages`. */
    public val method: String,
    /** The request's parameters, as JSON text. */
    public val paramsJson: String,
    /** For `authorize`: the chain in its full form, such as `solana:devnet`. Null for the other methods. */
    public val chain: String?,
    /** For `sign_messages`: the messages the app asked to sign. */
    public val messages: List<ByteArray>,
    /** The error code sent back, or null if the request succeeded or got no reply. */
    public val errorCode: Int?,
    /** False if the wallet left the request without a reply. */
    public val replied: Boolean,
) {
    override fun toString(): String = "RecordedCall($method, error=$errorCode, replied=$replied)"
}

/**
 * A wallet for tests. It reads and writes the JSON-RPC messages of Mobile Wallet Adapter 2.0, and signs for real with
 * [FakeAccount]s.
 *
 * It covers `authorize`, `reauthorize`, `deauthorize`, `get_capabilities` and `sign_messages`. Any other method,
 * transactions included, gets the standard "method not found" error. Unlike a real wallet, it does not check that a
 * message is a disguised transaction, nor who the app is.
 */
public class FakeWallet(
    accounts: List<FakeAccount> = listOf(FakeAccount.numbered(1)),
    chains: Set<String> = setOf("solana:mainnet", "solana:testnet", "solana:devnet"),
    private val maxMessagesPerRequest: Int? = null,
) {
    private val accounts = accounts.toList()
    private val chains = chains.toSet()
    private val lock = Any()
    private val answers = ArrayDeque<Answer>()
    private val recorded = mutableListOf<RecordedCall>()
    private val chainByToken = mutableMapOf<String, String>()
    private var tokensIssued = 0

    init {
        require(accounts.isNotEmpty()) { "A wallet needs at least one account" }
        require(maxMessagesPerRequest == null || maxMessagesPerRequest > 0) { "maxMessagesPerRequest must be positive" }
    }

    /** How the next signed messages are written. */
    @Volatile
    public var signedMessageFormat: SignedMessageFormat = SignedMessageFormat.MESSAGE_THEN_SIGNATURES

    /** Every request received so far, oldest first. */
    public val calls: List<RecordedCall> get() = synchronized(lock) { recorded.toList() }

    /**
     * Plans the answers to the next requests that need the user: a new `authorize`, or `sign_messages`. Each answer
     * serves once. With nothing planned, the user approves.
     */
    public fun willAnswer(vararg next: Answer): Unit = synchronized(lock) { answers.addAll(next) }

    /** Makes every token given so far invalid, as when a wallet forgets an app. Open sessions lose their access too. */
    public fun expireAuthorizations(): Unit = synchronized(lock) { chainByToken.clear() }

    /** Opens a session. As in MWA, each new session starts without any access, even if the app already has a token. */
    public fun newSession(): Session = Session()

    /** One connection between an app and the wallet. */
    public inner class Session internal constructor() {
        private var token: String? = null

        /** Reads one JSON-RPC request and returns the reply, or null if the wallet stays silent. */
        public fun handle(request: String): String? = synchronized(lock) {
            val message = try {
                parseJson(request)
            } catch (_: IllegalArgumentException) {
                return errorReply(JsonNull, RpcError(PARSE_ERROR, "Not JSON"))
            }
            val id = (message as? JsonObject)?.get("id")
            val method = (message as? JsonObject)?.let { orNull { it.text("method") } }
            if (message !is JsonObject || method == null || id == null) {
                return errorReply(id ?: JsonNull, RpcError(INVALID_REQUEST, "Not a request"))
            }

            val params = message["params"] ?: JsonObject(emptyMap())
            var error: RpcError? = null
            val result = try {
                if (params !is JsonObject) throw RpcError(INVALID_PARAMS, "params must be an object")
                respond(method, params)
            } catch (e: RpcError) {
                error = e
                null
            }
            recorded += RecordedCall(
                method = method,
                paramsJson = params.toString(),
                chain = if (method == "authorize") orNull { chainOf(params as JsonObject) } else null,
                messages = if (method == "sign_messages") orNull { bytesList(params as JsonObject, "payloads") }.orEmpty() else emptyList(),
                errorCode = error?.code,
                replied = error != null || result != null,
            )
            when {
                error != null -> errorReply(id, error)
                result != null -> reply(id, "result", result)
                else -> null
            }
        }

        private fun respond(method: String, params: JsonObject): JsonObject? = when (method) {
            "authorize" -> authorize(params)
            "reauthorize" -> {
                val known = params.text("auth_token") ?: throw RpcError(INVALID_PARAMS, "auth_token is missing")
                token = null
                if (known !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Unknown auth_token")
                token = known
                authorization(known)
            }
            "deauthorize" -> {
                val old = params.text("auth_token") ?: throw RpcError(INVALID_PARAMS, "auth_token is missing")
                chainByToken -= old
                JsonObject(emptyMap())
            }
            "get_capabilities" -> buildJsonObject {
                maxMessagesPerRequest?.let { put("max_messages_per_request", it) }
                put("supported_transaction_versions", JsonArray(emptyList()))
                put("features", JsonArray(emptyList()))
            }
            "sign_messages" -> signMessages(params)
            else -> throw RpcError(METHOD_NOT_FOUND, "FakeWallet does not support $method")
        }

        private fun authorize(params: JsonObject): JsonObject? {
            // Whatever happens next, a failed authorize leaves the session without access.
            token = null
            val chain = chainOf(params)
            val known = params.text("auth_token")
            if (chain !in chains) throw RpcError(CHAIN_NOT_SUPPORTED, "Chain not supported: $chain")
            if (known != null) {
                val knownChain = chainByToken[known] ?: throw RpcError(AUTHORIZATION_FAILED, "Unknown auth_token")
                if (knownChain == chain) {
                    token = known
                    return authorization(known)
                }
                // Another chain than the one approved: the user has to be asked again.
            }
            if (!userApproves(AUTHORIZATION_FAILED)) return null
            val issued = "fake-auth-token-${++tokensIssued}"
            chainByToken[issued] = chain
            token = issued
            return authorization(issued)
        }

        private fun authorization(token: String) = buildJsonObject {
            put("auth_token", token)
            put("accounts", JsonArray(accounts.map { account ->
                buildJsonObject {
                    put("address", base64(account.publicKey))
                    put("display_address", account.address)
                    put("display_address_format", "base58")
                    put("label", account.label)
                    put("chains", JsonArray(chains.map(::JsonPrimitive)))
                }
            }))
        }

        private fun signMessages(params: JsonObject): JsonObject? {
            val addresses = bytesList(params, "addresses")
            val messages = bytesList(params, "payloads")
            if (token !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Call authorize first")
            if (maxMessagesPerRequest != null && messages.size > maxMessagesPerRequest) {
                throw RpcError(TOO_MANY_PAYLOADS, "At most $maxMessagesPerRequest messages")
            }
            // The specification names no error for an address outside the authorization: invalid params is our choice.
            val signers = addresses.map { address ->
                accounts.find { it.publicKey.contentEquals(address) }
                    ?: throw RpcError(INVALID_PARAMS, "Not an authorized address: ${base58(address)}")
            }
            if (!userApproves(NOT_SIGNED)) return null
            val signed = messages.map { message ->
                val start = when (signedMessageFormat) {
                    SignedMessageFormat.MESSAGE_THEN_SIGNATURES -> message
                    SignedMessageFormat.SIGNATURES_ONLY -> ByteArray(0)
                }
                signers.fold(start) { bytes, signer -> bytes + signer.sign(message) }
            }
            return buildJsonObject { put("signed_payloads", JsonArray(signed.map { JsonPrimitive(base64(it)) })) }
        }
    }

    private fun userApproves(errorIfDeclined: Int): Boolean = when (answers.removeFirstOrNull() ?: Answer.APPROVE) {
        Answer.APPROVE -> true
        Answer.DECLINE -> throw RpcError(errorIfDeclined, "Declined by the user")
        Answer.NO_REPLY -> false
    }
}

private fun chainOf(params: JsonObject): String =
    when (val chain = params.text("chain") ?: params.text("cluster") ?: "solana:mainnet") {
        "mainnet-beta" -> "solana:mainnet"
        "testnet", "devnet" -> "solana:$chain"
        else -> chain
    }

private fun reply(id: JsonElement, key: String, value: JsonElement): String = buildJsonObject {
    put("jsonrpc", "2.0")
    put("id", id)
    put(key, value)
}.toString()

private fun errorReply(id: JsonElement, error: RpcError): String = reply(id, "error", buildJsonObject {
    put("code", error.code)
    put("message", error.message)
})

private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

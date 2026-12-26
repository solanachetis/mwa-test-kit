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
    /** For the signing methods: the messages or transactions the app asked to sign. */
    public val payloads: List<ByteArray>,
    /** For `sign_messages`: who the app asked to sign, in base58. */
    public val addresses: List<String>,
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
 * It covers every method except `clone_authorization`, which gets the standard "method not found" error.
 * **Nothing ever reaches a network:** `sign_and_send_transactions` signs, and only pretends to send. Unlike a real
 * wallet, it does not simulate transactions, nor check that a message is a disguised transaction or who the app is.
 *
 * @property walletUriBase the address that opens this wallet directly, given to the app when it connects.
 * @param supportsSignIn false for a wallet that ignores Sign in with Solana, as the specification allows.
 */
public class FakeWallet(
    accounts: List<FakeAccount> = listOf(FakeAccount.numbered(1)),
    chains: Set<String> = setOf("solana:mainnet", "solana:testnet", "solana:devnet"),
    private val maxMessagesPerRequest: Int? = null,
    private val maxTransactionsPerRequest: Int? = null,
    public val walletUriBase: String? = null,
    private val supportsSignIn: Boolean = true,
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
        require(maxTransactionsPerRequest == null || maxTransactionsPerRequest > 0) { "maxTransactionsPerRequest must be positive" }
        require(walletUriBase == null || walletUriBase.startsWith("https://")) { "walletUriBase must start with https://" }
    }

    /** How the next signed messages are written. */
    @Volatile
    public var signedMessageFormat: SignedMessageFormat = SignedMessageFormat.MESSAGE_THEN_SIGNATURES

    /** Every request received so far, oldest first. */
    public val calls: List<RecordedCall> get() = synchronized(lock) { recorded.toList() }

    /**
     * Plans the answers to the next requests that need the user: a new `authorize`, a sign-in, or a signature. Each
     * answer serves once. With nothing planned, the user approves.
     */
    public fun willAnswer(vararg next: Answer): Unit = synchronized(lock) { answers.addAll(next) }

    /**
     * Acts as if the user had already approved the app on [chain], and returns the token the app would have kept.
     * While an approval lasts, the wallet gives the same token again for that chain.
     */
    public fun approveBeforehand(chain: String = "solana:mainnet"): String = synchronized(lock) {
        require(chain in chains) { "Chain not supported: $chain" }
        tokenFor(chain)
    }

    private fun tokenFor(chain: String): String =
        chainByToken.entries.find { it.value == chain }?.key
            ?: "fake-auth-token-${++tokensIssued}".also { chainByToken[it] = chain }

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
                payloads = if (method.startsWith("sign_")) orNull { bytesList(params as JsonObject, "payloads") }.orEmpty() else emptyList(),
                addresses = if (method == "sign_messages") {
                    orNull { bytesList(params as JsonObject, "addresses") }.orEmpty().map(Base58::encode)
                } else {
                    emptyList()
                },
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
                maxTransactionsPerRequest?.let { put("max_transactions_per_request", it) }
                put("supported_transaction_versions", JsonArray(listOf(JsonPrimitive("legacy"), JsonPrimitive(0))))
                put("features", JsonArray(listOfNotNull(
                    "solana:signTransactions",
                    // Mandatory, so the specification does not list it, but the official client only sees it here.
                    "solana:signAndSendTransaction",
                    "solana:signInWithSolana".takeIf { supportsSignIn },
                ).map(::JsonPrimitive)))
            }
            "sign_messages" -> signMessages(params)
            "sign_transactions" -> signTransactions(params)?.let { signed -> bytesResult("signed_payloads", signed) }
            "sign_and_send_transactions" -> signTransactions(params, complete = true)?.let { signed ->
                bytesResult("signatures", signed.map(Transaction::idOf))
            }
            else -> throw RpcError(METHOD_NOT_FOUND, "FakeWallet does not support $method")
        }

        private fun authorize(params: JsonObject): JsonObject? {
            // Whatever happens next, a failed authorize leaves the session without access.
            token = null
            val chain = chainOf(params)
            val known = params.text("auth_token")
            if (chain !in chains) throw RpcError(CHAIN_NOT_SUPPORTED, "Chain not supported: $chain")
            val signIn = if (supportsSignIn) signInResult(params) else null
            if (known != null && known !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Unknown auth_token")
            // A sign-in, or another chain than the one approved: the user has to be asked again.
            val silent = known != null && chainByToken[known] == chain && signIn == null
            if (!silent && !userApproves(AUTHORIZATION_FAILED)) return null
            val granted = if (known != null && chainByToken[known] == chain) known else tokenFor(chain)
            token = granted
            return authorization(granted, signIn)
        }

        private fun signInResult(params: JsonObject): JsonObject? {
            val payload = when (val value = params["sign_in_payload"]) {
                null, JsonNull -> return null
                is JsonObject -> value
                else -> throw RpcError(INVALID_PARAMS, "sign_in_payload must be an object")
            }
            val address = payload.text("address")
            val account = if (address == null) accounts.first() else accounts.find { it.address == address }
            val message = SignInMessage(
                domain = payload.text("domain") ?: throw RpcError(INVALID_PARAMS, "sign_in_payload needs a domain"),
                address = (account ?: throw RpcError(INVALID_PARAMS, "Not an account of this wallet: $address")).address,
                statement = payload.text("statement"),
                uri = payload.text("uri"),
                version = payload.text("version"),
                chainId = payload.text("chainId"),
                nonce = payload.text("nonce"),
                issuedAt = payload.text("issuedAt"),
                expirationTime = payload.text("expirationTime"),
                notBefore = payload.text("notBefore"),
                requestId = payload.text("requestId"),
                resources = payload.texts("resources"),
            ).toString().encodeToByteArray()
            return buildJsonObject {
                put("address", base64(account.publicKey))
                put("signed_message", base64(message))
                put("signature", base64(account.sign(message)))
                put("signature_type", "ed25519")
            }
        }

        private fun authorization(token: String, signIn: JsonObject? = null) = buildJsonObject {
            put("auth_token", token)
            walletUriBase?.let { put("wallet_uri_base", it) }
            signIn?.let { put("sign_in_result", it) }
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
            checkAccess(messages, maxMessagesPerRequest)
            // The specification names no error for an address outside the authorization: invalid params is our choice.
            val signers = addresses.map { address ->
                accounts.find { it.publicKey.contentEquals(address) }
                    ?: throw RpcError(INVALID_PARAMS, "Not an authorized address: ${Base58.encode(address)}")
            }
            if (!userApproves(NOT_SIGNED)) return null
            val signed = messages.map { message ->
                val start = when (signedMessageFormat) {
                    SignedMessageFormat.MESSAGE_THEN_SIGNATURES -> message
                    SignedMessageFormat.SIGNATURES_ONLY -> ByteArray(0)
                }
                signers.fold(start) { bytes, signer -> bytes + signer.sign(message) }
            }
            return bytesResult("signed_payloads", signed)
        }

        /** Signs with every account of the wallet the transaction needs. With [complete], no signature may be missing. */
        private fun signTransactions(params: JsonObject, complete: Boolean = false): List<ByteArray>? {
            val payloads = bytesList(params, "payloads")
            checkAccess(payloads, maxTransactionsPerRequest)
            val signed = payloads.map { bytes ->
                Transaction.parse(bytes)?.takeIf { accounts.any(it::isSignedBy) }?.sign(accounts)
                    ?.takeUnless { complete && Transaction.isIncomplete(it) }
            }
            if (null in signed) {
                val valid = JsonArray(signed.map { JsonPrimitive(it != null) })
                throw RpcError(INVALID_PAYLOADS, "Not a transaction this wallet can sign", buildJsonObject { put("valid", valid) })
            }
            return if (userApproves(NOT_SIGNED)) signed.filterNotNull() else null
        }

        private fun checkAccess(payloads: List<ByteArray>, max: Int?) {
            if (token !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Call authorize first")
            if (max != null && payloads.size > max) throw RpcError(TOO_MANY_PAYLOADS, "At most $max per request")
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
    error.data?.let { put("data", it) }
})

private fun bytesResult(key: String, items: List<ByteArray>) =
    buildJsonObject { put(key, JsonArray(items.map { JsonPrimitive(base64(it)) })) }

private fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

package io.github.solanachetis.mwatestkit

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong

/** What happens when the wallet would show the user a screen. */
public sealed class Answer {
    public data object Approve : Answer()

    /** The user refuses. The app is told, unless [FakeWallet.closesWhenDeclined]. */
    public data object Decline : Answer()

    /** The wallet never replies: use it to test your timeouts. */
    public data object NoReply : Answer()

    /** The user closes the wallet instead of answering: the session ends at once. */
    public data object CloseWallet : Answer()

    /**
     * Only for `sign_and_send_transactions`: the user approves and the wallet signs, but the network does not take
     * every transaction. The first [sent] ones got through, the others did not.
     */
    public class NotSent(public val sent: Int = 0) : Answer() {
        override fun toString(): String = "NotSent(sent=$sent)"
    }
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
 */
public class FakeWallet(
    accounts: List<FakeAccount> = listOf(FakeAccount.numbered(1)),
    chains: Set<String> = setOf("solana:mainnet", "solana:testnet", "solana:devnet"),
) {
    private val accounts = accounts.toList()
    private val chains = chains.toSet()
    private val lock = Any()
    private val answers = ArrayDeque<Answer>()
    private val recorded = mutableListOf<RecordedCall>()
    private val chainByToken = mutableMapOf<String, String>()
    private val tokensToRenew = mutableSetOf<String>()

    init {
        require(accounts.isNotEmpty()) { "A wallet needs at least one account" }
    }

    /** How the next signed messages are written. */
    @Volatile
    public var signedMessageFormat: SignedMessageFormat = SignedMessageFormat.MESSAGE_THEN_SIGNATURES

    /** The most messages one request may hold. Null for no limit. */
    @Volatile
    public var maxMessagesPerRequest: Int? = null
        set(value) {
            require(value == null || value > 0) { "maxMessagesPerRequest must be positive" }
            field = value
        }

    /** The most transactions one request may hold. Null for no limit. */
    @Volatile
    public var maxTransactionsPerRequest: Int? = null
        set(value) {
            require(value == null || value > 0) { "maxTransactionsPerRequest must be positive" }
            field = value
        }

    /** The address that opens this wallet directly, given to the app when it connects. */
    @Volatile
    public var walletUriBase: String? = null
        set(value) {
            require(value == null || value.startsWith("https://")) { "walletUriBase must start with https://" }
            field = value
        }

    /** False for a wallet that ignores Sign in with Solana, as the specification allows. */
    @Volatile
    public var supportsSignIn: Boolean = true

    /**
     * True for a wallet that ends the session when the user refuses: [Answer.Decline] then acts as
     * [Answer.CloseWallet], and the app is never told that the user refused.
     */
    @Volatile
    public var closesWhenDeclined: Boolean = false

    /** Set by [likeSeeker]. Null to announce what this wallet can do. */
    private var announcedFeatures: List<String>? = null
    private var announcedVersions: List<JsonPrimitive> = listOf(JsonPrimitive("legacy"), JsonPrimitive(0))

    /** The answers planned with [willAnswer] and not used yet. Check that it is empty at the end of a test. */
    public val pendingAnswers: List<Answer> get() = synchronized(lock) { answers.toList() }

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
            ?: "fake-auth-token-${tokensIssued.incrementAndGet()}".also { chainByToken[it] = chain }

    /**
     * Makes the wallet replace every token given so far the next time the app uses it, as real wallets do from time to
     * time. The old token then stops working: use it to test that your app keeps the new one.
     */
    public fun renewTokens(): Unit = synchronized(lock) { tokensToRenew += chainByToken.keys }

    /** The token to give back for the valid token [known]. */
    private fun renewed(known: String): String {
        if (!tokensToRenew.remove(known)) return known
        return tokenFor(chainByToken.remove(known)!!)
    }

    /** Makes every token given so far invalid, as when a wallet forgets an app. Open sessions lose their access too. */
    public fun expireAuthorizations(): Unit = synchronized(lock) { chainByToken.clear() }

    /** Opens a session. As in MWA, each new session starts without any access, even if the app already has a token. */
    public fun newSession(): Session = Session()

    /** One connection between an app and the wallet. */
    public inner class Session internal constructor() {
        private var token: String? = null

        /** True once the user has closed the wallet, see [Answer.CloseWallet]. Nothing gets a reply any more. */
        @Volatile
        public var isClosed: Boolean = false
            private set

        /**
         * Reads one JSON-RPC request and returns the reply, or null if the wallet stays silent or [isClosed].
         *
         * @throws IllegalStateException if [Answer.NotSent] was planned for a request it does not fit: a mistake in the test.
         */
        public fun handle(request: String): String? = synchronized(lock) {
            if (isClosed) return null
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
                token = null
                checkIdentity(params)
                val known = params.text("auth_token") ?: throw RpcError(INVALID_PARAMS, "auth_token is missing")
                if (known !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Unknown auth_token")
                renewed(known).let {
                    token = it
                    authorization(it)
                }
            }
            "deauthorize" -> {
                val old = params.text("auth_token") ?: throw RpcError(INVALID_PARAMS, "auth_token is missing")
                chainByToken -= old
                JsonObject(emptyMap())
            }
            "get_capabilities" -> buildJsonObject {
                maxMessagesPerRequest?.let { put("max_messages_per_request", it) }
                maxTransactionsPerRequest?.let { put("max_transactions_per_request", it) }
                put("supported_transaction_versions", JsonArray(announcedVersions))
                val features = announcedFeatures ?: listOfNotNull(
                    SIGN_TRANSACTIONS,
                    // Mandatory, so the specification does not list it, but the official client only sees it here.
                    "solana:signAndSendTransaction",
                    "solana:signInWithSolana".takeIf { supportsSignIn },
                )
                put("features", JsonArray(features.map(::JsonPrimitive)))
            }
            "sign_messages" -> signMessages(params)
            "sign_transactions" -> signTransactions(params)?.let { signed -> bytesResult("signed_payloads", signed) }
            "sign_and_send_transactions" -> signTransactions(params, send = true)?.let { signed ->
                bytesResult("signatures", signed.map(Transaction::idOf))
            }
            else -> throw RpcError(METHOD_NOT_FOUND, "FakeWallet does not support $method")
        }

        private fun authorize(params: JsonObject): JsonObject? {
            // Whatever happens next, a failed authorize leaves the session without access.
            token = null
            checkIdentity(params)
            params.texts("features")
            if (params["addresses"].let { it != null && it != JsonNull }) bytesList(params, "addresses", mayBeEmpty = true)
            val chain = chainOf(params)
            val known = params.text("auth_token")
            if (chain !in chains) throw RpcError(CHAIN_NOT_SUPPORTED, "Chain not supported: $chain")
            val signIn = if (supportsSignIn) signInResult(params) else null
            if (known != null && known !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Unknown auth_token")
            // A sign-in, or another chain than the one approved: the user has to be asked again.
            val silent = known != null && chainByToken[known] == chain && signIn == null
            if (!silent && askUser(AUTHORIZATION_FAILED) == null) return null
            val granted = if (known != null && chainByToken[known] == chain) renewed(known) else tokenFor(chain)
            token = granted
            return authorization(granted, signIn)
        }

        private fun signInResult(params: JsonObject): JsonObject? {
            val payload = when (val value = params["sign_in_payload"]) {
                null, JsonNull -> return null
                is JsonObject -> value
                else -> throw RpcError(INVALID_PARAMS, "sign_in_payload must be an object")
            }
            // The wallet may sign in with another account than the one asked: the app has to check it.
            val asked = payload.text("address")
            val account = accounts.find { it.address == asked } ?: accounts.first()
            val message = try {
                asked?.let(Base58::decode)
                SignInMessage(
                    domain = payload.text("domain") ?: defaultDomain(params) ?: throw RpcError(INVALID_PARAMS, "No domain to sign in to"),
                    address = account.address,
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
                )
            } catch (e: IllegalArgumentException) {
                throw RpcError(INVALID_PARAMS, "sign_in_payload: ${e.message}")
            }.toString().encodeToByteArray()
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
            askUser(NOT_SIGNED) ?: return null
            val signed = messages.map { message ->
                val start = when (signedMessageFormat) {
                    SignedMessageFormat.MESSAGE_THEN_SIGNATURES -> message
                    SignedMessageFormat.SIGNATURES_ONLY -> ByteArray(0)
                }
                signers.fold(start) { bytes, signer -> bytes + signer.sign(message) }
            }
            return bytesResult("signed_payloads", signed)
        }

        /** Signs with every account of the wallet the transaction needs. To [send], every other signature must be right. */
        private fun signTransactions(params: JsonObject, send: Boolean = false): List<ByteArray>? {
            val payloads = bytesList(params, "payloads")
            checkAccess(payloads, maxTransactionsPerRequest)
            val signed = payloads.map { bytes ->
                Transaction.parse(bytes)?.takeIf { accounts.any(it::isSignedBy) }?.sign(accounts)
                    ?.takeIf { !send || Transaction.isFullySigned(it) }
            }
            if (null in signed) {
                val valid = JsonArray(signed.map { JsonPrimitive(it != null) })
                throw RpcError(INVALID_PAYLOADS, "Not a transaction this wallet can sign", buildJsonObject { put("valid", valid) })
            }
            val done = signed.filterNotNull()
            val answer = askUser(NOT_SIGNED, forSending = send) ?: return null
            if (answer is Answer.NotSent) {
                check(answer.sent in done.indices) { "$answer does not fit a request of ${done.size} transaction(s)" }
                val signatures = done.mapIndexed { i, bytes ->
                    if (i < answer.sent) JsonPrimitive(base64(Transaction.idOf(bytes))) else JsonNull
                }
                throw RpcError(NOT_SUBMITTED, "Signed, but not sent", buildJsonObject { put("signatures", JsonArray(signatures)) })
            }
            return done
        }

        /** The planned answer, or null if there is nothing to reply. A refusal becomes [errorIfDeclined]. */
        private fun askUser(errorIfDeclined: Int, forSending: Boolean = false): Answer? {
            when (val answer = answers.removeFirstOrNull() ?: Answer.Approve) {
                Answer.Approve -> return answer
                Answer.Decline -> {
                    if (!closesWhenDeclined) throw RpcError(errorIfDeclined, "Declined by the user")
                    isClosed = true
                }
                Answer.NoReply -> return null
                Answer.CloseWallet -> isClosed = true
                is Answer.NotSent -> {
                    check(forSending) { "$answer was planned, but this request sends nothing" }
                    return answer
                }
            }
            return null
        }

        private fun checkAccess(payloads: List<ByteArray>, max: Int?) {
            if (token !in chainByToken) throw RpcError(AUTHORIZATION_FAILED, "Call authorize first")
            if (max != null && payloads.size > max) throw RpcError(TOO_MANY_PAYLOADS, "At most $max per request")
        }
    }

    public companion object {
        private const val SIGN_TRANSACTIONS = "solana:signTransactions"

        /**
         * A wallet set up as the one of a Seeker was seen to behave (Seed Vault Wallet 1.24.0, December 2026):
         * - it replies to `sign_messages` with the signatures alone;
         * - refusing ends the session, and the app gets no reply, see [closesWhenDeclined]. Seen for connecting and for
         *   signing messages;
         * - it announces at most 20 messages and 20 transactions per request, the versions legacy, 0 and 1, and among
         *   the features only `solana:signTransactions`, whatever [supportsSignIn] says. Sign in with Solana works even so.
         *
         * It is not a Seeker: this class refuses transactions of version 1, and signs the others unchanged where a
         * Seeker first changes them. The README lists the differences.
         *
         * It follows that version of the wallet: a later version of this kit may follow a newer one.
         */
        @JvmStatic
        @JvmOverloads
        public fun likeSeeker(accounts: List<FakeAccount> = listOf(FakeAccount.numbered(1))): FakeWallet = FakeWallet(accounts).apply {
            signedMessageFormat = SignedMessageFormat.SIGNATURES_ONLY
            closesWhenDeclined = true
            maxMessagesPerRequest = 20
            maxTransactionsPerRequest = 20
            announcedVersions = listOf(JsonPrimitive("legacy"), JsonPrimitive(0), JsonPrimitive(1))
            announcedFeatures = listOf(SIGN_TRANSACTIONS)
        }
    }
}

/** Tokens differ from one wallet to another, so that a test can change wallets. */
private val tokensIssued = AtomicLong()

private fun checkIdentity(params: JsonObject) {
    val identity = when (val value = params["identity"]) {
        null, JsonNull -> return
        is JsonObject -> value
        else -> throw RpcError(INVALID_PARAMS, "identity must be an object")
    }
    val uri = identity.text("uri")
    val icon = identity.text("icon")
    if (uri != null && !uri.substringAfter(':', "").startsWith("/")) throw RpcError(INVALID_PARAMS, "identity.uri must be an absolute URI")
    // The specification also allows a data URI here, but Solana Mobile's own client and wallet library refuse it.
    if (icon != null && ':' in icon) throw RpcError(INVALID_PARAMS, "identity.icon must be a relative URI")
    if (identity.text("name")?.isEmpty() == true) throw RpcError(INVALID_PARAMS, "identity.name must not be empty")
}

/** As Solana Mobile's wallet library does when the app gives no domain. */
@OptIn(InternalMwaTestKitApi::class)
private fun defaultDomain(params: JsonObject): String? = (params["identity"] as? JsonObject)?.let { identity ->
    val uri = identity.text("uri")
    if (uri != null) SignInMessage.domainOf(uri) else identity.text("name")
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

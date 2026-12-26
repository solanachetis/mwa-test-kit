package io.github.solanachetis.mwatestkit

/** Public only for the other modules of mwa-test-kit. It may change or go away in any version. */
@RequiresOptIn("Only for the modules of mwa-test-kit", RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.FUNCTION)
public annotation class InternalMwaTestKitApi

/**
 * The text a user signs to sign in (Sign in with Solana), written as Solana Mobile's Android library writes it.
 *
 * @throws IllegalArgumentException if the nonce or a date is not valid, as in that library.
 */
public class SignInMessage(
    public val domain: String,
    public val address: String,
    public val statement: String? = null,
    public val uri: String? = null,
    public val version: String? = null,
    public val chainId: String? = null,
    public val nonce: String? = null,
    public val issuedAt: String? = null,
    public val expirationTime: String? = null,
    public val notBefore: String? = null,
    public val requestId: String? = null,
    public val resources: List<String>? = null,
) {
    init {
        require(nonce == null || NONCE.matches(nonce)) { "nonce must be at least 8 alphanumeric characters" }
        for ((name, date) in listOf("issuedAt" to issuedAt, "expirationTime" to expirationTime, "notBefore" to notBefore)) {
            require(date == null || DATE.containsMatchIn(date)) { "$name must be a valid ISO 8601 date time string" }
        }
    }

    override fun toString(): String {
        val fields = listOf(
            "URI" to uri,
            "Version" to version,
            "Chain ID" to chainId,
            "Nonce" to nonce,
            "Issued At" to issuedAt,
            "Expiration Time" to expirationTime,
            "Not Before" to notBefore,
            "Request ID" to requestId,
        ).mapNotNull { (name, value) -> value?.let { "$name: $it" } } +
            resources.orEmpty().takeIf { it.isNotEmpty() }?.joinToString("", "Resources:") { "\n- $it" }.let(::listOfNotNull)
        val start = "$domain wants you to sign in with your Solana account:\n$address\n\n"
        // Without a statement, the official library really leaves two empty lines.
        val text = if (statement != null) "$start$statement\n" else start
        return if (fields.isEmpty()) text.trim() else fields.joinToString("\n", "$text\n")
    }

    public companion object {
        /** The domain used when the app gives none: the host in its [identityUri], or null if it has none. */
        @InternalMwaTestKitApi
        public fun domainOf(identityUri: String): String? {
            val rest = identityUri.substringAfter(':', "")
            if (!rest.startsWith("//")) return null
            // java.net.URI finds no host in a name with an underscore. Android does.
            return rest.drop(2).takeWhile { it !in "/\\?#" }.substringAfterLast('@').replace(PORT, "").ifEmpty { null }
        }

        private val PORT = Regex(":\\d*$")
        private val NONCE = Regex("[A-Za-z0-9]{8,}")

        /** Seconds and a time zone are required. */
        private val DATE = Regex("""^\d+-\d+-\d+T(\d\d:\d\d:\d\d|\d+:\d+:\d+\.\d+)(Z$|[+-]([01]\d|2[0-3])(:[0-5]\d\s*$|[0-5]\d))""")
    }
}

package io.github.solanachetis.mwatestkit

/** The text a user signs to sign in (Sign in with Solana), written as Solana Mobile's Android library writes it. */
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
}

package io.github.solanachetis.mwatestkit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64

// JSON-RPC 2.0
internal const val PARSE_ERROR = -32700
internal const val INVALID_REQUEST = -32600
internal const val METHOD_NOT_FOUND = -32601
internal const val INVALID_PARAMS = -32602

// Mobile Wallet Adapter 2.0
internal const val AUTHORIZATION_FAILED = -1
internal const val INVALID_PAYLOADS = -2
internal const val NOT_SIGNED = -3
internal const val NOT_SUBMITTED = -4
internal const val TOO_MANY_PAYLOADS = -6
internal const val CHAIN_NOT_SUPPORTED = -7

internal class RpcError(val code: Int, override val message: String, val data: JsonObject? = null) : Exception(message)

internal fun parseJson(text: String): JsonElement {
    // Reading and writing JSON is recursive: without a limit, a deeply nested request overflows the stack.
    require(depthOf(text) <= 100) { "Nested too deeply" }
    return Json.parseToJsonElement(text)
}

private fun depthOf(json: String): Int {
    var depth = 0
    var deepest = 0
    var inText = false
    var i = 0
    while (i < json.length) {
        when (json[i]) {
            '"' -> inText = !inText
            '\\' -> i++ // the next character is escaped
            '[', '{' -> if (!inText) deepest = maxOf(deepest, ++depth)
            ']', '}' -> if (!inText) depth--
        }
        i++
    }
    return deepest
}

/** The text under [key], or null if it is absent. */
internal fun JsonObject.text(key: String): String? = when (val value = this[key]) {
    null, JsonNull -> null
    is JsonPrimitive if value.isString -> value.content
    else -> throw RpcError(INVALID_PARAMS, "$key must be a text")
}

/** The list of texts under [key], or null if it is absent. */
internal fun JsonObject.texts(key: String): List<String>? = when (val value = this[key]) {
    null, JsonNull -> null
    is JsonArray -> value.map { item ->
        (item as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw RpcError(INVALID_PARAMS, "$key must hold texts")
    }
    else -> throw RpcError(INVALID_PARAMS, "$key must be a list")
}

/** The list of base64 texts under [key], decoded. */
internal fun bytesList(params: JsonObject, key: String, mayBeEmpty: Boolean = false): List<ByteArray> {
    val list = params[key] as? JsonArray
    if (list == null || (list.isEmpty() && !mayBeEmpty)) throw RpcError(INVALID_PARAMS, "$key must be a non-empty list")
    return list.map { item ->
        val text = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw RpcError(INVALID_PARAMS, "$key must hold texts")
        try {
            Base64.getDecoder().decode(text)
        } catch (_: IllegalArgumentException) {
            throw RpcError(INVALID_PARAMS, "$key must hold base64")
        }
    }
}

internal inline fun <T> orNull(read: () -> T): T? = try {
    read()
} catch (_: RpcError) {
    null
} catch (_: ClassCastException) {
    null
}

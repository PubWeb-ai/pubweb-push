package ai.pubweb.push

import java.net.URI
import java.net.URISyntaxException

/** The three bodies and their endpoints (contract, Wire). */
internal object Wire {
    const val REGISTER = "push/register"
    const val UNREGISTER = "push/unregister"
    const val INTERACTION = "push/interaction"

    /**
     * The last path segment of analytics' endpoint replaced, with the scheme, host, port and the rest of the path kept, and
     * no query or fragment: `…/api/sdk/batch` gives `…/api/sdk/push/register`. Null for anything that is not http(s).
     */
    fun endpoint(batch: String, call: String): String? = try {
        val uri = URI(batch.trim())
        val scheme = uri.scheme
        val authority = uri.rawAuthority
        if (scheme == null || scheme.lowercase() !in setOf("http", "https") || authority.isNullOrEmpty()) {
            null
        } else {
            val path = uri.rawPath.orEmpty()
            val base = path.substring(0, path.lastIndexOf('/') + 1).ifEmpty { "/" }
            "$scheme://$authority$base$call"
        }
    } catch (_: URISyntaxException) {
        null
    }

    /** Every key of the contract's register, in its order, with the Android values and no `env`. */
    fun register(values: Values, envelope: Envelope): String = json(
        "k" to values.target.key,
        "v" to 1,
        "install_id" to values.target.install,
        "platform" to "android",
        "provider" to "fcm",
        "address_type" to values.address.type,
        "address" to values.address.value,
        "permission" to values.permission.id,
        "marketing_consent" to values.consent,
        "app_version" to envelope.appVersion,
        "sdk_version" to SDK_VERSION,
        "os_version" to envelope.osVersion,
        "locale" to envelope.locale,
        "timezone" to envelope.timezone,
        "device_type" to envelope.deviceType,
    )

    fun unregister(target: Target): String = json("k" to target.key, "v" to 1, "install_id" to target.install)

    /** One counted tap: `c`, `d` and `t` as the push carried them, and `type`, the only value of v1. */
    fun interaction(open: Open): String = json(
        "k" to open.target.key,
        "v" to 1,
        "install_id" to open.target.install,
        "c" to open.campaign,
        "d" to open.delivery,
        "t" to open.signature,
        "type" to "open",
    )

    /** A flat object. Strings, whole numbers, booleans and null. */
    private fun json(vararg fields: Pair<String, Any?>): String {
        val body = StringBuilder(384)
        body.append('{')
        fields.forEachIndexed { index, (key, value) ->
            if (index > 0) body.append(',')
            string(body, key)
            body.append(':')
            when (value) {
                null -> body.append("null")
                is Boolean, is Int, is Long -> body.append(value.toString())
                else -> string(body, value.toString())
            }
        }
        return body.append('}').toString()
    }

    private fun string(body: StringBuilder, value: String) {
        body.append('"')
        for (char in value) {
            when {
                char == '"' -> body.append("\\\"")
                char == '\\' -> body.append("\\\\")
                char == '\n' -> body.append("\\n")
                char == '\r' -> body.append("\\r")
                char == '\t' -> body.append("\\t")
                // By hand: a formatter would write the digits of the phone's language.
                char < ' ' || char == ' ' || char == ' ' ->
                    body.append("\\u").append(char.code.toString(16).padStart(4, '0'))
                else -> body.append(char)
            }
        }
        body.append('"')
    }
}

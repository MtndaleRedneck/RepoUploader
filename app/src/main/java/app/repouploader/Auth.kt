package app.repouploader

import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

/** A signed-in account. [refresh] and [expiresAt] are only set for the device sign-in. */
data class Session(
    val access: String,
    val refresh: String?,
    val expiresAt: Long,
    val login: String,
    val userId: Long,
    val viaApp: Boolean,
) {
    override fun toString() = "Session(redacted)"

    /** The address GitHub provides so commits never carry a personal email. */
    val noreplyEmail: String get() = "$userId+$login@users.noreply.github.com"

    fun toJson(): String = JSONObject().put("a", access).put("r", refresh ?: "").put("e", expiresAt).put("l", login).put("u", userId).put("v", viaApp).toString()

    companion object {
        fun fromJson(s: String): Session? = try {
            val o = JSONObject(s)
            Session(o.getString("a"), o.getString("r").ifEmpty { null }, o.getLong("e"), o.getString("l"), o.getLong("u"), o.getBoolean("v"))
        } catch (e: Exception) { null }
    }
}

data class DeviceCode(val deviceCode: String, val userCode: String, val verificationUrl: String, val interval: Int, val expiresIn: Int)

data class Tokens(val access: String, val refresh: String?, val expiresAt: Long) {
    override fun toString() = "Tokens(redacted)"
}

sealed interface Poll {
    data class Ok(val tokens: Tokens) : Poll
    object Pending : Poll
    object SlowDown : Poll
    data class Failed(val message: String) : Poll
}

/** GitHub's device sign-in for the registered RepoUploader app. No client secret is involved. */
class DeviceFlow(private val transport: Transport, private val now: () -> Long = System::currentTimeMillis) {
    companion object {
        /** Public identifier of the GitHub App; safe to ship. */
        const val CLIENT_ID = "Iv23liCx6MNFC4G3qebI"
        const val VERIFY_URL = "https://github.com/login/device"
        const val INSTALL_URL = "https://github.com/apps/repouploader/installations/new"
    }

    private fun post(url: String, vararg form: Pair<String, String>): JSONObject {
        val body = form.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
        val r = transport.send(Req("POST", url, mapOf("Accept" to "application/json"), body, contentType = "application/x-www-form-urlencoded"))
        return try { JSONObject(r.body) } catch (e: Exception) { throw IOException("GitHub answered with error ${r.code}.") }
    }

    fun start(): DeviceCode {
        val o = post("https://github.com/login/device/code", "client_id" to CLIENT_ID)
        if (!o.has("device_code")) throw IOException("GitHub did not give a code.")
        // Only ever open GitHub's own page, whatever the reply says.
        return DeviceCode(o.getString("device_code"), o.getString("user_code"), VERIFY_URL, o.optInt("interval", 5), o.optInt("expires_in", 900))
    }

    private fun tokens(o: JSONObject): Tokens {
        val ttl = o.optLong("expires_in", 0)
        return Tokens(o.getString("access_token"), o.optString("refresh_token").ifEmpty { null }, if (ttl > 0) now() + ttl * 1000 else 0)
    }

    fun poll(code: DeviceCode): Poll {
        val o = post(
            "https://github.com/login/oauth/access_token",
            "client_id" to CLIENT_ID, "device_code" to code.deviceCode, "grant_type" to "urn:ietf:params:oauth:grant-type:device_code",
        )
        if (o.has("access_token")) return Poll.Ok(tokens(o))
        return when (o.optString("error")) {
            "authorization_pending" -> Poll.Pending
            "slow_down" -> Poll.SlowDown
            "expired_token" -> Poll.Failed("The code expired. Get a new one.")
            "access_denied" -> Poll.Failed("Sign-in was cancelled on GitHub.")
            else -> Poll.Failed("Sign-in failed.")
        }
    }

    /** Null when the refresh token is no longer accepted and the user has to sign in again. */
    fun refresh(token: String): Tokens? {
        val o = post(
            "https://github.com/login/oauth/access_token",
            "client_id" to CLIENT_ID, "grant_type" to "refresh_token", "refresh_token" to token,
        )
        if (o.has("access_token")) return tokens(o)
        if (o.optString("error") == "bad_refresh_token" || o.optString("error") == "invalid_grant") return null
        throw IOException("Could not renew the sign-in.")
    }
}

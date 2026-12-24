package inc.`fun`.joyride.agent.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import inc.`fun`.joyride.agent.core.ProviderException
import inc.`fun`.joyride.agent.provider.AuthMethod
import inc.`fun`.joyride.agent.provider.Http
import inc.`fun`.joyride.agent.provider.ProviderConfig
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom

/** Builds the auth headers and query for one provider, refreshing OAuth tokens when needed. */
class Credentials(context: Context) {
    val secrets = SecretStore(context)

    fun apiKeyName(p: ProviderConfig) = "provider:${p.id}:key"
    fun headerName(p: ProviderConfig, header: String) = "provider:${p.id}:header:$header"
    fun clientSecretName(p: ProviderConfig) = "provider:${p.id}:client_secret"
    private fun accessName(p: ProviderConfig) = "provider:${p.id}:oauth_access"
    private fun refreshName(p: ProviderConfig) = "provider:${p.id}:oauth_refresh"
    private fun expiryName(p: ProviderConfig) = "provider:${p.id}:oauth_expiry"

    fun hasKey(p: ProviderConfig) = secrets.has(apiKeyName(p)) || secrets.has(accessName(p))
    fun forget(p: ProviderConfig) = secrets.removePrefix("provider:${p.id}:")

    suspend fun headers(p: ProviderConfig): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        p.headerNames.forEach { h -> secrets.get(headerName(p, h))?.let { out[h] = it } }
        when (p.auth) {
            AuthMethod.NONE, AuthMethod.QUERY -> Unit
            AuthMethod.BEARER -> out["Authorization"] = "Bearer " + require(secrets.get(apiKeyName(p)), p)
            AuthMethod.HEADER -> out[p.authParam.ifBlank { "x-api-key" }] = require(secrets.get(apiKeyName(p)), p)
            AuthMethod.OAUTH2 -> out["Authorization"] = "Bearer " + oauthToken(p)
        }
        return out
    }

    fun url(p: ProviderConfig, url: String): String {
        if (p.auth != AuthMethod.QUERY) return url
        val key = require(secrets.get(apiKeyName(p)), p)
        return Uri.parse(url).buildUpon().appendQueryParameter(p.authParam.ifBlank { "key" }, key).build().toString()
    }

    private fun require(v: String?, p: ProviderConfig) = v?.takeIf { it.isNotBlank() }
        ?: throw ProviderException("${p.name} has no API key yet. Add one in Providers.", kind = ProviderException.Kind.AUTH)

    // ── OAuth 2.0 ──────────────────────────────────────────────────────────────────────────

    private suspend fun oauthToken(p: ProviderConfig): String {
        val access = secrets.get(accessName(p))
        val expiry = secrets.get(expiryName(p))?.toLongOrNull() ?: Long.MAX_VALUE
        if (access != null && System.currentTimeMillis() < expiry - 60_000) return access
        val refresh = secrets.get(refreshName(p))
        val form = when {
            refresh != null -> mapOf("grant_type" to "refresh_token", "refresh_token" to refresh)
            p.oauthGrant == "client_credentials" -> mapOf("grant_type" to "client_credentials")
            access != null -> return access
            else -> throw ProviderException("Sign in to ${p.name} first.", kind = ProviderException.Kind.AUTH)
        }
        tokenRequest(p, form + listOfNotNull(p.oauthScope.takeIf { it.isNotBlank() }?.let { "scope" to it }))
        return secrets.get(accessName(p)) ?: throw ProviderException("${p.name} returned no access token.", kind = ProviderException.Kind.AUTH)
    }

    private suspend fun tokenRequest(p: ProviderConfig, form: Map<String, String>) {
        val fields = form.toMutableMap()
        fields["client_id"] = p.oauthClientId
        secrets.get(clientSecretName(p))?.let { fields["client_secret"] = it }
        val body = fields.entries.joinToString("&") { (k, v) -> Uri.encode(k) + "=" + Uri.encode(v) }
        val r = Http.request(p.oauthTokenUrl, headers = mapOf("Content-Type" to "application/x-www-form-urlencoded",
            "Accept" to "application/json"), body = body)
        val o = Http.parse(r)
        store(p, o)
    }

    private fun store(p: ProviderConfig, o: JSONObject) {
        secrets.put(accessName(p), o.optString("access_token").ifBlank { null })
        o.optString("refresh_token").takeIf { it.isNotBlank() }?.let { secrets.put(refreshName(p), it) }
        val expires = o.optLong("expires_in", 0)
        secrets.put(expiryName(p), if (expires > 0) (System.currentTimeMillis() + expires * 1000).toString() else null)
    }

    /** PKCE verifier kept only in memory while the browser is open. */
    class Pkce(val verifier: String, val challenge: String, val state: String)

    fun newPkce(): Pkce {
        val rnd = SecureRandom()
        fun token(n: Int) = Base64.encodeToString(ByteArray(n).also(rnd::nextBytes), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val verifier = token(48)
        val challenge = Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        return Pkce(verifier, challenge, token(16))
    }

    fun authorizeUri(p: ProviderConfig, pkce: Pkce): Uri =
        if (p.preset == "openrouter") Uri.parse("https://openrouter.ai/auth").buildUpon()
            .appendQueryParameter("callback_url", REDIRECT)
            .appendQueryParameter("code_challenge", pkce.challenge)
            .appendQueryParameter("code_challenge_method", "S256").build()
        else Uri.parse(p.oauthAuthUrl).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", p.oauthClientId)
            .appendQueryParameter("redirect_uri", REDIRECT)
            .appendQueryParameter("code_challenge", pkce.challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .appendQueryParameter("state", pkce.state)
            .apply { if (p.oauthScope.isNotBlank()) appendQueryParameter("scope", p.oauthScope) }
            .build()

    /** Exchanges the code from the redirect. OpenRouter's PKCE flow yields a long-lived API key. */
    suspend fun finishAuthorization(p: ProviderConfig, pkce: Pkce, code: String) {
        if (p.preset == "openrouter") {
            val r = Http.request("https://openrouter.ai/api/v1/auth/keys",
                body = JSONObject().put("code", code).put("code_verifier", pkce.verifier)
                    .put("code_challenge_method", "S256").toString())
            val key = Http.parse(r).optString("key")
            if (key.isBlank()) throw ProviderException("OpenRouter didn't return a key.", kind = ProviderException.Kind.AUTH)
            secrets.put(apiKeyName(p), key)
            return
        }
        tokenRequest(p, mapOf("grant_type" to "authorization_code", "code" to code,
            "redirect_uri" to REDIRECT, "code_verifier" to pkce.verifier))
    }

    companion object {
        const val REDIRECT = "joyride://oauth"
    }
}

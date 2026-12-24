package inc.`fun`.joyride.agent.provider

import inc.`fun`.joyride.agent.core.ProviderException
import inc.`fun`.joyride.agent.core.ProviderException.Kind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException

data class HttpResult(val status: Int, val body: String, val headers: Map<String, List<String>>) {
    fun header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
}

/** Plain HttpURLConnection: no extra dependencies, and cancellation interrupts the blocking read. */
object Http {
    suspend fun request(
        url: String, method: String = "POST", headers: Map<String, String> = emptyMap(),
        body: String? = null, timeoutMs: Int = 120_000,
    ): HttpResult = withContext(Dispatchers.IO) {
        runInterruptible {
            val conn = try { URL(url).openConnection() as HttpURLConnection }
            catch (e: Exception) { throw ProviderException("Invalid URL: ${redact(url)}", kind = Kind.BAD_REQUEST) }
            try {
                conn.requestMethod = method
                conn.connectTimeout = 20_000
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
                if (body != null) {
                    conn.doOutput = true
                    if (headers.keys.none { it.equals("Content-Type", true) })
                        conn.setRequestProperty("Content-Type", "application/json")
                    conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                }
                val status = conn.responseCode
                val stream = if (status >= 400) conn.errorStream else conn.inputStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                HttpResult(status, text, conn.headerFields.filterKeys { it != null })
            } catch (e: UnknownHostException) {
                throw ProviderException("Can't reach ${URL(url).host}. Check your connection or the base URL.", kind = Kind.NETWORK)
            } catch (e: SocketTimeoutException) {
                throw ProviderException("The request timed out.", kind = Kind.NETWORK)
            } catch (e: IOException) {
                throw ProviderException("Network error: ${e.message ?: e.javaClass.simpleName}", kind = Kind.NETWORK)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Throws a classified error for a failed response, with the provider's own message when it gave one. */
    fun check(r: HttpResult): HttpResult {
        if (r.status in 200..299) return r
        val detail = runCatching {
            val o = JSONObject(r.body)
            val err = o.opt("error")
            when (err) {
                is JSONObject -> err.optString("message").ifBlank { err.toString() }
                is String -> err
                else -> o.optString("message").ifBlank { o.optString("detail") }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: r.body.take(300)
        val kind = when (r.status) {
            401, 403 -> Kind.AUTH
            429 -> Kind.RATE_LIMIT
            400, 404, 413, 422 -> Kind.BAD_REQUEST
            in 500..599 -> Kind.SERVER
            else -> Kind.OTHER
        }
        throw ProviderException("HTTP ${r.status}: $detail", r.status, kind)
    }

    fun parse(r: HttpResult): JSONObject = runCatching { JSONObject(check(r).body) }
        .getOrElse { if (it is ProviderException) throw it else throw ProviderException("The server didn't return JSON: ${r.body.take(200)}", r.status) }

    /** Never print secrets that sit in a URL query. */
    fun redact(url: String) = url.replace(Regex("([?&](key|api_key|token|access_token)=)[^&]*"), "$1•••")
}

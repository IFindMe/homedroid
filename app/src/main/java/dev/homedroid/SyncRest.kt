package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection

/**
 * The coordinator's client for the local Syncthing engine's loopback REST API
 * (docs/design/sync.md §2). Deliberately dumb: every call answers null/false when the engine
 * is not up yet or refuses, so callers retry on the next registry change or page load instead
 * of handling partial failure here. Only the handful of endpoints the sync needs.
 */
class SyncRest(
    private val apiKey: String,
    private val port: Int = SyncEngineCore.GUI_PORT,
) {
    /** GET, parsed as a JSON object; null on any failure or a non-object body. */
    fun get(path: String): JSONObject? = exchange("GET", path, null)
        ?.takeIf { it.first in 200..299 }
        ?.let { (_, body) -> runCatching { JSONObject(body) }.getOrNull() }

    /** GET, parsed as a JSON array (the config list endpoints answer with a bare array). */
    fun getArray(path: String): JSONArray? = exchange("GET", path, null)
        ?.takeIf { it.first in 200..299 }
        ?.let { (_, body) -> runCatching { JSONArray(body) }.getOrNull() }

    /** PUT [body] to [path] (an upsert for the config endpoints); true on 2xx. */
    fun put(path: String, body: JSONObject): Boolean =
        exchange("PUT", path, body)?.first in 200..299

    /** DELETE [path]; true on 2xx (a 204 has no body). */
    fun delete(path: String): Boolean = exchange("DELETE", path, null)?.first in 200..299

    /** The engine's identity and liveness: `myID` is its Syncthing device id. */
    fun status(): JSONObject? = get("/rest/system/status")

    fun myId(): String? = status()?.optString("myID")?.takeIf { it.isNotEmpty() }

    fun version(): String? = get("/rest/system/version")?.optString("version")?.takeIf { it.isNotEmpty() }

    /** How complete [folder] is on [device], in percent (0-100); null when either side is unknown. */
    fun completion(folder: String, device: String): Int? =
        get("/rest/db/completion?folder=${urlencode(folder)}&device=${urlencode(device)}")
            ?.optInt("completion")?.takeIf { it in 0..100 }

    /** The local folder's sync state (`idle`, `scanning`, …) and byte counts. */
    fun folderStatus(folder: String): JSONObject? = get("/rest/db/status?folder=${urlencode(folder)}")

    /** PUT [body] over the engine's options; the endpoint merges, so a partial body is enough. */
    fun putOptions(body: JSONObject): Boolean = put("/rest/config/options", body)

    /** (status code, body) or null when the engine did not answer at all. */
    private fun exchange(method: String, path: String, body: JSONObject?): Pair<Int, String>? = runCatching {
        val c = java.net.URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        c.requestMethod = method
        c.connectTimeout = CONNECT_MS
        c.readTimeout = READ_MS
        c.setRequestProperty("X-API-Key", apiKey)
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
        }
        val code = c.responseCode
        val text = (if (code in 200..299) c.inputStream else c.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) }.orEmpty()
        c.disconnect()
        code to text
    }.getOrNull()

    private fun urlencode(s: String) = java.net.URLEncoder.encode(s, "UTF-8")

    private companion object {
        const val CONNECT_MS = 2000
        const val READ_MS = 5000
    }
}
// SPDX-License-Identifier: GPL-3.0-only

package helium314.keyboard.latin

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Bridge between the keyboard and the Atena Sync app running on this device.
 *
 * Android 10+ blocks clipboard reads for background apps, but the IME in use
 * is exempt. That is why the phone -> PC direction lives here and not in the
 * sync app: we publish what the user copies while the keyboard is active.
 *
 * No configuration and no extra dependency: the app already listens on
 * loopback and `/v1/setup` hands out the pairing token to loopback callers.
 * The app then forwards the item to the paired PC over LAN/AP.
 *
 * Every call is fire-and-forget on a single background thread. A keyboard that
 * waits on the network is a keyboard that drops keystrokes.
 */
object AtenaClipboardBridge {
    private const val TAG = "AtenaClipboardBridge"
    private const val BASE = "http://127.0.0.1:18765"
    private const val MAX_TEXT_CHARS = 200_000

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "atena-clipboard").apply { isDaemon = true }
    }

    @Volatile
    private var token: String = ""

    @Volatile
    private var lastPublished: String = ""

    data class RemoteClip(val itemId: String, val text: String, val createdAt: Long)

    /** Publishes a locally copied text; duplicates are dropped by the app. */
    fun publish(text: String) {
        if (text.isBlank() || text.length > MAX_TEXT_CHARS) return
        if (text == lastPublished) return
        lastPublished = text
        executor.execute {
            runCatching {
                Log.i(TAG, "publishing ${text.length} chars")
                if (!send(text)) {
                    // A cached token can go stale when the app is reinstalled or
                    // the user applies a new one; fetch it again and retry once.
                    token = ""
                    if (!send(text)) Log.w(TAG, "publish refused by the sync app")
                }
            }.onFailure { Log.w(TAG, "publish failed: ${it.message}") }
        }
    }

    private fun send(text: String): Boolean {
        val auth = ensureToken() ?: return false
        val body = JSONObject()
            .put("kind", "text")
            .put("text", text)
            .put("mimeType", "text/plain")
        return request("/v1/clipboard/publish", "POST", body.toString(), auth) != null
    }

    /** Latest text items known by the app, newest first. */
    fun fetchRecent(limit: Int, onResult: (List<RemoteClip>) -> Unit) {
        executor.execute {
            val items = runCatching {
                val auth = ensureToken() ?: return@execute
                val response = request("/v1/clipboard?since=0&limit=$limit", "GET", null, auth)
                    ?: return@execute
                parseItems(response)
            }.getOrElse {
                Log.d(TAG, "fetch failed: ${it.message}")
                emptyList()
            }
            post { onResult(items) }
        }
    }

    private fun parseItems(json: String): List<RemoteClip> {
        val array = JSONObject(json).optJSONArray("items") ?: return emptyList()
        val result = ArrayList<RemoteClip>(array.length())
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            if (item.optString("kind") != "text") continue
            val text = item.optString("text")
            if (text.isBlank()) continue
            result.add(
                RemoteClip(
                    itemId = item.optString("itemId"),
                    text = text,
                    createdAt = item.optLong("createdAt")
                )
            )
        }
        return result.asReversed()
    }

    private fun ensureToken(): String? {
        if (token.isNotBlank()) return token
        val setup = request("/v1/setup", "GET", null, null) ?: return null
        token = runCatching { JSONObject(setup).optString("token") }.getOrDefault("")
        return token.ifBlank { null }
    }

    private fun request(path: String, method: String, body: String?, auth: String?): String? {
        val connection = (URL(BASE + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 1_500
            readTimeout = 3_000
            if (auth != null) setRequestProperty("Authorization", "Bearer $auth")
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        return try {
            if (body != null) connection.outputStream.use { it.write(body.toByteArray()) }
            val code = connection.responseCode
            if (code !in 200..299) {
                Log.w(TAG, "$method $path -> $code")
                return null
            }
            connection.inputStream.bufferedReader().use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun post(block: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(block)
    }
}
